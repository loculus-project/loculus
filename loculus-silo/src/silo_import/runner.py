from __future__ import annotations

import logging
import shutil
import time

from .config import ImporterConfig, MetadataField
from .constants import SPECIAL_ETAG_NONE
from .download_manager import DownloadManager, DownloadResult
from .errors import (
    DecompressionFailedError,
    FullDownloadRequiredError,
    HashUnchangedError,
    NotModifiedError,
    RecordCountMismatchError,
)
from .filesystem import prune_timestamped_directories, safe_remove
from .instruct_silo import SiloRunner
from .lineage import update_hierarchical_filters, update_lineage_definitions
from .paths import ImporterPaths

logger = logging.getLogger(__name__)


class ImporterRunner:
    def __init__(self, config: ImporterConfig, paths: ImporterPaths) -> None:
        self.config = config
        self.paths = paths
        self.paths.ensure_directories()
        self._clear_download_directories()
        self.silo = SiloRunner(paths.preprocessing_config)
        self.download_manager = DownloadManager()
        self.current_etag = SPECIAL_ETAG_NONE
        # Cursor for get-released-data-changes. Only set while the latest download directory
        # holds the data it belongs to.
        self.changes_cursor: str | None = None
        self.last_hard_refresh: float = 0
        self.hierarchical_filter_values: dict[MetadataField, set[str]] = {}

    def _clear_download_directories(self) -> None:
        """Clear all timestamped download directories on startup."""
        if not self.paths.input_dir.exists():
            return
        for item in self.paths.input_dir.iterdir():
            if item.is_dir() and item.name.isdigit():
                logger.info("Clearing download directory on startup: %s", item)
                safe_remove(item)

    def run_once(self) -> None:
        prune_timestamped_directories(self.paths.output_dir)

        # Determine if hard refresh needed
        hard_refresh = time.time() - self.last_hard_refresh >= self.config.hard_refresh_interval

        if hard_refresh:
            logger.info(
                f"Hard refresh triggered: "
                f"time_since_last={time.time() - self.last_hard_refresh:.1f}s, "
                f"interval={self.config.hard_refresh_interval}s,"
                f"last_refresh_time={self.last_hard_refresh}"
            )
        else:
            logger.info(
                f"Soft refresh: time_since_last={time.time() - self.last_hard_refresh:.1f}s, "
                f"using etag={self.current_etag}"
            )

        # Use special ETag for hard refresh to force re-download
        last_etag = SPECIAL_ETAG_NONE if hard_refresh else self.current_etag

        try:
            download = self._download(hard_refresh, last_etag)
        except (NotModifiedError, HashUnchangedError) as skip:
            logger.info("Skipping run: %s", skip)
            if skip.new_etag is not None:
                self.current_etag = skip.new_etag
            if skip.new_cursor is not None:
                self.changes_cursor = skip.new_cursor
            if hard_refresh:
                self.last_hard_refresh = time.time()
            return
        except (DecompressionFailedError, RecordCountMismatchError) as skip:
            logger.warning("Skipping run, downloading all data next time: %s", skip)
            if skip.new_etag is not None:
                self.current_etag = skip.new_etag
            # Do not apply changes any more until the next full download
            self.changes_cursor = None
            return

        if download.changed_accessions is not None:
            self._apply_changes(download)
            return

        try:
            update_lineage_definitions(download.analysis.pipeline_version, self.config, self.paths)
            update_hierarchical_filters(
                download.analysis.hierarchical_filter_values,
                self.hierarchical_filter_values,
                self.config,
                self.paths,
            )
            self.hierarchical_filter_values = download.analysis.hierarchical_filter_values
        except Exception:
            logger.exception("Failed to download lineage definitions; cleaning up input")
            safe_remove(self.paths.silo_input_data_path)
            safe_remove(download.directory)
            raise

        # Prepare input for SILO
        safe_remove(self.paths.silo_input_data_path)
        shutil.copyfile(download.transformed_path, self.paths.silo_input_data_path)

        try:
            self.silo.run_preprocessing(self.config.silo_run_timeout)
        except Exception:
            logger.exception("SILO preprocessing failed; cleaning up input")
            safe_remove(self.paths.silo_input_data_path)
            safe_remove(download.directory)
            raise

        # Mark success and update state
        self.current_etag = download.etag
        self.changes_cursor = download.cursor

        if hard_refresh:
            self.last_hard_refresh = time.time()

        logger.info("Run complete; waiting %s seconds", self.config.poll_interval)

    def _download(self, hard_refresh: bool, last_etag: str) -> DownloadResult:
        """Download the changes since the last run if possible, otherwise all data."""
        if self.config.incremental and not hard_refresh and self.changes_cursor is not None:
            try:
                download = self.download_manager.download_release(
                    self.config, self.paths, self.current_etag, self.changes_cursor
                )
                self._check_hierarchical_filter_values(download)
                return download
            except FullDownloadRequiredError as exc:
                logger.info("Falling back to a full download: %s", exc)
                self.changes_cursor = None
                # Also without a database write (e.g. a config change) the data must be rebuilt
                last_etag = SPECIAL_ETAG_NONE
        return self.download_manager.download_release(self.config, self.paths, last_etag)

    def _check_hierarchical_filter_values(self, download: DownloadResult) -> None:
        """Lineage definitions of hierarchical filters can only change in a full rebuild."""
        for name, values in download.analysis.hierarchical_filter_values.items():
            new_values = values - self.hierarchical_filter_values.get(name, set())
            if new_values:
                safe_remove(download.directory)
                msg = f"New values for hierarchical filter '{name}': {sorted(new_values)[:5]}"
                raise FullDownloadRequiredError(msg)

    def _apply_changes(self, download: DownloadResult) -> None:
        logger.info("Applying %s changed records", download.analysis.record_count)
        try:
            self.silo.run_preprocessing(
                self.config.silo_run_timeout,
                changes=download.transformed_path,
                changed_accessions=download.changed_accessions,
                total_records=download.total_records,
            )
        except Exception:
            # Nothing was saved, but the same changes could fail again: rebuild next time
            self.changes_cursor = None
            raise
        finally:
            safe_remove(download.directory)
        self.current_etag = download.etag
        self.changes_cursor = download.cursor


def run_forever(config: ImporterConfig, paths: ImporterPaths) -> None:
    """Run the importer in an infinite loop."""
    runner = ImporterRunner(config, paths)
    while True:
        try:
            runner.run_once()
        except Exception:
            logger.exception("SILO import cycle failed")
        time.sleep(config.poll_interval)
