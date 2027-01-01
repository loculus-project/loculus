import logging
from collections.abc import Iterator
from contextlib import contextmanager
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
)
from raw_reads_processing.deacon import validate_bam_with_deacon, validate_with_deacon
from raw_reads_processing.deadline import ProcessingDeadline
from raw_reads_processing.errors import InvalidSubmission, ProcessingFailure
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


@contextmanager
def _collect(errors: list[Annotation]) -> Iterator[None]:
    try:
        yield
    except InvalidSubmission as e:
        errors.append(e.error)


def _validate_each_with_readtools(
    files: dict[FileName, Path],
    file_format: FileFormat,
    config: Config,
    deadline: ProcessingDeadline,
) -> list[Annotation]:
    file_names_by_message: dict[str, list[FileName]] = {}
    for file_name, path in files.items():
        try:
            validate_with_readtools(
                {file_name: path},
                file_format,
                deadline.remaining(config.read_validation_timeout_seconds),
            )
        except InvalidSubmission as e:
            file_names_by_message.setdefault(e.error.message, []).append(file_name)
    return [
        Annotation(fileNames=file_names, message=message)
        for message, file_names in file_names_by_message.items()
    ]


def validate_raw_reads_submission(
    config: Config,
    request_with_files: RequestWithFiles,
) -> list[Annotation]:
    deadline = ProcessingDeadline(config.processing_timeout_seconds)
    files = request_with_files.files
    logger.debug(
        "Validating raw reads submission for "
        f"accessionVersion: {request_with_files.accessionVersion}"
    )

    file_format = validate_file_extensions([file.name for file in files])
    validate_file_numbers(file_format, [file.name for file in files])

    errors: list[Annotation] = []
    try:
        with TemporaryDirectory() as tmp_dir:
            local_files: dict[FileName, Path] = {}
            for file in files:
                downloaded_file_path = Path(tmp_dir) / f"{file.fileId}"
                download_file(config, file, downloaded_file_path, deadline)
                local_files[file.name] = downloaded_file_path

            readable_files: dict[FileName, Path] = {}
            for file_name, path in local_files.items():
                with _collect(errors):
                    validate_compression({file_name: path}, file_format)
                    readable_files[file_name] = path
            if not readable_files:
                return errors

            with _collect(errors):
                validate_with_readtools(
                    readable_files,
                    file_format,
                    deadline.remaining(config.read_validation_timeout_seconds),
                )
            if errors and len(readable_files) > 1:
                errors = (
                    _validate_each_with_readtools(
                        readable_files, file_format, config, deadline
                    )
                    or errors
                )
            deadline.remaining()
            with _collect(errors):
                if file_format == FileFormat.BAM:
                    file_name, bam_path = next(iter(readable_files.items()))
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
                        readable_files,
                        tmp_dir,
                        config,
                        deadline.remaining(config.deacon_filter_timeout_seconds),
                    )
            deadline.remaining()
    except ProcessingFailure as failure:
        if errors:
            logger.warning(
                "Returning the problems found in %s although a later check failed: %s",
                request_with_files.accessionVersion,
                failure,
            )
            return errors
        deadline.remaining()
        raise
    return errors
