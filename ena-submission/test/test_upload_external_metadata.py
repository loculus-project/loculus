# ruff: noqa: S101 (allow asserts in tests)

from unittest.mock import Mock, patch

from ena_deposition.config import get_config
from ena_deposition.submission_db_helper import SubmissionTableEntry
from ena_deposition.submission_types import StatusAll
from ena_deposition.upload_external_metadata_to_loculus import (
    get_external_metadata_and_send_to_loculus,
    get_external_metadata_to_upload,
    merged_external_metadata,
)

CONFIG_FILE = "./test/test_config.yaml"
MODULE = "ena_deposition.upload_external_metadata_to_loculus"


def test_get_external_metadata_to_upload_splits_accession_and_version_scope() -> None:
    config = get_config(CONFIG_FILE)
    fields = config.loculus_accession_fields
    organism = next(iter(config.enaOrganisms))
    entry = SubmissionTableEntry(
        accession="LOC_1", version=2, organism=organism, group_id=1, submit_raw_reads=True
    )

    with (
        patch(f"{MODULE}.get_bioproject_accession_from_db") as bioproject,
        patch(f"{MODULE}.get_biosample_accession_from_db") as biosample,
        patch(f"{MODULE}.get_run_accession_from_db") as run,
        patch(f"{MODULE}.get_assembly_accessions_from_db") as assembly,
    ):
        bioproject.return_value = {fields.bioproject: "PRJEB1"}
        biosample.return_value = {fields.biosample: "SAMEA1"}
        run.return_value = ({fields.run: "ERR1"}, True)
        assembly.return_value = (
            {fields.insdc_accession_prefix: "OZ000001"},
            {fields.gca: "GCA_1.1", fields.insdc_accession_full_prefix: "OZ000001.1"},
            True,
        )

        payloads, all_present = get_external_metadata_to_upload(Mock(), entry, config)

    assert all_present
    assert payloads == [
        {
            "accession": "LOC_1",
            "externalMetadata": {
                fields.bioproject: "PRJEB1",
                fields.biosample: "SAMEA1",
                fields.insdc_accession_prefix: "OZ000001",
            },
        },
        {
            "accession": "LOC_1",
            "version": 2,
            "externalMetadata": {
                fields.gca: "GCA_1.1",
                fields.insdc_accession_full_prefix: "OZ000001.1",
                fields.run: "ERR1",
            },
        },
    ]
    assert merged_external_metadata(payloads) == {
        fields.bioproject: "PRJEB1",
        fields.biosample: "SAMEA1",
        fields.run: "ERR1",
        fields.gca: "GCA_1.1",
        fields.insdc_accession_prefix: "OZ000001",
        fields.insdc_accession_full_prefix: "OZ000001.1",
    }


def test_get_external_metadata_to_upload_omits_only_empty_accession_scope() -> None:
    config = get_config(CONFIG_FILE)
    fields = config.loculus_accession_fields
    organism = next(iter(config.enaOrganisms))
    entry = SubmissionTableEntry(
        accession="LOC_1", version=2, organism=organism, group_id=1, submit_raw_reads=True
    )

    with (
        patch(f"{MODULE}.get_bioproject_accession_from_db") as bioproject,
        patch(f"{MODULE}.get_biosample_accession_from_db") as biosample,
        patch(f"{MODULE}.get_run_accession_from_db") as run,
        patch(f"{MODULE}.get_assembly_accessions_from_db") as assembly,
    ):
        bioproject.return_value = {fields.bioproject: "PRJEB1"}
        biosample.return_value = {fields.biosample: "SAMEA1"}
        run.return_value = ({}, False)
        assembly.return_value = ({}, {}, False)

        payloads, all_present = get_external_metadata_to_upload(Mock(), entry, config)

    assert not all_present
    assert payloads == [
        {
            "accession": "LOC_1",
            "externalMetadata": {
                fields.bioproject: "PRJEB1",
                fields.biosample: "SAMEA1",
            },
        },
        {"accession": "LOC_1", "version": 2, "externalMetadata": {}},
    ]


def send_new_entry(external_metadata: dict | None) -> tuple[Mock, Mock]:
    """Run the upload for an entry that ENA has not returned any accessions for"""
    config = get_config(CONFIG_FILE)
    entry = SubmissionTableEntry(
        accession="LOC_1",
        version=2,
        organism=next(iter(config.enaOrganisms)),
        group_id=1,
        external_metadata=external_metadata,
    )

    def find(_engine, model_class, conditions):
        is_new_entry = conditions == {"status_all": StatusAll.READY_TO_SUBMIT}
        return [entry] if model_class is SubmissionTableEntry and is_new_entry else []

    with (
        patch(f"{MODULE}.find_conditions_in_db", side_effect=find),
        patch(f"{MODULE}.submit_external_metadata") as submit,
        patch(f"{MODULE}.update_with_retry") as update,
    ):
        get_external_metadata_and_send_to_loculus(Mock(), config)
    return submit, update


def test_new_entry_is_marked_as_in_progress() -> None:
    submit, update = send_new_entry(external_metadata=None)

    submit.assert_called_once()
    assert submit.call_args.args[0] == [
        {"accession": "LOC_1", "version": 2, "externalMetadata": {}}
    ]
    assert update.call_args.kwargs["update_values"] == {"external_metadata": {}}


def test_entry_is_marked_as_in_progress_only_once() -> None:
    submit, update = send_new_entry(external_metadata={})

    submit.assert_not_called()
    update.assert_not_called()
