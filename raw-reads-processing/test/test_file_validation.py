import gzip
import subprocess
import sys
from pathlib import Path

import pytest
from Bio import bgzf

from raw_reads_processing import file_format_validation
from raw_reads_processing.errors import InvalidSubmission, ProcessingFailure
from raw_reads_processing.file_format_validation import (
    GZIP_MAGIC,
    FileFormat,
    _parse_validation_error,
    validate_compression,
    validate_file_extensions,
    validate_file_numbers,
    validate_with_readtools,
)

VALID_SINGLE_END = """\
@seq1
ACGTACGTAC
+
IIIIIIIIII
@seq2
ACGTACGTAC
+
IIIIIIIIII
@seq3
ACGTACGTAC
+
IIIIIIIIII
"""

VALID_R1 = """\
@seq1/1
ACGTACGTAC
+
IIIIIIIIII
@seq2/1
ACGTACGTAC
+
IIIIIIIIII
"""

VALID_R2 = """\
@seq1/2
TGCATGCATG
+
IIIIIIIIII
@seq2/2
TGCATGCATG
+
IIIIIIIIII
"""

FASTA_STYLE_HEADER = """\
>seq1
ACGTACGTAC
+
IIIIIIIIII
"""

NON_IUPAC_BASE = """\
@seq1
ACGTAXGTAC
+
IIIIIIIIII
"""

LENGTH_MISMATCH = """\
@seq1
ACGTACGTAC
+
IIIII
"""

# Real interleaved FASTQ (e.g. as downloaded from SRA) gives both mates of a
# pair the *same* read name, with mate 1 and mate 2 adjacent in one file.
INTERLEAVED_SAME_NAME = """\
@read1
ACGTACGTAC
+
IIIIIIIIII
@read1
TGCATGCATG
+
IIIIIIIIII
@read2
ACGTACGTAC
+
IIIIIIIIII
@read2
TGCATGCATG
+
IIIIIIIIII
"""

# Illumina/CASAVA-style interleaved file: mates are distinguished by the
# "1:N:0:..." / "2:N:0:..." read-number field, so names are unique and
# readtools' own duplicate-name check does not catch it.
CASAVA_INTERLEAVED_SINGLE_FILE = """\
@M00001:1:000000000-A1B2C:1:1101:15000:1000 1:N:0:ACGTACGT
ACGTACGTAC
+
IIIIIIIIII
@M00001:1:000000000-A1B2C:1:1101:15000:1000 2:N:0:ACGTACGT
TGCATGCATG
+
IIIIIIIIII
@M00001:1:000000000-A1B2C:1:1101:15001:1000 1:N:0:ACGTACGT
ACGTACGTAC
+
IIIIIIIIII
@M00001:1:000000000-A1B2C:1:1101:15001:1000 2:N:0:ACGTACGT
TGCATGCATG
+
IIIIIIIIII
"""

FIXTURES_DIR = Path(__file__).parent / "fixtures"


def _write(tmp_path: Path, name: str, content: str) -> str:
    file_path = tmp_path / name
    file_path.write_text(content)
    return str(file_path)


@pytest.mark.usefixtures("readtools_jar")
def test_valid_single_end_fastq_passes(tmp_path):
    reads = _write(tmp_path, "reads.fastq", VALID_SINGLE_END)
    assert (
        validate_with_readtools({"reads.fastq": Path(reads)}, FileFormat.FASTQ) is None
    )


@pytest.mark.usefixtures("readtools_jar")
def test_valid_paired_end_fastq_passes(tmp_path):
    r1 = _write(tmp_path, "R1.fastq", VALID_R1)
    r2 = _write(tmp_path, "R2.fastq", VALID_R2)
    assert (
        validate_with_readtools(
            {"R1.fastq": Path(r1), "R2.fastq": Path(r2)}, FileFormat.FASTQ
        )
        is None
    )


@pytest.mark.usefixtures("readtools_jar")
def test_fasta_style_header_is_rejected(tmp_path):
    reads = _write(tmp_path, "bad_header.fastq", FASTA_STYLE_HEADER)
    with pytest.raises(InvalidSubmission) as exc_info:
        validate_with_readtools({"bad_header.fastq": Path(reads)}, FileFormat.FASTQ)
    assert "must start with @" in exc_info.value.error.message


@pytest.mark.usefixtures("readtools_jar")
def test_non_iupac_base_is_rejected(tmp_path):
    reads = _write(tmp_path, "bad_base.fastq", NON_IUPAC_BASE)
    with pytest.raises(InvalidSubmission) as exc_info:
        validate_with_readtools({"bad_base.fastq": Path(reads)}, FileFormat.FASTQ)
    assert "IUPAC" in exc_info.value.error.message


