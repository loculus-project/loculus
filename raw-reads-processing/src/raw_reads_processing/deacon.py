import itertools
import logging
import os
import statistics
import subprocess
from pathlib import Path
from typing import cast

from Bio.SeqIO.QualityIO import FastqGeneralIterator
from xopen import xopen

from raw_reads_processing.config import Config
from raw_reads_processing.datatypes import Annotation, DeaconSummary, FileName
from raw_reads_processing.errors import (
    DECOMPRESSION_ERRORS,
    FALSE_POSITIVE_HINT,
    InvalidSubmission,
    ProcessingFailure,
)

logger = logging.getLogger(__name__)

DEACON_INDEX_PATH = os.environ.get("DEACON_INDEX_PATH", "/data/deacon.idx")


def prepare_deacon_index() -> None:
    if not Path(DEACON_INDEX_PATH).is_file():
        raise RuntimeError(
            f"Deacon index not found at '{DEACON_INDEX_PATH}'. Please ensure the deacon index is mounted at the correct path."
        )


def start_deacon_server() -> subprocess.Popen:
    args = [
        "deacon",
        "server",
        "start",
    ]
    logger.debug("Starting Deacon server")

    return subprocess.Popen(args, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)


def stop_deacon_server(proc: subprocess.Popen) -> None:
    args = ["deacon", "--use-server", "server", "stop"]
    logger.debug("Stopping Deacon server")

    subprocess.run(
        args,
        check=False,
        stdout=subprocess.DEVNULL,
        stderr=subprocess.DEVNULL,
    )

    try:
        proc.wait(timeout=5)
    except subprocess.TimeoutExpired:
        logger.warning("Failed to stop Deacon server gracefully, sending SIGKILL")
        proc.kill()
        proc.wait()


_READ_LENGTH_SAMPLE_SIZE = 100


def median_read_length(
    path: Path, file_name: str, sample_size: int = _READ_LENGTH_SAMPLE_SIZE
) -> float:
    """Median read length over the first `sample_size` reads.

    xopen sniffs compression from the magic bytes, which matters because downloads
    are stored without their original extension.

    Read length should be homogeneous within a sequencing run, so a small sample from
    the start of the file is representative and costs only a few milliseconds.
    """
    try:
        with xopen(path, "rt", threads=0) as fh:
            lengths = [
                len(seq)
                for _, seq, _ in itertools.islice(FastqGeneralIterator(fh), sample_size)
            ]
    # A damaged file rather than a malformed record; subclasses ValueError.
    except UnicodeDecodeError as error:
        # The position is an offset into the decoder's chunk, not into the file.
        message = (
            f"File '{file_name}' contains invalid Unicode "
            f"(byte 0x{error.object[error.start]:02x}: {error.reason}). "
            f"{FALSE_POSITIVE_HINT}"
        )
        logger.error(message)
        raise InvalidSubmission(
            Annotation(fileNames=[file_name], message=message)
        ) from error
    # readtools reads only the start of the file, so a stream that ends early
    # further in reaches us intact.
    except tuple(DECOMPRESSION_ERRORS) as error:
        reason = DECOMPRESSION_ERRORS.get(type(error), "could not be decompressed.")
        message = f"File '{file_name}' {reason} {FALSE_POSITIVE_HINT}"
        logger.error(message)
        raise InvalidSubmission(
            Annotation(fileNames=[file_name], message=message)
        ) from error
    except ValueError as error:
        # Otherwise the submitter gets an "Internal error" that blames us for their file.
        message = f"Failed to parse file '{file_name}': {error} {FALSE_POSITIVE_HINT}"
        logger.error(message)
        raise InvalidSubmission(
            Annotation(fileNames=[file_name], message=message)
        ) from error
    if not lengths:
        message = (
            f"Failed to determine median read length for file '{file_name}'. "
            f"File may be empty or corrupted. {FALSE_POSITIVE_HINT}"
        )
        logger.error(message)
        raise InvalidSubmission(Annotation(fileNames=[file_name], message=message))
    return statistics.median(lengths)


def _deacon_a_for_reads(file_name_to_path: dict[FileName, Path], config: Config) -> int:
    """Pick the deacon `-a` k-mer threshold, sampling the first one or two input
    files to decide whether this is a short-read library.
    """
    observed_length = min(
        [
            median_read_length(path, file_name)
            for file_name, path in file_name_to_path.items()
        ],
        default=0.0,
    )
    short_reads = observed_length < config.short_reads_threshold
    deacon_a = config.deacon_a_short_reads if short_reads else config.deacon_a
    logger.info(
        f"Median read length ~{observed_length:.0f}bp "
        f"({'short' if short_reads else 'normal'}-read deacon params: -a {deacon_a})"
    )
    return deacon_a


