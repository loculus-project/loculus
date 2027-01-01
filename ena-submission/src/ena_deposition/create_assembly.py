import json
import logging
import random
import string
import threading
import traceback
from dataclasses import asdict
from datetime import datetime, timedelta
from typing import Any, Literal, cast

import pytz
from sqlalchemy import Engine

from ena_deposition import call_loculus

from .config import (
    Config,
    EnaOrganismDetails,
    EnaResultField,
)
from .ena_builders import (
    create_chromosome_list,
    create_fasta,
    create_flatfile,
    create_manifest,
    get_description,
    linked_accession_diff,
    manifest_fields_diff,
    resolve_manifest_field,
    resolve_required_manifest_field,
)
from .ena_client import (
    CreationResult,
    create_ena_assembly,
    get_ena_analysis_process,
)
from .ena_types import (
    DEFAULT_EMBL_PROPERTY_FIELDS,
    AssemblyChromosomeListFile,
    AssemblyChromosomeListFileObject,
    AssemblyManifest,
    ChromosomeType,
)
from .notifications import SlackConfig, send_slack_notification, slack_conn_init
from .submission_db_helper import (
    AssemblyTableEntry,
    RawReadsTableEntry,
    SubmissionTableEntry,
    add_to_db,
    db_init,
    find_conditions_in_db,
    find_errors_or_stuck_in_db,
    find_waiting_in_db,
    get_last_entry,
    get_project_and_sample_results,
    is_latest_revision,
    is_revision,
    previous_version,
    retry_failed_submissions_for_matching_errors,
    update_db_where_conditions,
    update_with_retry,
)
from .submission_types import (
    AccessionVersion,
    Status,
    StatusAll,
)

logger = logging.getLogger(__name__)


def create_chromosome_list_object(
    unaligned_sequences: dict[str, str | None],
    accession: str,
    organism_metadata: EnaOrganismDetails,
) -> AssemblyChromosomeListFile:
    # Use https://www.ebi.ac.uk/ena/browser/view/GCA_900094155.1?show=chromosomes as a template
    # Use https://www.ebi.ac.uk/ena/browser/view/GCA_000854165.1?show=chromosomes for multi-segment

    entries: list[AssemblyChromosomeListFileObject] = []

    multi_segment = organism_metadata.is_multi_segment()

    segment_order = get_segment_order(unaligned_sequences)

    for segment_name in segment_order:
        topology = organism_metadata.topology
        if multi_segment:
            entry = AssemblyChromosomeListFileObject(
                object_name=f"{accession}_{segment_name}",
                chromosome_name=segment_name,
                chromosome_type=ChromosomeType.SEGMENTED,
                topology=topology,
            )
            entries.append(entry)
            continue
        entry = AssemblyChromosomeListFileObject(
            object_name=f"{accession}",
            chromosome_name="genome",
            chromosome_type=ChromosomeType.MONOPARTITE,
            topology=topology,
        )
        entries.append(entry)

    return AssemblyChromosomeListFile(chromosomes=entries)


def get_segment_order(unaligned_sequences: dict[str, str | None]) -> list[str]:
    """Order in which we put the segments in the chromosome list file"""
    segment_order = []
    for segment_name, item in unaligned_sequences.items():
        if item:  # Only list sequenced segments
            segment_order.append(segment_name)
    return sorted(segment_order)


def make_assembly_name(accession: str, version: int) -> str:
    """
    Create a unique assembly name based on accession, version and timestamp.
    Add a timestamp to the alias suffix.

    Unlike biosample revisions, assembly revisions require a new assemblyName.
    """
    entropy = "".join(random.choices(string.ascii_letters + string.digits, k=4))  # noqa: S311
    timestamp = datetime.now(tz=pytz.utc).strftime("%Y%m%d_%H%M%S")
    return f"{accession}.{version}_{timestamp}_{entropy}"


