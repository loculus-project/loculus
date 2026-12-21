"""Read responses of get-released-data-changes.

They hold every released version of each changed accession, then one
`{"removedAccession": ...}` line per changed accession without a released version left.
"""

from __future__ import annotations

import io
from pathlib import Path

import orjson
import zstandard


def split_changes(changes_path: Path, records_path: Path, accessions_path: Path) -> set[str]:
    """Write the records to `records_path` (zstd NDJSON) and every accession to replace, those
    of the records and the removed ones, to `accessions_path`. Returns those accessions."""
    accessions: set[str] = set()
    with (
        changes_path.open("rb") as source,
        zstandard.ZstdDecompressor().stream_reader(source) as reader,
        records_path.open("wb") as target,
        zstandard.ZstdCompressor().stream_writer(target) as writer,
    ):
        for raw_line in io.BufferedReader(reader):  # type: ignore[arg-type]
            line = raw_line.strip()
            if not line:
                continue
            parsed = orjson.loads(line)
            if "removedAccession" in parsed:
                accessions.add(str(parsed["removedAccession"]))
                continue
            accessions.add(str(parsed["metadata"]["accession"]))
            writer.write(line + b"\n")
    accessions_path.write_text("".join(f"{a}\n" for a in sorted(accessions)), encoding="utf-8")
    return accessions