@pytest.mark.usefixtures("readtools_jar")
def test_length_mismatch_is_rejected(tmp_path):
    reads = _write(tmp_path, "bad_length.fastq", LENGTH_MISMATCH)
    with pytest.raises(InvalidSubmission) as exc_info:
        validate_with_readtools({"bad_length.fastq": Path(reads)}, FileFormat.FASTQ)
    assert "same length" in exc_info.value.error.message


@pytest.mark.usefixtures("readtools_jar")
def test_interleaved_fastq_in_single_file_is_rejected(tmp_path):
    """readtools validates single-file FASTQ as unpaired, so two reads sharing
    a name (as mates do in an interleaved file) trip its duplicate-read-name
    check, even though the file itself is well-formed FASTQ.
    """
    reads = _write(tmp_path, "interleaved.fastq", INTERLEAVED_SAME_NAME)
    with pytest.raises(InvalidSubmission) as exc_info:
        validate_with_readtools({"interleaved.fastq": Path(reads)}, FileFormat.FASTQ)
    message = exc_info.value.error.message
    assert "The same read name appears more than once in this file" in message
    # readtools reports its duplicate read names in an unspecified order
    assert 'for example "read1"' in message or 'for example "read2"' in message
    assert "de-interleaved files" in message
    # The verbose per-read readtools lines are collapsed into the single hint.
    assert "occurrences of read name" not in message


@pytest.mark.usefixtures("readtools_jar")
def test_deinterleaved_paired_reads_pass(tmp_path):
    """The same mate pairs as test_interleaved_fastq_in_single_file_is_rejected,
    but split into R1/R2 files as validate_file_format expects for paired-end input.
    """
    r1 = _write(
        tmp_path,
        "R1.fastq",
        "@read1\nACGTACGTAC\n+\nIIIIIIIIII\n@read2\nACGTACGTAC\n+\nIIIIIIIIII\n",
    )
    r2 = _write(
        tmp_path,
        "R2.fastq",
        "@read1\nTGCATGCATG\n+\nIIIIIIIIII\n@read2\nTGCATGCATG\n+\nIIIIIIIIII\n",
    )
    assert (
        validate_with_readtools(
            {"R1.fastq": Path(r1), "R2.fastq": Path(r2)}, FileFormat.FASTQ
        )
        is None
    )


@pytest.mark.usefixtures("readtools_jar")
def test_casava_style_interleaved_single_file_passes(tmp_path):
    """readtools' single-file check only flags byte-identical read names, so
    an interleaved file using Illumina's "1:N:0:..." / "2:N:0:..." read-number
    convention (unique names) passes readtools.
    """
    reads = _write(tmp_path, "interleaved_casava.fastq", CASAVA_INTERLEAVED_SINGLE_FILE)
    assert (
        validate_with_readtools(
            {"interleaved_casava.fastq": Path(reads)}, FileFormat.FASTQ
        )
        is None
    )


@pytest.mark.usefixtures("readtools_jar")
def test_gzipped_fastq_is_recognized_and_passes(tmp_path):
    gz_path = tmp_path / "reads.fastq.gz"
    with gzip.open(gz_path, "wt") as f:
        f.write(VALID_SINGLE_END)
    assert (
        validate_with_readtools({"reads.fastq.gz": Path(gz_path)}, FileFormat.FASTQ)
        is None
    )


def _gz(tmp_path: Path, name: str, payload: bytes) -> Path:
    path = tmp_path / name
    with gzip.open(path, "wb") as f:
        f.write(payload)
    return path


def test_gzipped_files_pass(tmp_path):
    first = _gz(tmp_path, "reads.fastq.gz", VALID_SINGLE_END.encode())
    second = _gz(tmp_path, "reads2.fastq.gz", VALID_SINGLE_END.encode())
    assert (
        validate_compression(
            {"reads.fastq.gz": first, "reads2.fastq.gz": second}, FileFormat.FASTQ
        )
        is None
    )


def test_plain_file_named_gz_is_rejected(tmp_path):
    path = tmp_path / "stored"
    path.write_text(VALID_SINGLE_END)
    with pytest.raises(InvalidSubmission) as exc_info:
        validate_compression({"reads.fastq.gz": path}, FileFormat.FASTQ)
    assert "named as gzip-compressed" in exc_info.value.error.message


