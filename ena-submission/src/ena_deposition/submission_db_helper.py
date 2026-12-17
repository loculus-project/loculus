import logging
import os
import re
import typing
from collections.abc import Iterable, Mapping, Sequence
from dataclasses import asdict
from datetime import datetime, timedelta
from typing import Any, Final, Literal, cast

import pytz
from pydantic import SecretStr
from sqlalchemy import (
    DateTime,
    Engine,
    Enum,
    ForeignKey,
    Index,
    create_engine,
    delete,
    func,
    make_url,
    or_,
    select,
    update,
)
from sqlalchemy.dialects.postgresql import JSONB
from sqlalchemy.orm import (
    DeclarativeBase,
    Mapped,
    MappedAsDataclass,
    Session,
    mapped_column,
)
from tenacity import (
    Retrying,
    before_sleep_log,
    retry_if_exception_type,
    stop_after_attempt,
    wait_fixed,
)

from .config import Config, EnaResultField
from .submission_types import Accession, AccessionVersion, ProjectId, Status, StatusAll, Version

logger = logging.getLogger(__name__)


def convert_jdbc_to_psycopg2(jdbc_url: str) -> str:
    jdbc_pattern = r"jdbc:postgresql://(?P<host>[^:/]+)(?::(?P<port>\d+))?/(?P<dbname>[^?]+)"
    match = re.match(jdbc_pattern, jdbc_url)
    if not match:
        msg = "Invalid JDBC URL format."
        raise ValueError(msg)
    host = match.group("host")
    port = match.group("port") or "5432"
    dbname = match.group("dbname")
    return f"postgresql+psycopg2://{host}:{port}/{dbname}"


def db_init(
    db_password_default: SecretStr, db_username_default: str, db_url_default: str
) -> Engine:
    db_password = os.getenv("DB_PASSWORD") or db_password_default.get_secret_value()
    db_username = os.getenv("DB_USERNAME") or db_username_default
    db_url = os.getenv("DB_URL") or db_url_default

    base_dsn = convert_jdbc_to_psycopg2(db_url)

    parsed = make_url(base_dsn)
    url = parsed.set(username=db_username, password=db_password)
    return create_engine(
        url,
        connect_args={"options": "-c search_path=ena_deposition_schema"},
        pool_size=1,
        max_overflow=1,  # max 2 connections total; 7 processes * 2 = 14 DB connections
    )


# ---------------------------------------------------------------------------
# SQLAlchemy ORM models
# Using MappedAsDataclass so they still behave as dataclasses (constructor,
# field access, asdict, etc.) while giving typed attribute access on query
# results (row.accession instead of row["accession"]).
#
# Note: the 'metadata' field of SubmissionTableEntry is mapped to DB column
# "metadata" but exposed as the Python attribute 'seq_metadata' to avoid
# conflicting with SQLAlchemy's DeclarativeBase.metadata class attribute.
# ---------------------------------------------------------------------------


class Base(MappedAsDataclass, DeclarativeBase):
    pass


