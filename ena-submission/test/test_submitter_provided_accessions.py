"""Tests for submitter provided bioprojects/biosamples/raw reads. Requires the database, not ENA."""

# ruff: noqa: S101 (allow asserts in tests)

from unittest.mock import Mock, patch

import pytest
from ena_deposition import create_project, create_raw_reads, create_sample
from ena_deposition.config import EnaResultField, get_config
from ena_deposition.ena_client import CreationResult
from ena_deposition.loculus_models import Group
from ena_deposition.submission_db_helper import (
    AssemblyTableEntry,
    ProjectTableEntry,
    RawReadsTableEntry,
    SampleTableEntry,
    SubmissionTableEntry,
    add_to_db,
    db_init,
    delete_records_in_db,
    find_conditions_in_db,
)
from ena_deposition.submission_types import Status, StatusAll

ACCESSION = "LOC_0001TLY"
OWN_PROJECT = "PRJEB1"
SUPPLIED_PROJECT = "PRJNA2"
OWN_SAMPLE = "SAMEA1"
SUPPLIED_SAMPLE = "SAMN2"
OWN_RUN = "ERR1"
SUPPLIED_RUN = "ERR2"


@pytest.fixture
def config():
    return get_config("./test/test_config.yaml")


@pytest.fixture
def db(config):
    engine = db_init(config.db_password, config.db_username, config.db_url)
    for model_class in (
        SubmissionTableEntry,
        ProjectTableEntry,
        SampleTableEntry,
        AssemblyTableEntry,
        RawReadsTableEntry,
    ):
        delete_records_in_db(engine, model_class, {})
    return engine


def add_project(db, accession: str, submitter_provided: bool) -> int:
    entry = add_to_db(
        db,
        ProjectTableEntry(
            group_id=2,
            organism="cchf",
            status=Status.SUBMITTED,
            result={EnaResultField.BIOPROJECT: accession},
            submitter_provided=submitter_provided,
        ),
    )
    assert entry
    assert entry.project_id
    return entry.project_id


def add_submission(
    db, version: int, status: StatusAll, project_id=None, submit_raw_reads=False, **metadata
) -> None:
    assert add_to_db(
        db,
        SubmissionTableEntry(
            accession=ACCESSION,
            version=version,
            organism="cchf",
            group_id=2,
            status_all=status,
            project_id=project_id,
            submit_raw_reads=submit_raw_reads,
            seq_metadata=metadata,
        ),
    )


def get_submission(db, version: int) -> SubmissionTableEntry:
    return find_conditions_in_db(
        db, SubmissionTableEntry, {"accession": ACCESSION, "version": version}
    )[0]


def get_sample(db, version: int) -> SampleTableEntry:
    return find_conditions_in_db(
        db, SampleTableEntry, {"accession": ACCESSION, "version": version}
    )[0]


@patch("ena_deposition.create_project.create_ena_project", autospec=True)
@patch("ena_deposition.call_loculus.get_group_info", autospec=True)
def test_supplied_project_not_reused_for_submission_without_bioproject(
    mock_group_info: Mock, mock_create: Mock, db, config
):
    """A project supplied for one sequence is not used for the group's other sequences."""
    mock_group_info.return_value = Group._create_example_for_tests()
    mock_create.return_value = CreationResult(
        errors=[], warnings=[], result={EnaResultField.BIOPROJECT: OWN_PROJECT}
    )
    supplied_id = add_project(db, SUPPLIED_PROJECT, submitter_provided=True)
    add_submission(db, 1, StatusAll.READY_TO_SUBMIT)

    create_project.sync_state_with_submission_table(db, config)
    create_project.project_table_create(db, config)
    create_project.sync_state_with_submission_table(db, config)

    mock_create.assert_called_once()
    submission = get_submission(db, 1)
    assert submission.status_all == StatusAll.SUBMITTED_PROJECT
    assert submission.project_id != supplied_id
    project = find_conditions_in_db(db, ProjectTableEntry, {"project_id": submission.project_id})[0]
    assert not project.submitter_provided
    assert project.result == {EnaResultField.BIOPROJECT: OWN_PROJECT}