def test_double_gzipped_file_is_rejected(tmp_path):
    inner = gzip.compress(VALID_SINGLE_END.encode())
    path = _gz(tmp_path, "stored", inner)
    with pytest.raises(InvalidSubmission) as exc_info:
        validate_compression({"reads.fastq.gz": path}, FileFormat.FASTQ)
    assert "more than once" in exc_info.value.error.message


def test_truncated_gzip_is_reported_as_invalid_submission(tmp_path):
    """gzip raises EOFError here, not OSError - it must still become an annotation."""
    path = tmp_path / "stored"
    path.write_bytes(GZIP_MAGIC)
    with pytest.raises(InvalidSubmission) as exc_info:
        validate_compression({"reads.fastq.gz": path}, FileFormat.FASTQ)
    assert "appears to be truncated" in exc_info.value.error.message


def test_corrupt_gzip_is_reported_as_invalid_submission(tmp_path):
    path = tmp_path / "stored"
    # Create a gzip-looking file with a corrupt payload.
    path.write_bytes(GZIP_MAGIC + b"\x08\x00\x00\x00\x00\x00\x00\x03" + b"\xff" * 20)
    with pytest.raises(InvalidSubmission) as exc_info:
        validate_compression({"reads.fastq.gz": path}, FileFormat.FASTQ)
    assert "appears to be corrupt" in exc_info.value.error.message


def test_empty_file_named_gz_is_rejected(tmp_path):
    path = tmp_path / "stored"
    path.write_bytes(b"")
    with pytest.raises(InvalidSubmission) as exc_info:
        validate_compression({"reads.fastq.gz": path}, FileFormat.FASTQ)
    assert "named as gzip-compressed" in exc_info.value.error.message


def test_valid_bam_container_passes():
    assert (
        validate_compression({"reads.bam": FIXTURES_DIR / "valid.bam"}, FileFormat.BAM)
        is None
    )


@pytest.mark.parametrize("content", [b"@HD\tVN:1.6\n", b"CRAM\x03\x00"])
def test_non_bam_content_with_bam_extension_is_rejected(tmp_path, content):
    path = tmp_path / "stored"
    with bgzf.BgzfWriter(str(path), "wb") as handle:
        handle.write(content)
    with pytest.raises(InvalidSubmission) as error:
        validate_compression({"reads.bam": path}, FileFormat.BAM)
    assert error.value.error.fileNames == ["reads.bam"]


def test_missing_bam_is_a_processing_failure(tmp_path):
    with pytest.raises(ProcessingFailure, match="Could not read BAM file"):
        validate_compression({"reads.bam": tmp_path / "missing"}, FileFormat.BAM)


def test_bam_without_eof_marker_is_rejected(tmp_path):
    path = tmp_path / "stored"
    path.write_bytes((FIXTURES_DIR / "valid.bam").read_bytes()[:-28])
    with pytest.raises(InvalidSubmission) as error:
        validate_compression({"reads.bam": path}, FileFormat.BAM)
    assert "end-of-file marker" in error.value.error.message


def test_invalid_gzip_body_is_reported_as_invalid_submission(tmp_path):
    path = tmp_path / "stored"
    path.write_bytes(GZIP_MAGIC + b"not really a gzip member")
    with pytest.raises(InvalidSubmission) as exc_info:
        validate_compression({"reads.fastq.gz": path}, FileFormat.FASTQ)
    assert "contact the administrators" in exc_info.value.error.message


def _write_bytes(tmp_path: Path, name: str, data: bytes) -> str:
    file_path = tmp_path / name
    file_path.write_bytes(data)
    return str(file_path)


@pytest.mark.usefixtures("readtools_jar")
def test_valid_bam_passes(tmp_path):
    bam = _write_bytes(tmp_path, "reads.bam", (FIXTURES_DIR / "valid.bam").read_bytes())
    assert validate_with_readtools({"reads.bam": Path(bam)}, FileFormat.BAM) is None


@pytest.mark.usefixtures("readtools_jar")
def test_truncated_bam_is_rejected(tmp_path):
    truncated = (FIXTURES_DIR / "valid.bam").read_bytes()[:40]
    bam = _write_bytes(tmp_path, "truncated.bam", truncated)
    with pytest.raises(InvalidSubmission) as exc_info:
        validate_with_readtools({"truncated.bam": Path(bam)}, FileFormat.BAM)
    assert "FileTruncatedException" in exc_info.value.error.message


def test_parse_validation_error_extracts_detail_after_result_line():
    message = _parse_validation_error(
        "RESULT: INVALID\n  Sequence header must start with @: >seq1 at line 1 in fastq \n",
        "",
    )
    assert (
        message
        == "File validation failed while running ENA readtools. Sequence header must start with @: >seq1 at line 1 in fastq"
    )


