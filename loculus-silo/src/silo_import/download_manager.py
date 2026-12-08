"""Main download orchestration logic."""

from __future__ import annotations

import hashlib
import logging
import time
from collections.abc import Callable
from dataclasses import dataclass
from http.client import BAD_REQUEST
from pathlib import Path

import requests

from .config import ImporterConfig
from .constants import (
    DATA_FILENAME,
    TRANSFORMED_DATA_FILENAME,
)
from .decompressor import NdjsonAnalysis, analyze_ndjson
from .errors import (
    DecompressionFailedError,
    FullDownloadRequiredError,
    HashUnchangedError,
    NotModifiedError,
    RecordCountMismatchError,
)
from .filesystem import prune_timestamped_directories, safe_remove
from .incremental import split_changes
from .paths import ImporterPaths
from .transformer import TransformationError, transform_data_format

logger = logging.getLogger(__name__)

CHANGES_CURSOR_HEADER = "x-changes-cursor"
CHANGED_RECORDS_FILENAME = "changed_records.ndjson.zst"
CHANGED_ACCESSIONS_FILENAME = "changed_accessions.txt"


class RecordCountValidationError(Exception):
    """Record count does not match expected value."""


def _md5_file(path: Path) -> str:
    """Compute MD5 hash of a file."""
    digest = hashlib.md5()  # ruff:ignore[hashlib-insecure-hash-function]
    with path.open("rb") as handle:
        for chunk in iter(lambda: handle.read(1024 * 1024), b""):  # 1MB chunks
            digest.update(chunk)
    return digest.hexdigest()


def _validate_record_count(actual: int, expected: int | None) -> None:
    """Validate that the actual record count matches expected."""
    if expected is not None and actual != expected:
        logger.warning("Expected %s records but decoded %s", expected, actual)
        msg = f"Expected {expected} records but got {actual}"
        raise RecordCountValidationError(msg)
    logger.info("Actual record count matches expected record count")


def _parse_int_header(value: str | None) -> int | None:
    """Parse an integer from an HTTP header value."""
    if value is None:
        return None
    try:
        return int(value)
    except (TypeError, ValueError):
        return None


@dataclass
class HttpResponse:
    """Response from an HTTP request."""

    status_code: int
    headers: dict[str, str]


@dataclass
class DownloadResult:
    """Result of a successful download."""

    directory: Path
    transformed_path: Path
    etag: str
    analysis: NdjsonAnalysis
    # Cursor for get-released-data-changes, if the backend provides one
    cursor: str | None = None
    # Set for changes: transformed_path holds only the changed records, which replace all rows of
    # the accessions in this file. total_records is the row count afterwards.
    changed_accessions: Path | None = None
    total_records: int | None = None


def _download_file(
    url: str,
    output_path: Path,
    etag: str | None = None,
    timeout: int = 300,
) -> HttpResponse:
    """
    Download a file using requests.

    Args:
        url: URL to download from
        output_path: Where to save the response body
        etag: Optional ETag for conditional request
        timeout: Request timeout in seconds

    Returns:
        HttpResponse with status code and headers

    Raises:
        RuntimeError: If the download fails
    """
    headers = {}
    if etag and etag != "0":
        headers["If-None-Match"] = etag

    try:  # ruff:ignore[too-many-statements-in-try-clause]
        session = requests.Session()
        session.headers.update(headers)
        response = session.get(url, timeout=timeout, stream=True)

        # Write response body to file (raw, no automatic decompression)
        with output_path.open("wb") as f:
            for chunk in response.raw.stream(8192, decode_content=False):
                if chunk:
                    f.write(chunk)

        # Normalize headers to lowercase keys
        normalized_headers = {k.lower(): v for k, v in response.headers.items()}

        return HttpResponse(status_code=response.status_code, headers=normalized_headers)

    except requests.RequestException as exc:
        msg = f"Failed to download from {url}: {exc}"
        raise RuntimeError(msg) from exc


# Type for download function (allows test mocking)
DownloadFunc = Callable[[str, Path, str | None, int], HttpResponse]