@patch("ena_deposition.create_project.accession_exists", autospec=True, return_value=True)
@patch("ena_deposition.create_project.create_ena_project", autospec=True)
@patch("ena_deposition.call_loculus.get_group_info", autospec=True)
def test_supplied_project_is_used_instead_of_creating_one(
    mock_group_info: Mock, mock_create: Mock, _mock_exists: Mock, db, config
):
    mock_group_info.return_value = Group._create_example_for_tests()
    add_project(db, OWN_PROJECT, submitter_provided=False)
    add_submission(db, 1, StatusAll.READY_TO_SUBMIT, bioprojectAccession=SUPPLIED_PROJECT)

    create_project.sync_state_with_submission_table(db, config)
    create_project.project_table_create(db, config)
    create_project.sync_state_with_submission_table(db, config)

    mock_create.assert_not_called()
    submission = get_submission(db, 1)
    assert submission.status_all == StatusAll.SUBMITTED_PROJECT
    project = find_conditions_in_db(db, ProjectTableEntry, {"project_id": submission.project_id})[0]
    assert project.submitter_provided
    assert project.result == {EnaResultField.BIOPROJECT: SUPPLIED_PROJECT}


def test_revision_keeps_project_of_previous_version(db, config):
    add_project(db, OWN_PROJECT, submitter_provided=False)
    supplied_id = add_project(db, SUPPLIED_PROJECT, submitter_provided=True)
    add_submission(db, 1, StatusAll.SUBMITTED_ALL, supplied_id)
    add_submission(db, 2, StatusAll.READY_TO_SUBMIT)
    create_project.sync_state_with_submission_table(db, config)
    assert get_submission(db, 2).project_id == supplied_id


def test_revision_ignores_project_of_rejected_version(db, config):
    own_id = add_project(db, OWN_PROJECT, submitter_provided=False)
    supplied_id = add_project(db, SUPPLIED_PROJECT, submitter_provided=True)
    add_submission(db, 1, StatusAll.SUBMITTED_ALL, own_id)
    add_submission(db, 2, StatusAll.SUBMITTED_SAMPLE, supplied_id)
    add_to_db(db, AssemblyTableEntry(accession=ACCESSION, version=1, status=Status.SUBMITTED))
    add_to_db(db, AssemblyTableEntry(accession=ACCESSION, version=2, status=Status.HAS_ERRORS))
    add_submission(db, 3, StatusAll.READY_TO_SUBMIT)
    create_project.sync_state_with_submission_table(db, config)
    assert get_submission(db, 3).project_id == own_id


@pytest.mark.parametrize(
    ("biosample", "submitter_provided"), [(OWN_SAMPLE, False), (SUPPLIED_SAMPLE, True)]
)
@patch("ena_deposition.create_sample.accession_exists", autospec=True, return_value=True)
@patch("ena_deposition.create_sample.create_ena_sample", autospec=True)
def test_revision_with_biosample(
    mock_create: Mock, _mock_exists: Mock, biosample: str, submitter_provided: bool, db, config
):
    """Our own biosample is revised, one provided by the submitter is only linked."""
    mock_create.return_value = CreationResult(
        errors=[], warnings=[], result={EnaResultField.BIOSAMPLE: OWN_SAMPLE}
    )
    add_submission(db, 1, StatusAll.SUBMITTED_ALL)
    add_to_db(
        db,
        SampleTableEntry(
            accession=ACCESSION,
            version=1,
            status=Status.SUBMITTED,
            result={EnaResultField.BIOSAMPLE: OWN_SAMPLE},
        ),
    )
    add_submission(db, 2, StatusAll.SUBMITTED_PROJECT, biosampleAccession=biosample)

    create_sample.sync_state_with_submission_table(db, config)
    create_sample.sample_table_create(db, config)

    assert mock_create.called is not submitter_provided
    if not submitter_provided:
        assert mock_create.call_args.kwargs["revision"]
    sample = get_sample(db, 2)
    assert sample.status == Status.SUBMITTED
    assert sample.submitter_provided is submitter_provided
    assert sample.result
    assert sample.result[EnaResultField.BIOSAMPLE] == biosample


@pytest.mark.parametrize(
    ("metadata", "submitter_provided"),
    [
        ({"insdcRawReadsAccession": SUPPLIED_RUN}, True),
        ({"insdcRawReadsAccession": OWN_RUN}, False),
        ({"rawReads": "[]"}, False),
    ],
)
def test_supplied_run_is_marked(metadata: dict[str, str], submitter_provided: bool, db, config):
    add_submission(db, 1, StatusAll.SUBMITTED_ALL, submit_raw_reads=True)
    add_to_db(
        db,
        RawReadsTableEntry(
            accession=ACCESSION,
            version=1,
            status=Status.SUBMITTED,
            result={EnaResultField.RUN: OWN_RUN, EnaResultField.EXPERIMENT: "ERX1"},
        ),
    )
    add_submission(db, 2, StatusAll.SUBMITTED_SAMPLE, submit_raw_reads=True, **metadata)

    create_raw_reads.sync_state_with_submission_table(db, config)

    raw_reads = find_conditions_in_db(
        db, RawReadsTableEntry, {"accession": ACCESSION, "version": 2}
    )[0]
    assert raw_reads.submitter_provided is submitter_provided
