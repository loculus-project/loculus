# This script adds all approved sequences to the submission_table
# - this should trigger the submission process.

import json
import logging
import threading
from collections import defaultdict
from dataclasses import dataclass
from typing import Any

import requests
from sqlalchemy import Engine

from .config import Config
from .submission_db_helper import (
    SubmissionTableEntry,
    add_to_db,
    db_init,
    in_submission_table,
)
from .submission_types import AccessionVersion

logger = logging.getLogger(__name__)


@dataclass
class ENAOrganism:
    enaOrganismName: str  # noqa: N815
    referenceIdentifierField: str | None = None  # noqa: N815


def loculus_organism_to_ena_organism(config: Config) -> dict[str, list[ENAOrganism]]:
    loculus_organism_to_ena_organism: dict[str, list[ENAOrganism]] = defaultdict(list)
    for ena_organism, details in config.enaOrganisms.items():
        if details.loculusOrganism:
            if not details.referenceIdentifierField:
                error_msg = (
                    "Could not find referenceIdentifierField in enaOrganism "
                    f"config for {ena_organism}"
                )
                logger.error(error_msg)
                raise ValueError(error_msg) from None
            loculus_organism_to_ena_organism[details.loculusOrganism].append(
                ENAOrganism(
                    enaOrganismName=ena_organism,
                    referenceIdentifierField=details.referenceIdentifierField,
                )
            )
            continue
        loculus_organism_to_ena_organism[ena_organism].append(
            ENAOrganism(enaOrganismName=ena_organism)
        )
    return loculus_organism_to_ena_organism


def fetch_suppressed_accessions(config: Config) -> set[AccessionVersion]:
    """Return a set of accessions that are in the suppressed list."""
    try:
        response = requests.get(
            config.suppressed_list_url,
            timeout=60,
        )
        response.raise_for_status()
    except requests.exceptions.RequestException as e:
        logger.error(
            f"Failed to retrieve list of suppressed sequences due to requests exception: {e}"
        )
        raise e
    return {
        AccessionVersion.from_string(line.strip())
        for line in response.text.splitlines()
        if line.strip()
    }


def assign_ena_organism(
    entry: dict[str, Any],
    ena_organisms: list[ENAOrganism],
) -> str:
    """Assign the correct ena organism based on referenceIdentifierField if present."""
    if len(ena_organisms) == 1:
        return ena_organisms[0].enaOrganismName
    for ena_organism in ena_organisms:
        suborganism_field = ena_organism.referenceIdentifierField
        if (
            suborganism_field
            and entry["metadata"].get(suborganism_field) == ena_organism.enaOrganismName
        ):
            return ena_organism.enaOrganismName
    error_msg = (
        "Could not assign ena organism for entry with accessionVersion: "
        f"{entry['metadata']['accessionVersion']}"
    )
    raise ValueError(error_msg)


def update_entry(
    entry: dict[str, Any], config: Config, ena_organisms: list[ENAOrganism]
) -> dict[str, Any]:
    entry["organism"] = assign_ena_organism(entry, ena_organisms)

    for field, fallback_field in config.metadata_fallback_fields.items():
        if not entry["metadata"].get(field):
            entry["metadata"][field] = entry["metadata"].get(fallback_field)
    return entry


def prepare_entries(config: Config, entries: dict[str, Any]) -> dict[str, Any]:
    """Bring entries with Loculus organisms into the format of the approved list.
    Entries that already have an ENA organism keep it. Suppressed entries are removed."""
    organism_map = loculus_organism_to_ena_organism(config)
    suppressed_accessions = fetch_suppressed_accessions(config)
    prepared_entries: dict[str, Any] = {}
    for full_accession, entry in entries.items():
        if AccessionVersion.from_string(full_accession) in suppressed_accessions:
            logger.info(f"Skipping suppressed accession: {full_accession}")
            continue
        organism = entry["organism"]
        if organism in config.enaOrganisms:
            ena_organisms = [ENAOrganism(enaOrganismName=organism)]
        elif organism in organism_map:
            ena_organisms = organism_map[organism]
        else:
            msg = f"Organism {organism} of {full_accession} is not configured for ENA deposition"
            raise ValueError(msg)
        prepared_entries[full_accession] = update_entry(entry, config, ena_organisms)
    return prepared_entries


def upload_sequences(
    config: Config, db_engine: Engine, sequences_to_upload: dict[str, Any]
) -> list[str]:
    """Add new sequences to the submission_table in the database, return those that were added."""
    inserted: list[str] = []
    for full_accession, data in sequences_to_upload.items():
        accession_version = AccessionVersion.from_string(full_accession)
        if in_submission_table(
            db_engine,
            {"accession": accession_version.accession, "version": accession_version.version},
        ):
            continue
        entry = SubmissionTableEntry(
            accession=accession_version.accession,
            version=accession_version.version,
            group_id=data["metadata"]["groupId"],
            organism=data["organism"],
            seq_metadata=data["metadata"],
            submit_raw_reads=bool(
                data["metadata"].get(config.raw_reads_metadata_field)
                or data["metadata"].get(config.loculus_accession_fields.run)
            ),
            unaligned_nucleotide_sequences=data["unalignedNucleotideSequences"],
        )
        if add_to_db(db_engine, entry) is None:
            logger.error(f"Failed to insert {full_accession} into submission_table")
            continue
        logger.info(f"Inserted {full_accession} into submission_table")
        inserted.append(full_accession)
    return inserted


def trigger_submission_to_ena(
    config: Config, stop_event: threading.Event, input_file: str | None = None
):
    """Download the list of sequences to submit from GitHub and add them to the submission_table."""
    db_engine = db_init(config.db_password, config.db_username, config.db_url)

    if input_file:
        # Get sequences to upload from a file
        with open(input_file, encoding="utf-8") as json_file:
            sequences_to_upload: dict[str, Any] = json.load(json_file)
            upload_sequences(config, db_engine, sequences_to_upload)
            return

    while True:
        if stop_event.is_set():
            logger.warning("trigger_submission_to_ena stopped due to exception in another task")
            return
        logger.debug("Checking for new sequences to upload to submission_table")
        try:
            response = requests.get(config.approved_list_url, timeout=60)
            response.raise_for_status()
            sequences_to_upload = response.json()
            upload_sequences(config, db_engine, sequences_to_upload)
        except requests.exceptions.RequestException as e:
            logger.error(f"Failed to retrieve file due to requests exception: {e}")
        except Exception as upload_error:
            logger.error(f"Failed to upload sequences: {upload_error}")
        if stop_event.wait(timeout=config.min_between_github_requests * 60):
            logger.info("trigger_submission_to_ena stopped due to exception in another task")
            return
