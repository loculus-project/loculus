class SkipRunError(Exception):
    """Raised when the importer should skip invoking SILO without error."""

    def __init__(
        self, message: str, new_etag: str | None = None, new_cursor: str | None = None
    ) -> None:
        super().__init__(message)
        self.new_etag = new_etag
        self.new_cursor = new_cursor


class NotModifiedError(SkipRunError):
    """Backend indicated no new data via HTTP 304."""

    def __init__(self, new_etag: str | None = None) -> None:
        super().__init__("Backend indicated no new data via HTTP 304.")
        self.new_etag = new_etag


class HashUnchangedError(SkipRunError):
    """New payload matches the previous run's hash."""

    def __init__(self, new_etag: str | None = None, new_cursor: str | None = None) -> None:
        super().__init__("New payload matches the previous run's hash.", new_etag, new_cursor)


class FullDownloadRequiredError(Exception):
    """The changes endpoint cannot be used: the importer has to download all released data."""


class RecordCountMismatchError(SkipRunError):
    """Mismatch between expected and actual record count."""

    def __init__(self, new_etag: str | None = None) -> None:
        super().__init__("Mismatch between expected and actual record count.")
        self.new_etag = new_etag


class DecompressionFailedError(SkipRunError):
    """Download could not be decompressed successfully."""

    def __init__(
        self,
        message: str = "Download could not be decompressed successfully.",
        new_etag: str | None = None,
    ) -> None:
        super().__init__(message)
        self.new_etag = new_etag