class SubmissionTableEntry(Base):
    """Maps to submission_table. Primary key: (accession, version)."""

    __tablename__ = "submission_table"
    __table_args__: typing.ClassVar[dict[str, Any]] = {"schema": "ena_deposition_schema"}

    # Required fields (no defaults) must come first for dataclass ordering.
    accession: Mapped[str] = mapped_column(primary_key=True)
    version: Mapped[int] = mapped_column(primary_key=True)
    organism: Mapped[str] = mapped_column()
    group_id: Mapped[int] = mapped_column()
    submit_raw_reads: Mapped[bool] = mapped_column(default=False)

    # Optional fields with defaults.
    # 'seq_metadata' maps to the DB column "metadata".
    seq_metadata: Mapped[dict[str, Any]] = mapped_column("metadata", JSONB, default_factory=dict)
    errors: Mapped[list[str] | None] = mapped_column(JSONB, default=None)
    warnings: Mapped[list[str] | None] = mapped_column(JSONB, default=None)
    status_all: Mapped[StatusAll] = mapped_column(
        Enum(StatusAll, native_enum=False),  # Store enum as string in DB table.
        default=StatusAll.READY_TO_SUBMIT,
    )
    started_at: Mapped[datetime] = mapped_column(default_factory=lambda: datetime.now(tz=pytz.utc))
    finished_at: Mapped[datetime | None] = mapped_column(default=None)
    unaligned_nucleotide_sequences: Mapped[dict[str, str | None]] = mapped_column(
        JSONB, default_factory=dict
    )
    center_name: Mapped[str | None] = mapped_column(default=None)
    external_metadata: Mapped[dict[str, str | Sequence[str]] | None] = mapped_column(
        JSONB, default=None
    )
    project_id: Mapped[int | None] = mapped_column(
        ForeignKey("ena_deposition_schema.project_table.project_id"), default=None
    )

    @property
    def pkey(self) -> AccessionVersion:
        return AccessionVersion(accession=self.accession, version=self.version)


class ProjectTableEntry(Base):
    """Maps to project_table. Primary key: project_id (BIGSERIAL)."""

    __tablename__ = "project_table"
    __table_args__: typing.ClassVar[tuple[Any, ...]] = (
        Index("idx_project_table_group_id", "group_id"),
        Index("idx_project_table_organism", "organism"),
        {"schema": "ena_deposition_schema"},
    )

    # BIGSERIAL primary key — server-generated, excluded from __init__.
    project_id: Mapped[int | None] = mapped_column(
        primary_key=True, autoincrement=True, init=False, default=None
    )
    group_id: Mapped[int] = mapped_column()
    organism: Mapped[str] = mapped_column()
    errors: Mapped[list[str] | None] = mapped_column(JSONB, default=None)
    warnings: Mapped[list[str] | None] = mapped_column(JSONB, default=None)
    status: Mapped[Status] = mapped_column(
        Enum(Status, native_enum=False),
        default=Status.READY,
    )
    started_at: Mapped[datetime] = mapped_column(default_factory=lambda: datetime.now(tz=pytz.utc))
    finished_at: Mapped[datetime | None] = mapped_column(default=None)
    center_name: Mapped[str | None] = mapped_column(default=None)
    result: Mapped[dict[str, str | Sequence[str]] | None] = mapped_column(JSONB, default=None)
    # True if the accession was provided by the submitter, False if created by us.
    submitter_provided: Mapped[bool] = mapped_column(default=False)
    ena_first_publicly_visible: Mapped[datetime | None] = mapped_column(
        DateTime(timezone=True), default=None
    )
    ncbi_first_publicly_visible: Mapped[datetime | None] = mapped_column(
        DateTime(timezone=True), default=None
    )

    @property
    def pkey(self) -> ProjectId:
        return ProjectId(project_id=self.project_id)


class SampleTableEntry(Base):
    """Maps to sample_table. Primary key: (accession, version)."""

    __tablename__ = "sample_table"
    __table_args__: typing.ClassVar[dict[str, Any]] = {"schema": "ena_deposition_schema"}

    accession: Mapped[str] = mapped_column(primary_key=True)
    version: Mapped[int] = mapped_column(primary_key=True)
    errors: Mapped[list[str] | None] = mapped_column(JSONB, default=None)
    warnings: Mapped[list[str] | None] = mapped_column(JSONB, default=None)
    status: Mapped[Status] = mapped_column(
        Enum(Status, native_enum=False),
        default=Status.READY,
    )
    started_at: Mapped[datetime] = mapped_column(default_factory=lambda: datetime.now(tz=pytz.utc))
    finished_at: Mapped[datetime | None] = mapped_column(default=None)
    result: Mapped[dict[str, str | Sequence[str]] | None] = mapped_column(JSONB, default=None)
    # True if the accession was provided by the submitter, False if created by us.
    submitter_provided: Mapped[bool] = mapped_column(default=False)
    ena_first_publicly_visible: Mapped[datetime | None] = mapped_column(
        DateTime(timezone=True), default=None
    )
    ncbi_first_publicly_visible: Mapped[datetime | None] = mapped_column(
        DateTime(timezone=True), default=None
    )

    @property
    def pkey(self) -> AccessionVersion:
        return AccessionVersion(accession=self.accession, version=self.version)