def test_parse_validation_error_handles_qualified_result_line():
    """BAM/CRAM structural errors append a qualifier to the RESULT line, e.g.
    "RESULT: INVALID (file structure / parse error)" instead of the plain
    "RESULT: INVALID" that FASTQ content errors use.
    """
    message = _parse_validation_error(
        "RESULT: INVALID (file structure / parse error)\n"
        "  htsjdk.samtools.FileTruncatedException: Premature end of file: data stream\n",
        "INFO\tDeflaterFactory\tlibdeflate is available\n",
    )
    assert (
        message
        == "File validation failed while running ENA readtools. htsjdk.samtools.FileTruncatedException: Premature end of file: data stream"
    )


@pytest.mark.parametrize(
    "separator",
    [
        "",
        "\n  ",
    ],
)
def test_parse_validation_error_condenses_duplicate_read_name_spam(separator):
    """An interleaved FASTQ trips readtools' duplicate-read-name check once per
    shared pair. Test we collapse them into one hint with the first offending
    read name, and that it works for different separators.
    """
    read_names = [
        "ERR17356121.13 VH00852:178:AAJ7F5MM5:1:1101:5734:28792 length=121",
        "ERR17356121.17 VH00852:178:AAJ7F5MM5:1:1101:5866:23661 length=49",
        "ERR17356121.20 VH00852:178:AAJ7F5MM5:1:1101:5885:25952 length=120",
    ]
    raw = separator.join(
        f'Multiple (2) occurrences of read name "{name}"' for name in read_names
    )
    message = _parse_validation_error(f"RESULT: INVALID\n  {raw}\n", "")
    assert (
        f'more than once in this file (for example "{read_names[0]}"). This usually '
        in message
    )
    assert "occurrences of read name" not in message


def test_parse_validation_error_condenses_duplicates_among_other_errors():
    message = _parse_validation_error(
        "RESULT: INVALID\n"
        "  Sequence and quality strings must be the same length\n"
        '  Multiple (2) occurrences of read name "read1"\n'
        '  Multiple (2) occurrences of read name "read2"\n',
        "",
    )
    assert "The same read name appears more than once" in message
    assert "Sequence and quality strings must be the same length" in message
    assert "occurrences of read name" not in message


def test_parse_validation_error_leaves_unrelated_errors_untouched():
    message = _parse_validation_error(
        "RESULT: INVALID\n  Sequence and quality strings must be the same length\n", ""
    )
    assert message == (
        "File validation failed while running ENA readtools. "
        "Sequence and quality strings must be the same length"
    )


def test_parse_validation_error_falls_back_to_stderr():
    message = _parse_validation_error(
        "some unrelated crash output\n", "Exception in thread main: OutOfMemoryError\n"
    )
    assert (
        message
        == "File validation failed while running ENA readtools with error: Exception in thread main: OutOfMemoryErr..."
    )


def test_parse_validation_error_generic_fallback():
    message = _parse_validation_error("", "")
    assert message == "File validation failed while running ENA readtools."


def test_validation_timeout_is_reported_as_error(tmp_path, monkeypatch):
    reads = _write(tmp_path, "reads.fastq", VALID_SINGLE_END)

    def fake_run(args, **kwargs):
        raise subprocess.TimeoutExpired(cmd=args, timeout=kwargs["timeout"])

    monkeypatch.setattr(file_format_validation.subprocess, "run", fake_run)
    with pytest.raises(ProcessingFailure) as exc_info:
        validate_with_readtools(
            {"reads.fastq": Path(reads)}, FileFormat.FASTQ, timeout_seconds=1
        )
    assert "timed out" in str(exc_info.value)
    assert "1 second" in str(exc_info.value)


@pytest.mark.parametrize("file_name", ["reads.fastq.gz", "reads.fq.gz"])
def test_accepted_fastq_extensions(file_name):
    assert validate_file_extensions([file_name]) == FileFormat.FASTQ


@pytest.mark.parametrize("file_name", ["reads.bam", "READS.BAM"])
def test_bam_extension_is_recognized_when_enabled(file_name):
    assert (
        validate_file_extensions([file_name], accepted_formats=[FileFormat.BAM])
        == FileFormat.BAM
    )


@pytest.mark.parametrize("file_name", ["reads.bam", "READS.BAM"])
def test_bam_support_is_enabled(file_name):
    assert validate_file_extensions([file_name]) == FileFormat.BAM