def create_manifest_object(
    config: Config,
    sample_accession: str,
    study_accession: str,
    submission_row: SubmissionTableEntry,
    dir: str | None = None,
    run_ref: str | None = None,
) -> AssemblyManifest:
    """
    Create an AssemblyManifest object for an entry in the assembly table using:
    - the corresponding ena_sample_accession and bioproject_accession
    - the organism metadata from the config file
    - sequencing metadata from the corresponding submission table entry
    - unaligned nucleotide sequences from the corresponding submission table entry,
    these are used to create chromosome files and emblflat files which are passed to the manifest.

    If test=True add a timestamp to the alias suffix to allow for multiple submissions of the same
    manifest for testing.
    """
    metadata = submission_row.seq_metadata

    assembly_name = make_assembly_name(
        submission_row.accession,
        submission_row.version,
    )

    unaligned_nucleotide_sequences = submission_row.unaligned_nucleotide_sequences
    ena_organism = config.enaOrganisms[submission_row.organism]
    chromosome_list_object = create_chromosome_list_object(
        unaligned_nucleotide_sequences, submission_row.accession, ena_organism
    )
    chromosome_list_file = create_chromosome_list(list_object=chromosome_list_object, dir=dir)
    logger.debug("Created chromosome list file")

    flat_file, fasta_file = None, None
    if config.submit_assembly_as_fasta:
        fasta_file = create_fasta(
            submission_row.accession, ena_organism, unaligned_nucleotide_sequences, dir
        )
    else:
        flat_file = create_flatfile(
            config, metadata, ena_organism, unaligned_nucleotide_sequences, dir
        )
    assembly_manifest_fields_mapping = config.assembly_manifest_fields_mapping

    try:
        manifest = AssemblyManifest(
            study=study_accession,
            sample=sample_accession,
            assemblyname=assembly_name,
            flatfile=flat_file,
            fasta=fasta_file,
            chromosome_list=chromosome_list_file,
            description=get_description(config, metadata),
            moleculetype=ena_organism.molecule_type,
            platform=resolve_required_manifest_field(
                assembly_manifest_fields_mapping["platform"], metadata
            ),
            program=resolve_required_manifest_field(
                assembly_manifest_fields_mapping["program"], metadata
            ),
            coverage=resolve_required_manifest_field(
                assembly_manifest_fields_mapping["coverage"], metadata
            ),
            authors=resolve_manifest_field(assembly_manifest_fields_mapping["authors"], metadata)
            if config.is_broker
            else None,
            run_ref=run_ref,
            address=call_loculus.get_address(
                config,
                submission_row.center_name,  # type: ignore
                submission_row.seq_metadata["groupId"],
            )
            if config.is_broker
            else None,
        )
    except Exception as e:
        # log traceback for better debugging
        logger.error(f"Error creating AssemblyManifest: {e}. Traceback: {traceback.format_exc()}")
        msg = f"Failed to create AssemblyManifest for accession {submission_row.accession}"
        raise RuntimeError(msg) from e

    return manifest


def submission_table_start(db_engine: Engine) -> None:
    """
    1. Find all entries in submission_table in state SUBMITTED_SAMPLE and submit_raw_reads=False
    and all entries in submission_table in state SUBMITTED_RAW_READS and submit_raw_reads=True
    2. If (exists an entry in the assembly_table for (accession, version)):
    a.      If (in state SUBMITTED) update state in submission_table to SUBMITTED_ALL
    b.      Else update state to SUBMITTING_ASSEMBLY
    3. Else create corresponding entry in assembly_table
    """

    submitted_sample_conditions = {
        "status_all": StatusAll.SUBMITTED_SAMPLE,
        "submit_raw_reads": False,
    }
    submitted_sample_rows = find_conditions_in_db(
        db_engine,
        SubmissionTableEntry,
        conditions=submitted_sample_conditions,
    )

    submitted_raw_reads_conditions = {
        "status_all": StatusAll.SUBMITTED_RAW_READS,
        "submit_raw_reads": True,
    }
    submitted_raw_reads_rows = find_conditions_in_db(
        db_engine,
        SubmissionTableEntry,
        conditions=submitted_raw_reads_conditions,
    )

    logger.debug(
        f"Found {len(submitted_raw_reads_rows)} entries in submission_table "
        f"in status SUBMITTED_RAW_READS and {len(submitted_sample_rows)} entries in"
        " submission_table in status SUBMITTED_SAMPLE without raw reads."
    )

    for row in submitted_sample_rows + submitted_raw_reads_rows:
        seq_key = asdict(row.pkey)

        # 1. check if there exists an entry in the assembly_table for seq_key
        corresponding_assembly = find_conditions_in_db(
            db_engine,
            AssemblyTableEntry,
            conditions=seq_key,
        )

        if len(corresponding_assembly) == 1:
            status_all = (
                StatusAll.SUBMITTED_ALL
                if corresponding_assembly[0].status == Status.SUBMITTED
                else StatusAll.SUBMITTING_ASSEMBLY
            )
        else:
            # If not: create assembly_entry, change status to SUBMITTING_ASSEMBLY
            assembly_entry = AssemblyTableEntry(**seq_key)
            if not add_to_db(db_engine, assembly_entry):
                continue

            status_all = StatusAll.SUBMITTING_ASSEMBLY

        update_db_where_conditions(
            db_engine,
            model_class=SubmissionTableEntry,
            conditions=seq_key,
            update_values={"status_all": status_all},
        )


