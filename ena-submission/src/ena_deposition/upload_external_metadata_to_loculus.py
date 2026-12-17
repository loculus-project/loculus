# This script collects the results of the ENA submission and uploads the results to Loculus

import logging
import threading
from dataclasses import asdict
from datetime import datetime
from typing import Any

import pytz
from sqlalchemy import Engine

from ena_deposition.call_loculus import submit_external_metadata

from .config import (
    Config,
    EnaOrganismDetails,
    EnaResultField,
)
from .notifications import SlackConfig, send_slack_notification, slack_conn_init
from .submission_db_helper import (
    AssemblyTableEntry,
    ProjectTableEntry,
    RawReadsTableEntry,
    SampleTableEntry,
    SubmissionTableEntry,
    db_init,
    find_conditions_in_db,
    find_stuck_in_submission_db,
    update_with_retry,
)
from .submission_types import StatusAll

logger = logging.getLogger(__name__)


def _get_result_of_single_db_record[
    T: SampleTableEntry | ProjectTableEntry | AssemblyTableEntry | RawReadsTableEntry
](
    db_engine: Engine,
    model_class: type[T],
    conditions: dict[str, Any],
) -> dict[str, Any]:
    """Helper to get the result field from a single record with validation."""
    entries = find_conditions_in_db(db_engine, model_class, conditions=conditions)

    if not entries:
        return {}

    if len(entries) > 1:
        msg = (
            f"Expected 1 record in {model_class.__tablename__} for conditions: {conditions}, "
            f"but found {len(entries)} records."
        )
        raise ValueError(msg)

    result = entries[0].result
    if result is None:
        return {}

    return result


def get_bioproject_accession_from_db(
    db_engine: Engine, config: Config, project_id: int | None
) -> dict[str, str]:
    if project_id is None:
        return {}
    result = _get_result_of_single_db_record(
        db_engine, ProjectTableEntry, conditions={"project_id": project_id}
    )

    if not result or EnaResultField.BIOPROJECT not in result:
        return {}

    return {config.loculus_accession_fields.bioproject: result[EnaResultField.BIOPROJECT]}


def get_biosample_accession_from_db(
    db_engine: Engine, config: Config, accession: str, version: int
) -> dict[str, str]:
    result = _get_result_of_single_db_record(
        db_engine,
        SampleTableEntry,
        conditions={"accession": accession, "version": version},
    )

    if not result or EnaResultField.BIOSAMPLE not in result:
        return {}

    return {config.loculus_accession_fields.biosample: result[EnaResultField.BIOSAMPLE]}


def get_run_accession_from_db(
    db_engine: Engine, config: Config, accession: str, version: int, submit_raw_reads: bool
) -> tuple[dict[str, str], bool]:
    """Return run accession and a boolean indicating whether the raw reads upload is complete"""
    if not submit_raw_reads:
        return {}, True
    result = _get_result_of_single_db_record(
        db_engine,
        RawReadsTableEntry,
        conditions={"accession": accession, "version": version},
    )

    if not result or EnaResultField.RUN not in result:
        return {}, False

    return {config.loculus_accession_fields.run: result[EnaResultField.RUN]}, True