@pytest.mark.parametrize("file_name", ["reads.sam", "reads.sam.gz", "reads.cram"])
def test_sam_and_cram_extensions_are_not_accepted_as_bam(file_name):
    with pytest.raises(InvalidSubmission):
        validate_file_extensions([file_name], accepted_formats=[FileFormat.BAM])


@pytest.mark.parametrize(
    "file_name",
    ["READS.FASTQ.GZ", "reads.Fq.Gz", "Reads.FastQ.gz"],
)
def test_fastq_extension_matching_is_case_insensitive(file_name):
    assert validate_file_extensions([file_name]) == FileFormat.FASTQ


@pytest.mark.parametrize("file_name", ["reads.fastq", "reads.fq", "READS.FASTQ"])
def test_uncompressed_fastq_is_rejected(file_name):
    with pytest.raises(InvalidSubmission) as exc_info:
        validate_file_extensions([file_name])
    assert "must be gzip-compressed" in exc_info.value.error.message
    assert ".fastq.gz, .fq.gz" in exc_info.value.error.message
    assert exc_info.value.error.fileNames == [file_name]


def test_uncompressed_fastq_is_reported_even_when_mixed_with_a_valid_file():
    with pytest.raises(InvalidSubmission) as exc_info:
        validate_file_extensions(["reads_1.fastq.gz", "reads_2.fastq"])
    assert "must be gzip-compressed" in exc_info.value.error.message
    assert exc_info.value.error.fileNames == ["reads_2.fastq"]


@pytest.mark.parametrize("file_name", ["reads.fastq.zst", "reads.fastq.bz2"])
def test_other_compression_formats_are_rejected(file_name):
    with pytest.raises(InvalidSubmission) as exc_info:
        validate_file_extensions([file_name])
    assert "File is not in accepted format" in exc_info.value.error.message


def test_unsupported_extension_is_rejected():
    with pytest.raises(InvalidSubmission) as exc_info:
        validate_file_extensions(["file.txt"])
    assert "File is not in accepted format" in exc_info.value.error.message
    assert "Accepted file extensions: .fastq.gz, .fq.gz" in exc_info.value.error.message


def test_mixed_formats_are_rejected_():
    with pytest.raises(InvalidSubmission) as exc_info:
        validate_file_extensions(
            ["reads.fastq.gz", "reads.bam"],
            accepted_formats=[FileFormat.FASTQ, FileFormat.BAM],
        )
    assert "mixed formats" in exc_info.value.error.message


def test_too_many_fastq_files_are_rejected():
    with pytest.raises(InvalidSubmission) as exc_info:
        validate_file_numbers(
            FileFormat.FASTQ,
            ["reads1.fastq.gz", "reads2.fastq.gz", "reads3.fastq.gz"],
        )
    assert "Too many FASTQ files" in exc_info.value.error.message


def test_too_many_bam_files_are_rejected():
    with pytest.raises(InvalidSubmission) as exc_info:
        validate_file_numbers(
            FileFormat.BAM,
            ["reads1.bam", "reads2.bam"],
        )
    assert "Too many BAM files" in exc_info.value.error.message


@pytest.mark.usefixtures("readtools_jar")
def test_null_byte_in_quoted_line_does_not_reach_the_error_message(tmp_path):
    gz_path = tmp_path / "reads.fastq.gz"
    with gzip.open(gz_path, "wb") as f:
        f.write(b"notes\x00more\n")

    with pytest.raises(InvalidSubmission) as exc_info:
        validate_with_readtools({"reads.fastq.gz": gz_path}, FileFormat.FASTQ)

    error = exc_info.value.error
    assert "\x00" not in error.message
    assert "\\u0000" not in error.model_dump_json()


def test_invalid_utf8_in_readtools_output_is_replaced(tmp_path, monkeypatch):
    reads = _write(tmp_path, "reads.fastq", VALID_SINGLE_END)
    real_run = subprocess.run
    script = (
        "import sys; "
        r"sys.stdout.buffer.write(b'RESULT: INVALID\n  bad byte \xff in header\n'); "
        "sys.exit(1)"
    )

    def fake_run(args, **kwargs):
        return real_run([sys.executable, "-c", script], **kwargs)

    monkeypatch.setattr(file_format_validation.subprocess, "run", fake_run)
    with pytest.raises(InvalidSubmission) as exc_info:
        validate_with_readtools({"reads.fastq": Path(reads)}, FileFormat.FASTQ)

    assert "bad byte \ufffd in header" in exc_info.value.error.message
    assert "\\ud" not in exc_info.value.error.model_dump_json()