def submission_table_update(db_engine: Engine) -> None:
    """
    1. Find all entries in submission_table in state SUBMITTING_ASSEMBLY
    2. If (exists an entry in the assembly_table for (accession, version)):
    a.      If (in state SUBMITTED) update state in submission_table to SUBMITTED_ALL
    3. Else throw Error
    """
    conditions = {"status_all": StatusAll.SUBMITTING_ASSEMBLY}
    submitting_assembly = find_conditions_in_db(
        db_engine, SubmissionTableEntry, conditions=conditions
    )
    if len(submitting_assembly) > 0:
        logger.debug(
            f"Found {len(submitting_assembly)} entries in submission_table "
            f"in status SUBMITTING_ASSEMBLY"
        )
    for row in submitting_assembly:
        seq_key = asdict(row.pkey)

        corresponding_assembly = find_conditions_in_db(
            db_engine, AssemblyTableEntry, conditions=seq_key
        )
        if len(corresponding_assembly) == 1 and corresponding_assembly[0].status == str(
            Status.SUBMITTED
        ):
            update_values = {"status_all": StatusAll.SUBMITTED_ALL}
            update_db_where_conditions(
                db_engine,
                model_class=SubmissionTableEntry,
                conditions=seq_key,
                update_values=update_values,
            )
        if len(corresponding_assembly) == 0:
            error_msg = (
                "Entry in submission_table in status SUBMITTING_ASSEMBLY",
                " with no corresponding assembly",
            )
            raise RuntimeError(error_msg)


def update_assembly_error(
    db_engine: Engine,
    error: list[str],
    seq_key: dict[str, Any],
    update_type: Literal["revision", "creation"],
) -> None:
    logger.error(
        f"Assembly {update_type} failed for accession {seq_key['accession']} "
        f"version {seq_key['version']}. Propagating to db. Error: {error}"
    )
    update_with_retry(
        db_engine=db_engine,
        conditions={"accession": seq_key["accession"], "version": seq_key["version"]},
        update_values={
            "status": Status.HAS_ERRORS,
            "errors": error,
            "started_at": datetime.now(tz=pytz.utc),
        },
        model_class=AssemblyTableEntry,
    )


def get_run_ref(
    db_engine: Engine, seq_key: AccessionVersion, raise_on_missing: bool = True
) -> str | None:
    """
    Return the run accession (used as RUN_REF in the assembly manifest) for *seq_key*
    from raw_reads_table, or None if there is no raw reads entry or it has no result yet.
    """
    raw_reads_rows = find_conditions_in_db(
        db_engine, RawReadsTableEntry, conditions=asdict(seq_key)
    )
    if not raw_reads_rows:
        return None
    run_ref = (
        cast(str | None, raw_reads_rows[0].result.get(EnaResultField.RUN))
        if raw_reads_rows[0].result
        else None
    )
    if raw_reads_rows and not run_ref and raise_on_missing:
        msg = (
            f"{seq_key.accession}.{seq_key.version} has a corresponding raw reads entry but"
            "does not have a run_ref in result - this should not happen."
        )
        logger.error(msg)
        raise RuntimeError(msg)
    return run_ref


