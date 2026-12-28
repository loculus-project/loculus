"""Build or update the SILO database with the RhyDB Python bindings, in a subprocess (see
instruct_silo.py) so that its memory is freed afterwards and a failure saves nothing.

Arguments: <config> builds the database from all data in the input directory.
<config> <changes> <changed accessions> <total records> applies changes to the latest checkpoint.
"""

from __future__ import annotations

import sys
from pathlib import Path

import yaml
import zstandard
from rhydb import Database

ACCESSION_COLUMN = "accession"
CHANGES_ARGUMENT_COUNT = 5


def _read_config(preprocessing_config: Path) -> dict:
    return yaml.safe_load(preprocessing_config.read_text(encoding="utf-8"))


def preprocess(preprocessing_config: Path) -> None:
    config = _read_config(preprocessing_config)
    input_dir = Path(config["inputDirectory"])
    database = Database()
    database.preprocess(
        database_config=input_dir / config.get("databaseConfig", "database_config.yaml"),
        reference_genomes=input_dir / config["referenceGenomeFilename"],
        input_file=input_dir / config["ndjsonInputFilename"],
        lineage_definitions=[
            input_dir / name for name in config.get("lineageDefinitionFilenames", [])
        ],
    )
    database.save_checkpoint(config["outputDirectory"])


def _string_set_literal(values: list[str]) -> str:
    escaped = (value.replace("'", "''") for value in values)
    return "{" + ", ".join(f"'{value}'" for value in escaped) + "}"


def apply_changes(
    preprocessing_config: Path,
    compressed_changes: Path,
    changed_accessions: Path,
    total_records: int,
) -> None:
    config = _read_config(preprocessing_config)
    changes = compressed_changes.with_suffix("")
    with compressed_changes.open("rb") as source, changes.open("wb") as target:
        zstandard.ZstdDecompressor().copy_stream(source, target)
    accessions = changed_accessions.read_text(encoding="utf-8").split()

    database = Database(config["outputDirectory"])
    # Delete every version of the changed accessions first, so that appending creates no duplicates
    database.query(
        f"delete(data, where := in({ACCESSION_COLUMN}, {_string_set_literal(accessions)}))"
    )
    if changes.stat().st_size > 0:
        database.append_data_from_file("data", str(changes))
    row_count = len(database.get_filtered_bitmap("data", ""))
    if row_count != total_records:
        msg = f"Expected {total_records} rows but the database has {row_count}"
        raise RuntimeError(msg)
    database.save_checkpoint(config["outputDirectory"])


if __name__ == "__main__":
    if len(sys.argv) == CHANGES_ARGUMENT_COUNT:
        apply_changes(Path(sys.argv[1]), Path(sys.argv[2]), Path(sys.argv[3]), int(sys.argv[4]))
    else:
        preprocess(Path(sys.argv[1]))