class RawReadsTableEntry(Base):
    """Maps to raw_reads_table. Primary key: (accession, version)."""

    __tablename__ = "raw_reads_table"
    __table_args__: typing.ClassVar[dict[str, Any]] = {"schema": "ena_deposition_schema"}

    accession: Mapped[str] = mapped_column(primary_key=True)
    version: Mapped[int] = mapped_column(primary_key=True)
    errors: Mapped[list[str] | None] = mapped_column(JSONB, default=None)
    warnings: Mapped[list[str] | None] = mapped_column(JSONB, default=None)
    status: Mapped[Status] = mapped_column(
        Enum(Status, native_enum=False),
        default=Status.READY,
    )
    started_at: Mapped[datetime] = mapped_column(default_factory=lambda: datetime.now(tz=pytz.utc))
    finished_at: Mapped[datetime | None] = mapped_column(default=None)
    result: Mapped[dict[str, str | Sequence[str]] | None] = mapped_column(JSONB, default=None)
    # True if the accession was provided by the submitter, False if created by us.
    submitter_provided: Mapped[bool] = mapped_column(default=False)
    ena_run_first_publicly_visible: Mapped[datetime | None] = mapped_column(
        DateTime(timezone=True), default=None
    )
    ncbi_run_first_publicly_visible: Mapped[datetime | None] = mapped_column(
        DateTime(timezone=True), default=None
    )
    ena_experiment_first_publicly_visible: Mapped[datetime | None] = mapped_column(
        DateTime(timezone=True), default=None
    )
    ncbi_experiment_first_publicly_visible: Mapped[datetime | None] = mapped_column(
        DateTime(timezone=True), default=None
    )

    @property
    def pkey(self) -> AccessionVersion:
        return AccessionVersion(accession=self.accession, version=self.version)


class AssemblyTableEntry(Base):
    """Maps to assembly_table. Primary key: (accession, version)."""

    __tablename__ = "assembly_table"
    __table_args__: typing.ClassVar[dict[str, Any]] = {"schema": "ena_deposition_schema"}

    accession: Mapped[str] = mapped_column(primary_key=True)
    version: Mapped[int] = mapped_column(primary_key=True)
    errors: Mapped[list[str] | None] = mapped_column(JSONB, default=None)
    warnings: Mapped[list[str] | None] = mapped_column(JSONB, default=None)
    status: Mapped[Status] = mapped_column(
        Enum(Status, native_enum=False),
        default=Status.READY,
    )
    started_at: Mapped[datetime] = mapped_column(default_factory=lambda: datetime.now(tz=pytz.utc))
    finished_at: Mapped[datetime | None] = mapped_column(default=None)
    result: Mapped[dict[str, str | Sequence[str]] | None] = mapped_column(JSONB, default=None)
    ena_nucleotide_first_publicly_visible: Mapped[datetime | None] = mapped_column(
        DateTime(timezone=True), default=None
    )
    ncbi_nucleotide_first_publicly_visible: Mapped[datetime | None] = mapped_column(
        DateTime(timezone=True), default=None
    )
    ena_gca_first_publicly_visible: Mapped[datetime | None] = mapped_column(
        DateTime(timezone=True), default=None
    )
    ncbi_gca_first_publicly_visible: Mapped[datetime | None] = mapped_column(
        DateTime(timezone=True), default=None
    )

    @property
    def pkey(self) -> AccessionVersion:
        return AccessionVersion(accession=self.accession, version=self.version)


type TableEntry = (
    SubmissionTableEntry
    | ProjectTableEntry
    | SampleTableEntry
    | AssemblyTableEntry
    | RawReadsTableEntry
)


