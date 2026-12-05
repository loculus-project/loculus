import logging
import subprocess
from pathlib import Path
from tempfile import TemporaryDirectory

import requests

from raw_reads_processing.bam_preparation import prepare_bam_for_deacon
from raw_reads_processing.config import Config
from raw_reads_processing.datatypes import (
    Annotation,
    FileIdAndNameAndReadUrl,
    FileName,
    RequestWithFiles,
    ValidationResult,
)
from raw_reads_processing.deacon import validate_bam_with_deacon, validate_with_deacon
from raw_reads_processing.deadline import ProcessingDeadline
from raw_reads_processing.derived_files import DerivedFilesSettings, derive_files
from raw_reads_processing.errors import ProcessingFailure
from raw_reads_processing.file_format_validation import (
    FileFormat,
    validate_compression,
    validate_file_extensions,
    validate_file_numbers,
    validate_with_readtools,
)

logger = logging.getLogger(__name__)


def download_file(
    config: Config,
    file: FileIdAndNameAndReadUrl,
    save_path: Path,
    deadline: ProcessingDeadline,
) -> None:
    logger.debug(f"Downloading file '{file.name}' from S3 to '{save_path}'")
    try:
        with requests.get(
            file.url,
            stream=True,
            timeout=deadline.remaining(config.s3_request_timeout_seconds),
        ) as response:
            response.raise_for_status()
            with save_path.open("wb") as f:
                f.writelines(response.iter_content(chunk_size=1024 * 1024))
    except requests.RequestException as e:
        message = f"Error downloading file '{file.name}' from S3: {e}"
        logger.error(message)
        raise ProcessingFailure(message) from e
    logger.debug(f"Successfully downloaded file '{file.name}' to '{save_path}'")


def _derive(
    config: Config,
    request_with_files: RequestWithFiles,
    local_files: dict[FileName, Path],
    file_format: FileFormat,
    tmp_dir: str,
    deadline: ProcessingDeadline,
) -> ValidationResult:
    """Derived files never block a submission: any failure becomes a warning."""
    request = request_with_files.derivedFiles
    assert request is not None
    names = sorted(local_files)
    try:
        settings = DerivedFilesSettings(
            threads=config.derived_files_threads,
            view_depth=config.derived_files_view_depth,
            consensus_min_depth=config.derived_files_consensus_min_depth,
            consensus_call_fraction=config.derived_files_consensus_call_fraction,
            timeout_seconds=deadline.remaining(config.derived_files_timeout_seconds),
        )
        if file_format == FileFormat.BAM:
            reads = [Path(tmp_dir) / "reads_from_bam.fastq.gz"]
            subprocess.run(
                ["samtools", "fastq", "-0", str(reads[0]), str(local_files[names[0]])],
                check=True,
                capture_output=True,
                timeout=settings.timeout_seconds,
            )
        else:
            # Downloads are named by file ID; fastp and xopen tell gzip from the .gz suffix.
            named = Path(tmp_dir) / "reads"
            named.mkdir()
            reads = []
            for name in names:
                link = named / Path(name).name
                link.symlink_to(local_files[name])
                reads.append(link)
        derived, metrics = derive_files(
            request_with_files.accessionVersion, reads, request, settings, Path(tmp_dir)
        )
        return ValidationResult(derivedFiles=derived, metrics=metrics)
    except Exception as e:
        logger.exception(
            "Deriving files failed for %s", request_with_files.accessionVersion
        )
        detail = e.stderr if isinstance(e, subprocess.CalledProcessError) else e
        return ValidationResult(
            warnings=[
                Annotation(
                    fileNames=names,
                    message=(
                        "Could not derive alignment/coverage files from the raw reads "
                        f"({type(e).__name__}: {str(detail)[-300:]}). The reads themselves are fine."
                    ),
                )
            ]
        )


def validate_raw_reads_submission(
    config: Config,
    request_with_files: RequestWithFiles,
) -> ValidationResult:
    deadline = ProcessingDeadline(config.processing_timeout_seconds)
    files = request_with_files.files
    logger.debug(
        "Validating raw reads submission for "
        f"accessionVersion: {request_with_files.accessionVersion}"
    )

    file_format = validate_file_extensions([file.name for file in files])
    validate_file_numbers(file_format, [file.name for file in files])

    try:
        with TemporaryDirectory() as tmp_dir:
            local_files: dict[FileName, Path] = {}
            for file in files:
                downloaded_file_path = Path(tmp_dir) / f"{file.fileId}"
                download_file(config, file, downloaded_file_path, deadline)
                local_files[file.name] = downloaded_file_path

            validate_compression(local_files, file_format)
            validate_with_readtools(
                local_files,
                file_format,
                deadline.remaining(config.read_validation_timeout_seconds),
            )
            deadline.remaining()
            if file_format == FileFormat.BAM:
                file_name, bam_path = next(iter(local_files.items()))
                prepared = prepare_bam_for_deacon(
                    file_name,
                    bam_path,
                    Path(tmp_dir),
                    deadline.remaining(config.bam_preparation_timeout_seconds),
                )
                validate_bam_with_deacon(
                    prepared,
                    tmp_dir,
                    config,
                    deadline.remaining(config.deacon_filter_timeout_seconds),
                )
            else:
                validate_with_deacon(
                    local_files,
                    tmp_dir,
                    config,
                    deadline.remaining(config.deacon_filter_timeout_seconds),
                )
            deadline.remaining()
            if request_with_files.derivedFiles is not None:
                return _derive(
                    config,
                    request_with_files,
                    local_files,
                    file_format,
                    tmp_dir,
                    deadline,
                )
    except ProcessingFailure:
        deadline.remaining()
        raise
    return ValidationResult()