def get_assembly_accessions_from_db(
    db_engine: Engine,
    config: Config,
    accession: str,
    version: int,
    organism: EnaOrganismDetails,
) -> tuple[dict[str, str], dict[str, str], bool]:
    """Return assembly accessions and a boolean indicating whether all assembly submissions
    are complete"""
    result = _get_result_of_single_db_record(
        db_engine,
        AssemblyTableEntry,
        conditions={"accession": accession, "version": version},
    )

    if not result:
        return {}, {}, False

    versioned_data = {}
    data = {}
    all_present = True

    if gca := result.get(EnaResultField.GCA):
        versioned_data[config.loculus_accession_fields.gca] = gca
    else:
        all_present = False

    segment_names = result.get("segment_order", [])
    for segment in segment_names:
        segment_suffix = f"_{segment}" if organism.is_multi_segment() else ""

        base_key = f"{EnaResultField.INSDC_ACCESSION_PREFIX}{segment_suffix}"
        if base_key in result:
            data[f"{config.loculus_accession_fields.insdc_accession_prefix}{segment_suffix}"] = (
                result[base_key]
            )
        else:
            all_present = False

        full_key = f"{EnaResultField.INSDC_ACCESSION_FULL_PREFIX}{segment_suffix}"
        if full_key in result:
            versioned_data[
                f"{config.loculus_accession_fields.insdc_accession_full_prefix}{segment_suffix}"
            ] = result[full_key]
        else:
            all_present = False

    return data, versioned_data, all_present


def get_external_metadata_to_upload(
    db_engine: Engine, entry: SubmissionTableEntry, config: Config
) -> tuple[list[dict[str, Any]], bool]:
    """Get external metadata to upload to Loculus for a given submission entry, and a boolean
    indicating whether all accessions have been received from ENA for this entry.

    Returns up to two NDJSON payloads for the backend:
    - accession-scoped (no `version`): bioproject, biosample and unversioned INSDC accessions.
      These describe the sample/project rather than the specific sequence, so they also
      apply to later revisions of the accession (until the revision itself is deposited and
      re-sends them). Omitted if empty.
    - accession-version-scoped: run accession and assembly accessions (GCA, versioned INSDC
      accessions), as these refer to the exact raw reads/sequence that was deposited -
      a revision with updated raw reads gets a new run. Also sent if empty, as this tells the
      backend that the deposition of this accession version is in progress.
    """
    accession = entry.accession
    version = entry.version
    organism = config.enaOrganisms[entry.organism]

    bioproject_accession = get_bioproject_accession_from_db(db_engine, config, entry.project_id)
    biosample_accession = get_biosample_accession_from_db(db_engine, config, accession, version)
    run_accession, run_accession_not_missing = get_run_accession_from_db(
        db_engine, config, accession, version, entry.submit_raw_reads
    )
    assembly_accession, versioned_assembly_accession, all_assemblies_present = (
        get_assembly_accessions_from_db(db_engine, config, accession, version, organism)
    )

    accession_metadata = {
        **bioproject_accession,
        **biosample_accession,
        **assembly_accession,
    }
    version_payload = {
        "accession": accession,
        "version": version,
        "externalMetadata": {
            **versioned_assembly_accession,
            **run_accession,
        },
    }
    payloads: list[dict[str, Any]] = [version_payload]
    if accession_metadata:
        payloads.insert(0, {"accession": accession, "externalMetadata": accession_metadata})

    return payloads, all(
        [
            bioproject_accession,
            biosample_accession,
            run_accession_not_missing,
            all_assemblies_present,
        ]
    )


def merged_external_metadata(payloads: list[dict[str, Any]]) -> dict[str, Any]:
    """All external metadata fields of the given payloads, regardless of scope."""
    merged: dict[str, Any] = {}
    for payload in payloads:
        merged.update(payload.get("externalMetadata", {}))
    return merged