def highest_version_in_submission_table(engine: Engine) -> dict[Accession, Version]:
    """Return the highest version for each accession in submission_table."""
    with Session(engine) as session:
        stmt = select(
            SubmissionTableEntry.accession,
            func.max(SubmissionTableEntry.version).label("version"),
        ).group_by(SubmissionTableEntry.accession)
        rows = session.execute(stmt).all()
    return {row.accession: row.version for row in rows}


def find_conditions_in_db[T: TableEntry](
    engine: Engine,
    model_class: type[T],
    conditions: dict[str, Any],
) -> list[T]:
    """Return all rows from *model_class*'s table matching every condition.

    Each condition whose value is None generates an IS NULL check; others
    generate an equality check.  Column names are Python attribute names on
    the model class, so a typo raises AttributeError at import/call time
    rather than a silent runtime KeyError.
    """
    with Session(engine) as session:
        stmt = select(model_class)
        for col_name, value in conditions.items():
            col = getattr(model_class, col_name)
            stmt = stmt.where(col.is_(None)) if value is None else stmt.where(col == value)
        rows = list(session.scalars(stmt).all())
        session.expunge_all()
        return rows


def delete_records_in_db[T: TableEntry](
    engine: Engine,
    model_class: type[T],
    conditions: dict[str, Any],
) -> int:
    """Delete rows from *model_class*'s table matching every condition.

    Each condition whose value is None generates an IS NULL check; others
    generate an equality check.

    Returns:
        int: The number of rows deleted.
    """
    logger.debug(f"Deleting records from '{model_class.__name__}' where {conditions}")
    with Session(engine) as session:
        stmt = delete(model_class)
        for col_name, value in conditions.items():
            col = getattr(model_class, col_name)
            stmt = stmt.where(col.is_(None)) if value is None else stmt.where(col == value)
        result = session.execute(stmt)
        session.commit()
        deleted_rows = result.rowcount
    logger.debug(f"Deleted {deleted_rows} rows from '{model_class.__name__}' where {conditions}")
    return deleted_rows


def find_errors_or_stuck_in_db[
    T: (ProjectTableEntry, SampleTableEntry, AssemblyTableEntry, RawReadsTableEntry)
](
    engine: Engine,
    model_class: type[T],
    time_threshold: int = 15,
) -> list[T]:
    """Return rows in HAS_ERRORS status or stuck in SUBMITTING > *time_threshold* minutes."""
    min_start_time = datetime.now(tz=pytz.utc) - timedelta(minutes=time_threshold)
    with Session(engine) as session:
        status_col = model_class.status
        started_at_col = model_class.started_at
        stmt = select(model_class).where(
            (status_col == Status.HAS_ERRORS)
            | ((status_col == Status.SUBMITTING) & (started_at_col < min_start_time))
        )
        rows = list(session.scalars(stmt).all())
        session.expunge_all()
        return rows


def find_stuck_in_submission_db(
    engine: Engine,
    time_threshold: int = 48,
) -> list[SubmissionTableEntry]:
    """Return submission_table rows stuck in HAS_ERRORS_EXT_METADATA_UPLOAD."""
    min_start_time = datetime.now(tz=pytz.utc) - timedelta(hours=time_threshold)
    with Session(engine) as session:
        stmt = select(SubmissionTableEntry).where(
            SubmissionTableEntry.status_all == StatusAll.HAS_ERRORS_EXT_METADATA_UPLOAD,
            SubmissionTableEntry.started_at < min_start_time,
        )
        rows = list(session.scalars(stmt).all())
        session.expunge_all()
        return rows


def find_waiting_in_db(
    engine: Engine,
    time_threshold: int = 48,
) -> list[AssemblyTableEntry]:
    """Return rows stuck in WAITING status for longer than *time_threshold* hours."""
    min_start_time = datetime.now(tz=pytz.utc) - timedelta(hours=time_threshold)
    with Session(engine) as session:
        status_col = AssemblyTableEntry.status
        started_at_col = AssemblyTableEntry.started_at
        stmt = select(AssemblyTableEntry).where(
            (status_col == Status.WAITING) & (started_at_col < min_start_time)
        )
        rows = list(session.scalars(stmt).all())
        session.expunge_all()
        return rows