class DownloadManager:
    """Manages downloading and validating data releases."""

    def __init__(self, download_func: DownloadFunc | None = None) -> None:
        self.download_func = download_func or _download_file

    def download_release(
        self,
        config: ImporterConfig,
        paths: ImporterPaths,
        last_etag: str,
        cursor: str | None = None,
    ) -> DownloadResult:
        """
        Download and validate all released data, or with `cursor` the changes since then.

        Raises:
            NotModified: Backend returned 304 (no new data)
            HashUnchanged: Downloaded data matches previous hash, or there are no changes
            FullDownloadRequired: Changes not available (404, 410): download all data instead
            DecompressionFailed: Could not decompress downloaded data
            RecordCountMismatch: Record count doesn't match header
            RuntimeError: Other download or validation errors
        """
        logger.info(f"Starting download from backend with ETag: {last_etag}")
        # Create timestamped directory for this download
        download_dir = _create_download_directory(paths.input_dir)
        data_path = download_dir / DATA_FILENAME
        transformed_path = download_dir / TRANSFORMED_DATA_FILENAME
        url = (
            config.released_data_endpoint
            if cursor is None
            else config.released_data_changes_endpoint(cursor)
        )

        try:  # ruff:ignore[too-many-statements-in-try-clause]
            # Download data from backend
            logger.info("Requesting released data from %s", url)
            response = self.download_func(url, data_path, last_etag, 300)

            _check_status(response, data_path, changes=cursor is not None)

            # Extract and validate ETag
            etag_value = response.headers.get("etag")
            if not etag_value:
                safe_remove(download_dir)
                msg = f"Response headers: {response.headers} did not contain an ETag header"
                raise RuntimeError(msg)

            # Parse expected record count from header
            expected_count = _parse_int_header(response.headers.get("x-total-records"))
            new_cursor = response.headers.get(CHANGES_CURSOR_HEADER)

            changed_accessions = None
            if cursor is not None:
                changed_accessions = _split_changes(
                    data_path, etag_value, new_cursor, expected_count
                )
                data_path = download_dir / CHANGED_RECORDS_FILENAME

            # Decompress and analyze the data
            try:
                analysis = analyze_ndjson(data_path, config.hierarchical_filters)
            except RuntimeError as exc:
                logger.warning(
                    "Failed to decompress %s (size=%s bytes): %s",
                    data_path,
                    data_path.stat().st_size if data_path.exists() else "missing",
                    exc,
                )
                safe_remove(download_dir)
                message = f"Decompression failed ({exc})"
                raise DecompressionFailedError(message) from exc

            logger.info("Downloaded %s records (ETag %s)", analysis.record_count, etag_value)

            # Convert to new SILO format
            try:
                transform_data_format(data_path, transformed_path)
            except Exception as exc:
                logger.error("Data transformation failed: %s", exc)
                safe_remove(download_dir)
                raise TransformationError from exc

            if changed_accessions is None:
                # Validate record count
                try:
                    _validate_record_count(analysis.record_count, expected_count)
                except RecordCountValidationError as err:
                    safe_remove(download_dir)
                    raise RecordCountMismatchError from err

                # Check against previous download to avoid reprocessing
                _handle_previous_directory(
                    paths, download_dir, transformed_path, etag_value, new_cursor
                )

            # Prune old directories
            prune_timestamped_directories(paths.input_dir)

            return DownloadResult(
                directory=download_dir,
                transformed_path=transformed_path,
                etag=etag_value,
                analysis=analysis,
                cursor=new_cursor,
                changed_accessions=changed_accessions,
                total_records=expected_count,
            )

        except (
            NotModifiedError,
            HashUnchangedError,
            DecompressionFailedError,
            RecordCountMismatchError,
        ):
            # Re-raise these as they're expected skip conditions
            raise
        except Exception:
            # Clean up on unexpected errors
            safe_remove(download_dir)
            raise


def _check_status(response: HttpResponse, data_path: Path, changes: bool) -> None:
    if changes and response.status_code in {404, 410}:
        msg = f"Changes endpoint answered HTTP {response.status_code}"
        raise FullDownloadRequiredError(msg)

    if response.status_code >= BAD_REQUEST:
        msg = (
            f"Failed to download data: HTTP {response.status_code}."
            f"Headers: {response.headers} Body: "
            + data_path.read_text(encoding="utf-8", errors="replace")
            if data_path.exists()
            else "missing"
        )
        raise RuntimeError(msg)

    # Check for 304 Not Modified
    if response.status_code == 304:  # ruff:ignore[magic-value-comparison]
        logger.info("Backend returned 304 Not Modified; skipping import")
        safe_remove(data_path.parent)
        raise NotModifiedError


def _split_changes(
    changes_path: Path, etag: str, cursor: str | None, total_records: int | None
) -> Path:
    """Separate the records of a changes response from its removed accessions.

    Returns the file with every accession to replace. Raises HashUnchanged if there are none."""
    download_dir = changes_path.parent
    if cursor is None or total_records is None:
        msg = "Changes response without cursor or record count"
        raise FullDownloadRequiredError(msg)
    accessions_path = download_dir / CHANGED_ACCESSIONS_FILENAME
    try:
        changed = split_changes(
            changes_path, download_dir / CHANGED_RECORDS_FILENAME, accessions_path
        )
    except Exception as exc:
        safe_remove(download_dir)
        message = f"Could not read changes ({exc})"
        raise DecompressionFailedError(message) from exc
    if not changed:
        safe_remove(download_dir)
        raise HashUnchangedError(new_etag=etag, new_cursor=cursor)
    logger.info("Backend sent changes for %s accessions", len(changed))
    return accessions_path


def _create_download_directory(input_dir: Path) -> Path:
    """Create a new timestamped directory for download."""
    timestamp = int(time.time())
    new_dir = input_dir / str(timestamp)
    while new_dir.exists():  # Guard against duplicate timestamps
        timestamp += 1
        new_dir = input_dir / str(timestamp)
    new_dir.mkdir(parents=True)
    return new_dir


def _handle_previous_directory(
    paths: ImporterPaths,
    new_dir: Path,
    new_data_path: Path,
    new_etag: str,
    new_cursor: str | None = None,
) -> None:
    """Check previous download and clean up if needed."""
    previous_dirs = [
        p for p in paths.input_dir.iterdir() if p.is_dir() and p.name.isdigit() and p != new_dir
    ]
    if not previous_dirs:
        return

    previous_dirs.sort(key=lambda item: int(item.name))
    previous_dir = previous_dirs[-1]

    previous_data_path = previous_dir / TRANSFORMED_DATA_FILENAME

    # Clean up previous directory with no data
    if not previous_data_path.exists():
        logger.info("Previous input directory %s did not contain data", previous_dir)
        return

    # Compare hashes to detect duplicates
    old_hash = _md5_file(previous_data_path)
    new_hash = _md5_file(new_data_path)
    if old_hash == new_hash:
        logger.info("New data matches previous hash; skipping preprocessing")
        safe_remove(new_dir)
        raise HashUnchangedError(new_etag=new_etag, new_cursor=new_cursor)