def get_external_metadata_and_send_to_loculus(db_engine: Engine, config: Config) -> None:
    for status in (
        StatusAll.READY_TO_SUBMIT,
        StatusAll.SUBMITTED_PROJECT,
        StatusAll.SUBMITTED_SAMPLE,
        StatusAll.SUBMITTED_RAW_READS,
        StatusAll.SUBMITTING_ASSEMBLY,
        StatusAll.SUBMITTED_ALL,
    ):
        for entry in find_conditions_in_db(
            db_engine,
            SubmissionTableEntry,
            conditions={"status_all": status},
        ):
            payloads, all_present = get_external_metadata_to_upload(db_engine, entry, config)
            seq_key = entry.pkey

            previously_uploaded: dict[str, Any] = entry.external_metadata or {}
            new_external_metadata = merged_external_metadata(payloads)

            # Nothing was sent yet if external_metadata is None, then also send empty metadata
            if entry.external_metadata is None or any(
                previously_uploaded.get(key) != value
                for key, value in new_external_metadata.items()
            ):
                try:
                    submit_external_metadata(
                        payloads,
                        config,
                        entry.organism,
                    )
                    logger.info(
                        f"External metadata update for {seq_key} succeeded. "
                        f"Old data: {previously_uploaded}, "
                        f"new data: {new_external_metadata}"
                    )
                except Exception as e:
                    logger.exception(
                        f"Submitting external metadata to backend failed for {seq_key}: {e}"
                    )
                    continue
                try:
                    update_with_retry(
                        db_engine,
                        conditions=asdict(seq_key),
                        update_values={
                            "external_metadata": new_external_metadata,
                        },
                        model_class=SubmissionTableEntry,
                    )
                except Exception as e:
                    logger.exception(
                        f"Failed to add new state of submitted external metadata to db for "
                        f"{seq_key}: {e}"
                    )
                    continue
            if status == StatusAll.SUBMITTED_ALL and all_present:
                try:
                    update_with_retry(
                        db_engine,
                        conditions=asdict(seq_key),
                        update_values={
                            "status_all": StatusAll.SENT_TO_LOCULUS,
                            "finished_at": datetime.now(tz=pytz.utc),
                        },
                        model_class=SubmissionTableEntry,
                    )
                except Exception as e:
                    logger.exception(
                        f"Failed to update status_all for {seq_key} to "
                        f"{StatusAll.SENT_TO_LOCULUS}: {e}"
                    )
                    update_with_retry(
                        db_engine,
                        conditions=asdict(seq_key),
                        update_values={
                            "status_all": StatusAll.HAS_ERRORS_EXT_METADATA_UPLOAD,
                            "finished_at": datetime.now(tz=pytz.utc),
                        },
                        model_class=SubmissionTableEntry,
                    )


def upload_handle_errors(
    db_engine: Engine,
    config: Config,
    slack_config: SlackConfig,
    time_threshold: int = 15,
    slack_retry_threshold_min: int = 12 * 60,
):
    """
    - time_threshold: (minutes)
    - slack_retry_threshold_min: (minutes)

    1. Find all entries in submission_table in state HAS_ERRORS_EXT_METADATA_UPLOAD
       over time_threshold
    2. If time since last slack_notification is over slack_retry_threshold_min send notification
    """
    entries_with_errors = find_stuck_in_submission_db(
        db_engine,
        time_threshold=time_threshold,
    )
    if len(entries_with_errors) > 0:
        error_msg = (
            f"{config.backend_url}: ENA Submission pipeline found {len(entries_with_errors)} "
            f"entries in submission_table in status HAS_ERRORS_EXT_METADATA_UPLOAD "
            f"for over {time_threshold}"
        )
        send_slack_notification(
            error_msg,
            slack_config,
            time=datetime.now(tz=pytz.utc),
            slack_retry_threshold_min=slack_retry_threshold_min,
        )


def upload_external_metadata(config: Config, stop_event: threading.Event):
    db_engine = db_init(config.db_password, config.db_username, config.db_url)
    slack_config = slack_conn_init(
        slack_hook_default=config.slack_hook,
        slack_token_default=config.slack_token,
        slack_channel_id_default=config.slack_channel_id,
    )

    while True:
        if stop_event.is_set():
            logger.warning("upload_external_metadata stopped due to exception in another task")
            return
        logger.debug("Checking for external metadata to upload to Loculus")
        get_external_metadata_and_send_to_loculus(db_engine, config)
        upload_handle_errors(
            db_engine,
            config,
            slack_config,
        )
        if stop_event.wait(timeout=config.time_between_iterations):
            logger.info("upload_external_metadata stopped due to exception in another task")
            return