def run_ref_diff(
    db_engine: Engine,
    last_version_entry: SubmissionTableEntry,
    run_ref: str | None,
) -> dict[str, str]:
    """
    Compare the RUN_REF that would be written to the manifest of the new version with the one
    used for the previous version. The RUN_REF is taken from raw_reads_table (not from
    seq_metadata), e.g. it changes when raw read files are replaced or added, so it is not
    covered by manifest_fields_diff.
    """
    previous_run_ref = get_run_ref(db_engine, last_version_entry.pkey, raise_on_missing=False)
    if previous_run_ref != run_ref:
        return {"run_ref": f"Last: {previous_run_ref}, New: {run_ref}"}
    return {}


def reject_revision_if_manifest_fields_changed(
    config: Config,
    db_engine: Engine,
    submission_row: SubmissionTableEntry,
    last_version_entry: SubmissionTableEntry,
    run_ref: str | None,
) -> bool:
    """
    Check if any fields in the assembly manifest have changed between the last version
    and the new version and set error in assembly_table if so.

    This includes the RUN_REF taken from raw_reads_table.
    """
    differing_fields = {
        **manifest_fields_diff(
            config.assembly_manifest_fields_mapping, submission_row, last_version_entry
        ),
        **run_ref_diff(db_engine, last_version_entry, run_ref),
    }
    if differing_fields:
        error = (
            "Assembly cannot be revised because metadata fields in manifest would change from "
            f"last version: {json.dumps(differing_fields)}"
        )
        logger.error(error)
        update_assembly_error(
            db_engine,
            [error],
            seq_key=asdict(submission_row.pkey),
            update_type="revision",
        )
        return True
    return False


def can_be_revised(
    config: Config,
    db_engine: Engine,
    submission_row: SubmissionTableEntry,
    run_ref: str | None = None,
) -> bool:
    """
    Check if assembly can be revised
    1. Last version exists in submission_table, otherwise throw RuntimeError
    2. If biosampleAccession and bioprojectAccession provided by submitter (e.g. raw reads linked)
       those must be same as in previous version, otherwise cannot be revised
    3. metadata fields in manifest (including the RUN_REF taken from raw_reads_table) haven't
       changed since previous version, otherwise requires manual revision
       (skipped if config.allow_revision_with_manifest_changes==True)
    """
    seq_key = submission_row.pkey
    if not is_latest_revision(db_engine, seq_key):
        return False
    last_version_entry = get_last_entry(db_engine, seq_key)

    previous_sample_accession, previous_study_accession = get_project_and_sample_results(
        db_engine, last_version_entry
    )
    logger.debug(
        f"Previous sample accession: {previous_sample_accession}, "
        f"previous study accession: {previous_study_accession}"
    )
    linked_accession_mismatches = linked_accession_diff(
        config, submission_row, previous_sample_accession, previous_study_accession
    )
    if linked_accession_mismatches:
        error = (
            "Assembly cannot be revised because linked accessions in new version differ from "
            f"last version: {json.dumps(linked_accession_mismatches)}"
        )
        logger.error(error)
        update_assembly_error(
            db_engine, [error], seq_key=asdict(submission_row.pkey), update_type="revision"
        )
        return False
    if config.allow_revision_with_manifest_changes:
        logger.debug(
            "allow_revision_with_manifest_changes=True, skipping manifest field comparison"
        )
        return True
    return not reject_revision_if_manifest_fields_changed(
        config, db_engine, submission_row, last_version_entry, run_ref
    )