def update_db_where_conditions[T: TableEntry](
    engine: Engine,
    model_class: type[T],
    conditions: Mapping[str, Any],
    update_values: dict[str, Any],
) -> int:
    """UPDATE rows in *model_class*'s table.

    Only rows that match *conditions* AND where at least one column in
    *update_values* would actually change are updated (IS DISTINCT FROM).
    Returns the number of rows updated.
    """
    updated_row_count = 0
    logger.debug(
        f"Updating '{model_class.__name__}' with conditions '{conditions}'"
        f" and values '{update_values}'"
    )
    try:  # noqa: PLW0717
        with Session(engine) as session:
            stmt = update(model_class)
            for col_name, value in conditions.items():
                stmt = stmt.where(getattr(model_class, col_name) == value)
            # Only update when at least one value actually differs (avoids spurious rowcount=0)
            stmt = stmt.where(
                or_(
                    *[
                        getattr(model_class, col_name).is_distinct_from(value)
                        for col_name, value in update_values.items()
                    ]
                )
            )
            stmt = stmt.values(**update_values)
            result = session.execute(stmt)
            session.commit()
            updated_row_count = result.rowcount
    except Exception as e:
        logger.warning(f"update_db_where_conditions errored with: {e}")
    logger.debug(
        f"Updated {updated_row_count} rows in '{model_class.__name__}'"
        f" for conditions '{conditions}' and update values '{update_values}'"
    )
    return updated_row_count


def update_with_retry[T: TableEntry](
    db_engine: Engine,
    conditions: Mapping[str, Any],
    model_class: type[T],
    update_values: dict[str, Any],
    reraise: bool = True,
) -> int:
    """Update the database with retry logic.

    *conditions* and *update_values* map column names to values.
    They are included in log messages to aid debugging.
    """

    def _do_update() -> int:
        number_rows_updated = update_db_where_conditions(
            db_engine,
            model_class=model_class,
            conditions=conditions,
            update_values=update_values,
        )
        if number_rows_updated != 1:
            msg = f"{model_class.__name__} update failed"
            raise ValueError(msg)
        return number_rows_updated

    number_of_retries: Final = 3
    retryer = Retrying(
        stop=stop_after_attempt(number_of_retries),
        wait=wait_fixed(2),
        retry=retry_if_exception_type(ValueError),
        reraise=True,
        before_sleep=before_sleep_log(logger, logging.WARNING),
    )

    try:
        logger.debug(
            f"Updating {model_class.__name__} with conditions {conditions}"
            f" and values {update_values}"
        )
        result = retryer(_do_update)
        logger.info(
            f"{model_class.__name__} update succeeded for {conditions} with values {update_values}"
        )
        return result
    except Exception as e:
        error_msg = (
            f"{model_class.__name__} update failed for {conditions}"
            f" with values {update_values} after {number_of_retries} attempts."
        )
        logger.error(error_msg)
        if reraise:
            logger.error("Raising exception after retries failed")
            raise ValueError(error_msg) from e
        return 0


def add_to_db[T: TableEntry](engine: Engine, entry: T) -> T | None:
    """Insert *entry* into its table.

    Returns the persisted entry on success, or None on failure. Because the
    session is opened with ``expire_on_commit=False``, the returned entry's
    attributes stay populated after the session closes, including any
    server-generated key such as ``project_table.project_id``.
    """
    try:
        with Session(engine, expire_on_commit=False) as session:
            session.add(entry)
            session.commit()
        return entry
    except Exception as e:
        logger.warning(f"add_to_db errored for {type(entry).__name__}: {e}")
        return None