def run_deacon_filter(
    file_name_to_path: dict[FileName, Path], data_dir: str, config: Config
) -> DeaconSummary:
    summary_json_path = Path(data_dir) / "summary.json"
    deacon_a = _deacon_a_for_reads(file_name_to_path, config)
    args = [
        "deacon",
        "--use-server",
        "filter",
        "--summary",
        summary_json_path,
        "-a",
        str(deacon_a),
        "-r",
        str(config.deacon_r),
        DEACON_INDEX_PATH,
        *file_name_to_path.values(),
    ]
    logger.debug(
        f"Running Deacon filter on '{', '.join(str(f) for f in file_name_to_path)}': {args}"
    )

    try:
        subprocess.run(
            args,
            check=True,
            capture_output=True,
            encoding="utf-8",
            errors="replace",
            timeout=config.deacon_filter_timeout_seconds,
        )
        return DeaconSummary.from_json(summary_json_path)
    except subprocess.TimeoutExpired:
        message = (
            f"Validation of files '{','.join(str(f) for f in file_name_to_path.values())}' "
            f"timed out after {config.deacon_filter_timeout_seconds} seconds."
        )
        logger.error(message)
        raise ProcessingFailure(message) from None
    except subprocess.CalledProcessError as error:
        # TODO: send a slack notification to alert the team that deacon is failing
        message = f"Deacon filter failed with exit code {error.returncode}."
        logger.error(message + f" stdout: {error.stdout} stderr: {error.stderr}")
        raise ProcessingFailure(message) from error


DEACON_ERROR_PROMPT = (
    "We cannot accept files with too many human reads, as they may contain "
    "sensitive human genetic information. Please remove host reads from your data and resubmit."
)


def _percent(share: float) -> str:
    text = f"{share:.2%}"
    return "<0.01%" if share > 0 and text == "0.00%" else text


def deacon_message(deacon_summary: DeaconSummary, config: Config) -> str:
    intro = "Our QC pipeline identified reads that map to the human genome. "
    reads_exceeded = (
        deacon_summary.seqs_out_proportion > config.deacon_max_host_reads_proportion
    )
    bp_exceeded = deacon_summary.bp_out > config.deacon_max_host_bp
    details = (
        f"Found: {deacon_summary.seqs_out:,} of {deacon_summary.seqs_in:,} reads "
        f"({_percent(deacon_summary.seqs_out_proportion)}, "
        f"limit {_percent(config.deacon_max_host_reads_proportion)}"
        f"{', exceeded' if reads_exceeded else ''}) "
        f"and {deacon_summary.bp_out:,} base pairs "
        f"(limit {config.deacon_max_host_bp:,}{', exceeded' if bp_exceeded else ''}). "
    )
    prompt = DEACON_ERROR_PROMPT
    docs = (
        f" See {config.host_read_removal_docs_url} for how to remove host reads."
        if config.host_read_removal_docs_url
        else ""
    )
    return intro + details + prompt + docs


def log_deacon_summary(deacon_summary: DeaconSummary, config: Config) -> None:
    reads_ok = deacon_summary.seqs_out_proportion <= cast(
        float, config.deacon_max_host_reads_proportion
    )
    bp_ok = deacon_summary.bp_out <= cast(int, config.deacon_max_host_bp)
    status = "passed" if reads_ok and bp_ok else "failed"

    logger.info(
        f"Deacon filter {status} in {deacon_summary.time:.2f}s: "
        f"reads {deacon_summary.seqs_out}/{deacon_summary.seqs_in} "
        f"({deacon_summary.seqs_out_proportion:.2%}, "
        f"threshold {config.deacon_max_host_reads_proportion:.2%}) "
        f"[{'OK' if reads_ok else 'EXCEEDED'}], "
        f"bp {deacon_summary.bp_out}/{deacon_summary.bp_in} "
        f"({deacon_summary.bp_out_proportion:.2%}, "
        f"threshold {config.deacon_max_host_bp} bp) "
        f"[{'OK' if bp_ok else 'EXCEEDED'}] mapped to the human genome."
    )


def validate_with_deacon(files: dict[FileName, Path], data_dir: str, config: Config):
    deacon_summary = run_deacon_filter(
        files,
        data_dir=data_dir,
        config=config,
    )
    log_deacon_summary(deacon_summary, config)

    if deacon_summary.seqs_out_proportion > cast(
        float, config.deacon_max_host_reads_proportion
    ) or deacon_summary.bp_out > cast(int, config.deacon_max_host_bp):
        raise InvalidSubmission(
            Annotation(
                fileNames=list(files.keys()),
                message=deacon_message(deacon_summary, config),
            )
        )