def has_assembly_data_changed(
    config: Config,
    db_engine: Engine,
    submission_row: SubmissionTableEntry,
    run_ref: str | None = None,
) -> bool:
    """
    Check if there have been changes since last version in:
    - sequence
    - flatfile
    - manifest metadata including RUN_REF
    """
    last_entry = get_last_entry(db_engine, submission_row.pkey)

    if submission_row.unaligned_nucleotide_sequences != last_entry.unaligned_nucleotide_sequences:
        logger.debug(
            f"Unaligned nucleotide sequences have changed for {submission_row.accession}, "
            f"from {last_entry.version} to {submission_row.version} - should be revised"
            "(Metadata maybe also changed.)"
        )
        return True

    fields = [
        DEFAULT_EMBL_PROPERTY_FIELDS.country_property,
        DEFAULT_EMBL_PROPERTY_FIELDS.collection_date_property,
        DEFAULT_EMBL_PROPERTY_FIELDS.authors_property,
        *DEFAULT_EMBL_PROPERTY_FIELDS.admin_level_properties,
    ]
    for field in fields:
        last_val = last_entry.seq_metadata.get(field)
        new_val = submission_row.seq_metadata.get(field)
        if last_val != new_val:
            logger.debug(
                f"Field {field} has changed from {last_val} to {new_val} "
                f"for {submission_row.accession}. (Maybe other fields changed as well)"
            )
            return True
    if differing_run_ref := run_ref_diff(db_engine, last_entry, run_ref):
        logger.debug(
            f"RUN_REF has changed for {submission_row.accession}, "
            f"from {last_entry.version} to {submission_row.version}: "
            f"{differing_run_ref['run_ref']} - should be revised"
        )
        return True
    if manifest_fields_diff(config.assembly_manifest_fields_mapping, submission_row, last_entry):
        logger.debug(
            f"Manifest fields have changed for {submission_row.accession}, "
            f"from {last_entry.version} to {submission_row.version} - should be revised"
        )
        return True
    logger.debug(
        f"No changes detected for {submission_row.accession} from version {last_entry.version} "
        f"to {submission_row.version}"
    )
    return False


def update_assembly_results_with_latest_version(db_engine: Engine, seq_key: AccessionVersion):
    version_to_revise = previous_version(db_engine, seq_key)
    last_version_rows = find_conditions_in_db(
        db_engine,
        AssemblyTableEntry,
        conditions={
            "accession": seq_key.accession,
            "version": version_to_revise,
        },
    )
    last_version_row = last_version_rows[0] if last_version_rows else None
    if not last_version_row:
        error_msg = f"Last version {version_to_revise} not found in assembly_table"
        raise RuntimeError(error_msg)
    logger.info(
        f"Updating assembly results for accession {seq_key.accession} version "
        f"{seq_key.version} using results from version {version_to_revise} as there was no"
        "change in flatfile data."
    )
    update_with_retry(
        db_engine=db_engine,
        conditions=asdict(seq_key),
        update_values={
            "status": last_version_row.status,
            "result": last_version_row.result,
            "errors": last_version_row.errors,
            "finished_at": datetime.now(tz=pytz.utc),
        },
        model_class=AssemblyTableEntry,
        reraise=False,
    )