def in_submission_table(engine: Engine, conditions: dict[str, Any]) -> bool:
    """Return True if any row in submission_table matches *conditions*."""
    with Session(engine) as session:
        stmt = select(SubmissionTableEntry)
        for col_name, value in conditions.items():
            stmt = stmt.where(getattr(SubmissionTableEntry, col_name) == value)
        return session.scalar(stmt) is not None


def is_latest_revision(engine: Engine, seq_key: AccessionVersion) -> bool:
    """Return True if *seq_key* is the latest of multiple versions for its accession."""
    if seq_key.version == 1:
        return False
    rows = find_conditions_in_db(
        engine,
        SubmissionTableEntry,
        {"accession": seq_key.accession},
    )
    all_versions = sorted(row.version for row in rows)
    return len(all_versions) > 1 and seq_key.version == all_versions[-1]


def is_revision(engine: Engine, seq_key: AccessionVersion) -> bool:
    """Return True if *seq_key* is a revision of an accession submitted to ENA.
    Note: a sequence with version > 1 is not necessarily a revision as the first version
    might not have been submitted to ENA yet."""
    if seq_key.version == 1:
        return False
    rows = find_conditions_in_db(
        engine,
        SubmissionTableEntry,
        {"accession": seq_key.accession},
    )
    all_versions = sorted(row.version for row in rows)
    return len(all_versions) > 1


def previous_version(engine: Engine, seq_key: AccessionVersion) -> int | None:
    """Return the previous version number for *seq_key*, or None if not a revision."""
    if not is_revision(engine, seq_key):
        return None
    rows = find_conditions_in_db(
        engine,
        SubmissionTableEntry,
        {"accession": seq_key.accession},
    )
    all_versions = sorted(row.version for row in rows)
    return all_versions[-2]


def get_last_entry(db_engine: Engine, accession_version: AccessionVersion) -> SubmissionTableEntry:
    version_to_revise = previous_version(db_engine, accession_version)
    last_version_rows = find_conditions_in_db(
        db_engine,
        SubmissionTableEntry,
        conditions={"accession": accession_version.accession, "version": version_to_revise},
    )
    if len(last_version_rows) == 0:
        error_msg = f"Last version {version_to_revise} not found in submission_table"
        raise RuntimeError(error_msg)

    return last_version_rows[0]


def get_previous_project_id(db_engine: Engine, seq_key: AccessionVersion) -> int | None:
    """Return the project_id used by earlier versions of *seq_key*, if any.

    Assemblies cannot be moved to another project once live, so prefer the latest version whose
    assembly was accepted by ENA over versions that were e.g. rejected for changing the project.
    """
    conditions = {"accession": seq_key.accession}
    accepted_versions = {
        row.version
        for row in find_conditions_in_db(db_engine, AssemblyTableEntry, conditions)
        if row.status in {Status.WAITING, Status.SUBMITTED}
    }
    earlier = [
        row
        for row in find_conditions_in_db(db_engine, SubmissionTableEntry, conditions)
        if row.version < seq_key.version and row.project_id
    ]
    if not earlier:
        return None
    return max(earlier, key=lambda row: (row.version in accepted_versions, row.version)).project_id


def is_biosample_created_by_us(db_engine: Engine, accession: Accession, biosample: str) -> bool:
    """Return True if we created *biosample* for any version of *accession*."""
    rows = find_conditions_in_db(
        db_engine,
        SampleTableEntry,
        conditions={"accession": accession, "submitter_provided": False},
    )
    return any(row.result and row.result.get(EnaResultField.BIOSAMPLE) == biosample for row in rows)


def is_run_created_by_us(db_engine: Engine, accession: Accession, run: str) -> bool:
    """Return True if we created *run* for any version of *accession*."""
    rows = find_conditions_in_db(
        db_engine,
        RawReadsTableEntry,
        conditions={"accession": accession, "submitter_provided": False},
    )
    return any(row.result and row.result.get(EnaResultField.RUN) == run for row in rows)


