# ruff: noqa: PLC0414
import gzip

import pytest
from test_deacon import FIXTURES_DIR, _config, _parse_fastq_records, _random_read
from test_deacon import deacon_index as deacon_index
from test_deacon import deacon_server as deacon_server

from raw_reads_processing import process_files
from raw_reads_processing.datatypes import FileIdAndNameAndReadUrl, RequestWithFiles

R1, R2 = "reads_1.fastq.gz", "reads_2.fastq.gz"
HUMAN = _parse_fastq_records(FIXTURES_DIR / "test_small_1.fastq")[:3]
CLEAN = [_random_read()] * 5
WRONG_BASE = ("X" * 150, "I" * 150)
WRONG_LENGTH = ("A" * 150, "I" * 149)
LONG_HEADER = "read{} " + "x" * 300


def _fastq(records: list[tuple[str, str]], header: str = "read{}") -> bytes:
    return gzip.compress(
        "".join(
            f"@{header.format(i)}\n{sequence}\n+\n{quality}\n"
            for i, (sequence, quality) in enumerate(records)
        ).encode()
    )


@pytest.mark.usefixtures("readtools_jar", "deacon_index")
@pytest.mark.parametrize(
    ("contents", "expected"),
    [
        pytest.param(
            [_fastq(HUMAN, LONG_HEADER)],
            [([R1], "header is longer"), ([R1], "map to the human genome")],
            id="long headers and human reads",
        ),
        pytest.param(
            [_fastq([*CLEAN, *CLEAN], LONG_HEADER), _fastq([*CLEAN, WRONG_BASE])],
            [([R1], "header is longer"), ([R2], "valid IUPAC codes")],
            id="a different problem in each file",
        ),
        pytest.param(
            [_fastq(CLEAN, LONG_HEADER)] * 2,
            [([R1, R2], "header is longer")],
            id="the same problem in both files",
        ),
        pytest.param(
            [b"not compressed", _fastq(CLEAN, LONG_HEADER)],
            [([R1], "not gzip-compressed"), ([R2], "header is longer")],
            id="a damaged file and a readable one",
        ),
        pytest.param(
            [b"not compressed", b"not compressed"],
            [([R1], "not gzip-compressed"), ([R2], "not gzip-compressed")],
            id="two damaged files",
        ),
        pytest.param(
            [_fastq(CLEAN), _fastq(CLEAN, "other{}")],
            [([R1, R2], f"paired reads between {R1} and {R2}")],
            id="files that do not belong together",
        ),
        pytest.param(
            [_fastq([*CLEAN * 21, WRONG_LENGTH])],
            [([R1], "must be the same length")],
            id="a broken read that makes deacon fail",
        ),
    ],
)
def test_every_problem_is_reported(monkeypatch, contents, expected):
    monkeypatch.setattr(
        process_files,
        "download_file",
        lambda config, file, save_path, deadline: save_path.write_bytes(
            contents[int(file.fileId)]
        ),
    )
    files = [
        FileIdAndNameAndReadUrl(fileId=str(i), name=name, url="")
        for i, name in enumerate([R1, R2][: len(contents)])
    ]

    errors = process_files.validate_raw_reads_submission(
        _config(), RequestWithFiles(accessionVersion="LOC_0001.1", files=files)
    )

    assert [error.fileNames for error in errors] == [names for names, _ in expected]
    for error, (_, message) in zip(errors, expected, strict=True):
        assert message in error.message