def assembly_table_create(db_engine: Engine, config: Config):
    """
    1. Find all entries in assembly_table in state READY
    2. Create temporary files: chromosome_list_file, embl_file, manifest_file
    3. Update assembly_table to state SUBMITTING (only proceed if update succeeds)
    4. If (create_ena_assembly succeeds): update state to SUBMITTED with results
    3. Else update state to HAS_ERRORS with error messages

    If config.test=True: use the test ENA webin-cli endpoint for submission.
    """
    conditions = {"status": Status.READY}
    ready_to_submit_assembly = find_conditions_in_db(
        db_engine, AssemblyTableEntry, conditions=conditions
    )
    if len(ready_to_submit_assembly) > 0:
        logger.debug(
            f"Found {len(ready_to_submit_assembly)} entries in assembly_table in status READY"
        )
    for row in ready_to_submit_assembly:
        seq_key = row.pkey
        run_ref = get_run_ref(db_engine, seq_key)
        submission_rows = find_conditions_in_db(
            db_engine, SubmissionTableEntry, conditions=asdict(seq_key)
        )
        if len(submission_rows) == 0:
            error_msg = f"Entry {row.accession} not found in submitting_table"
            raise RuntimeError(error_msg)
        submission_row = submission_rows[0]
        center_name = submission_row.center_name

        sample_accession, study_accession = get_project_and_sample_results(
            db_engine, submission_row
        )

        if is_revision(db_engine, seq_key):
            logger.debug(f"Entry {row.accession} is a revision, checking if it can be revised")
            if not can_be_revised(config, db_engine, submission_row, run_ref):
                continue
            if not has_assembly_data_changed(config, db_engine, submission_row, run_ref):
                # Do not revise assembly if there are no changes (including no RUN_REF change)
                update_assembly_results_with_latest_version(db_engine, seq_key)
                continue

        try:
            manifest_object = create_manifest_object(
                config,
                sample_accession,
                study_accession,
                submission_row,
                run_ref=run_ref,
            )
            manifest_file = create_manifest(manifest_object, is_broker=config.is_broker)
        except Exception as e:
            error_msg = f"Manifest creation failed for accession {row.accession} with error {e}"
            logger.error(error_msg)
            update_assembly_error(
                db_engine,
                [error_msg],
                seq_key=asdict(row.pkey),
                update_type="creation",
            )
            continue

        update_values: dict[str, Any] = {"status": Status.SUBMITTING}
        number_rows_updated = update_db_where_conditions(
            db_engine,
            model_class=AssemblyTableEntry,
            conditions=asdict(seq_key),
            update_values=update_values,
        )
        if number_rows_updated != 1:
            # state not correctly updated - do not start submission
            logger.warning(
                "assembly_table: Status update from READY to SUBMITTING failed - "
                "not starting submission."
            )
            continue
        logger.info(f"Starting assembly creation for accession {row.accession}")
        segment_order = get_segment_order(submission_row.unaligned_nucleotide_sequences)

        # Actual webin-cli command is run here
        assembly_creation_results: CreationResult = create_ena_assembly(
            config=config,
            manifest_filename=manifest_file,
            center_name=center_name,
        )
        if assembly_creation_results.result:
            assembly_creation_results.result["segment_order"] = segment_order
            update_values = {
                "status": Status.WAITING,
                "result": assembly_creation_results.result,
            }
            logger.info(
                f"Assembly creation succeeded for {seq_key.accession} version {seq_key.version}"
            )
            update_with_retry(
                db_engine=db_engine,
                conditions=asdict(seq_key),
                update_values=update_values,
                model_class=AssemblyTableEntry,
            )
        else:
            update_assembly_error(
                db_engine,
                assembly_creation_results.errors,
                seq_key=asdict(row.pkey),
                update_type="creation",
            )


_last_ena_check: datetime | None = None


def assembly_table_update(db_engine: Engine, config: Config, time_threshold: int = 5):
    """
    - time_threshold (minutes)
    1. Find all entries in assembly_table in state WAITING
    2. If over time_threshold since last check, check if accession exists in ENA
    3. If (exists): update state to SUBMITTED with results
    """
    global _last_ena_check  # noqa: PLW0603
    conditions = {"status": Status.WAITING}
    waiting = find_conditions_in_db(db_engine, AssemblyTableEntry, conditions=conditions)
    if len(waiting) > 0:
        logger.debug(f"Found {len(waiting)} entries in assembly_table in status WAITING")
    # Check if ENA has assigned an accession, don't do this too frequently
    now = datetime.now(tz=pytz.utc)
    if not _last_ena_check or now - timedelta(minutes=time_threshold) > _last_ena_check:
        logger.debug("Checking state in ENA")
        for row in waiting:
            seq_key = row.pkey
            submission_rows = find_conditions_in_db(
                db_engine, SubmissionTableEntry, conditions=asdict(seq_key)
            )
            if len(submission_rows) == 0:
                error_msg = f"Entry {row.accession} not found in submitting_table"
                raise RuntimeError(error_msg)
            organism = config.enaOrganisms[submission_rows[0].organism]
            # Previous means from the last time the entry was checked, from db
            segment_order = row.result.get("segment_order") if row.result else None
            erz_accession = row.result.get("erz_accession") if row.result else None
            if not erz_accession or not segment_order:
                logger.warning(
                    f"Missing erz_accession or segment_order for {seq_key.accession} version "
                    f"{seq_key.version} - cannot check ENA for accession yet."
                )
                continue
            new_result: CreationResult = get_ena_analysis_process(
                config, cast(str, erz_accession), cast(list[str], segment_order), organism
            )
            _last_ena_check = now

            if not new_result.result:
                continue

            result_contains_gca_accession = EnaResultField.GCA in new_result.result
            result_contains_insdc_accession = any(
                key.startswith(EnaResultField.INSDC_ACCESSION_FULL_PREFIX)
                for key in new_result.result
            )

            if not (result_contains_gca_accession and result_contains_insdc_accession):
                if row.result == new_result.result:
                    continue
                status = Status.WAITING
                logger.info(
                    f"Assembly partially accessioned by ENA for {seq_key.accession} "
                    f"version {seq_key.version}"
                )
            else:
                status = Status.SUBMITTED
                logger.info(
                    f"Assembly accessioned by ENA for {seq_key.accession} version {seq_key.version}"
                )
            update_with_retry(
                db_engine=db_engine,
                conditions=asdict(seq_key),
                update_values={
                    "status": status,
                    "result": new_result.result,
                    "finished_at": datetime.now(tz=pytz.utc),
                },
                model_class=AssemblyTableEntry,
                reraise=False,
            )