def get_project_and_sample_results(
    db_engine: Engine, submission_row: SubmissionTableEntry
) -> tuple[str, str]:
    sample_rows = find_conditions_in_db(
        db_engine, SampleTableEntry, conditions=asdict(submission_row.pkey)
    )
    if len(sample_rows) == 0:
        error_msg = f"Entry {submission_row.accession} not found in sample_table"
        raise RuntimeError(error_msg)

    project_rows = find_conditions_in_db(
        db_engine,
        ProjectTableEntry,
        conditions={"project_id": submission_row.project_id},
    )
    if len(project_rows) == 0:
        error_msg = f"Entry {submission_row.accession} not found in project_table"
        raise RuntimeError(error_msg)
    sample_accession = (
        sample_rows[0].result.get("ena_sample_accession") if sample_rows[0].result else None
    )
    study_accession = (
        project_rows[0].result.get(EnaResultField.BIOPROJECT) if project_rows[0].result else None
    )
    if not sample_accession or not study_accession:
        error_msg = (
            f"Missing sample_accession or study_accession for accession {submission_row.accession} "
            "cannot create manifest"
        )
        raise RuntimeError(error_msg)
    return cast(str, sample_accession), cast(str, study_accession)


def set_accession_does_not_exist_error(
    conditions: dict[str, Any],
    accession: str,
    accession_type: Literal["BIOPROJECT", "BIOSAMPLE", "RUN_REF"],
    db_engine: Engine,
):
    error_text = f"Accession {accession} of type {accession_type} does not exist in ENA."
    logger.error(error_text)

    succeeded: bool | int | None
    match accession_type:
        case "BIOSAMPLE":
            succeeded = update_db_where_conditions(
                db_engine,
                SampleTableEntry,
                conditions,
                {
                    "status": Status.HAS_ERRORS,
                    "errors": [error_text],
                    "result": {
                        EnaResultField.BIOSAMPLE: accession,
                        "ena_sample_accession": accession,
                    },
                },
            )
        case "BIOPROJECT":
            succeeded = update_db_where_conditions(
                db_engine,
                ProjectTableEntry,
                conditions,
                {
                    "status": Status.HAS_ERRORS,
                    "errors": [error_text],
                    "result": {EnaResultField.BIOPROJECT: accession},
                },
            )
        case "RUN_REF":
            succeeded = update_db_where_conditions(
                db_engine,
                RawReadsTableEntry,
                conditions,
                {
                    "status": Status.HAS_ERRORS,
                    "errors": [error_text],
                    "result": {EnaResultField.RUN: accession},
                },
            )

    if not succeeded:
        logger.warning(f"{accession_type} creation failed and DB update failed.")


def retry_failed_submissions_for_matching_errors(
    entries_with_errors: Iterable[ProjectTableEntry]
    | Iterable[SampleTableEntry]
    | Iterable[AssemblyTableEntry]
    | Iterable[RawReadsTableEntry],
    db_engine: Engine,
    model_class: type[ProjectTableEntry]
    | type[SampleTableEntry]
    | type[AssemblyTableEntry]
    | type[RawReadsTableEntry],
    config: Config,
    last_retry: datetime | None = None,
) -> datetime | None:
    if (
        last_retry
        and datetime.now(tz=pytz.utc) - timedelta(minutes=config.retry_threshold_min) < last_retry
    ):
        return last_retry
    for entry in entries_with_errors:
        errors = str(entry.errors or "")
        if not any(substring in errors for substring in config.slack_retry_substrings):
            continue

        pkey = entry.pkey
        logger.info(
            f"Retrying submission {pkey} in {model_class.__tablename__}"
            f" with error: '{entry.errors}'"
        )

        update_values = {
            "status": Status.READY,
            "errors": None,
            "finished_at": None,
        }
        try:
            update_with_retry(
                db_engine=db_engine,
                conditions=asdict(pkey),
                update_values=update_values,
                model_class=model_class,
            )
            last_retry = datetime.now(tz=pytz.utc)
        except Exception as e:
            logger.error(f"Failed to update {model_class.__tablename__} entry for retry: {e!s}")
    return last_retry