def assembly_table_handle_errors(
    db_engine: Engine,
    config: Config,
    slack_config: SlackConfig,
    last_retry_time: datetime | None,
) -> datetime | None:
    """
    1. Find all entries in assembly_table in state HAS_ERRORS or SUBMITTING
        over submitting_time_threshold_min
    2. If time since last slack notification is over slack_retry_threshold_min send notification
    3. Trigger retry if time since last retry is over retry_threshold_min
    """
    entries_waiting = find_waiting_in_db(db_engine, time_threshold=config.waiting_threshold_hours)
    entries_with_errors = find_errors_or_stuck_in_db(
        db_engine,
        AssemblyTableEntry,
        time_threshold=config.submitting_time_threshold_min,
    )

    messages = []

    if entries_waiting:
        top3_accessions = [entry.accession for entry in entries_waiting[:3]]
        msg = (
            f"{config.backend_url}: ENA Submission pipeline found "
            f"{len(entries_waiting)} entries in assembly_table in "
            f"status WAITING for over {config.waiting_threshold_hours}h. "
            f"First accessions: {top3_accessions}"
        )
        messages.append(msg)

    if entries_with_errors:
        msg = (
            f"{config.backend_url}: ENA Submission pipeline found "
            f"{len(entries_with_errors)} entries in assembly_table in status"
            f" HAS_ERRORS or SUBMITTING for over {config.submitting_time_threshold_min}m"
        )
        messages.append(msg)

        last_retry_time = retry_failed_submissions_for_matching_errors(
            entries_with_errors,
            db_engine,
            model_class=AssemblyTableEntry,
            config=config,
            last_retry=last_retry_time,
        )
        # TODO: Query ENA to check if assembly has in fact been created
        # If created update assembly_table
        # If not retry 3 times, then raise for manual intervention

    if messages:
        now = datetime.now(tz=pytz.utc)
        logger.info("\n".join(messages))
        send_slack_notification(
            "\n".join(messages),
            slack_config,
            time=now,
            slack_retry_threshold_min=config.slack_retry_threshold_min,
        )

    return last_retry_time


def create_assembly(config: Config, stop_event: threading.Event):
    db_engine = db_init(config.db_password, config.db_username, config.db_url)
    slack_config = slack_conn_init(
        slack_hook_default=config.slack_hook,
        slack_token_default=config.slack_token,
        slack_channel_id_default=config.slack_channel_id,
    )
    last_retry_time: datetime | None = None

    while True:
        if stop_event.is_set():
            logger.warning("create_assembly stopped due to exception in another task")
            return
        logger.debug("Checking for assemblies to create")
        submission_table_start(db_engine)
        submission_table_update(db_engine)

        assembly_table_create(db_engine, config)
        assembly_table_update(db_engine, config, time_threshold=config.min_between_ena_checks)
        last_retry_time = assembly_table_handle_errors(
            db_engine, config, slack_config, last_retry_time
        )
        if stop_event.wait(timeout=config.time_between_iterations):
            logger.info("create_assembly stopped due to exception in another task")
            return
