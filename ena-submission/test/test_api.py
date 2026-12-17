# ruff: noqa: S101 (allow asserts in tests)

import json
import unittest
from unittest.mock import Mock, patch

from ena_deposition.api import app
from ena_deposition.config import Config, get_config
from ena_deposition.submission_db_helper import (
    AssemblyTableEntry,
    ProjectTableEntry,
    SampleTableEntry,
    SubmissionTableEntry,
    add_to_db,
    db_init,
    delete_records_in_db,
    find_conditions_in_db,
)
from ena_deposition.submission_types import AccessionVersion, Status, StatusAll
from fastapi.testclient import TestClient
from requests.status_codes import codes

client = TestClient(app)

# Sample mock return values
mock_insdc_accessions = {
    "ABC123": ["INS001", "INS002"],
    "DEF456": ["INS003"],
}

mock_biosamples = {
    "ABC123": "BIO001",
    "DEF456": "BIO002",
}

config_file = "./test/test_config.yaml"
approved_list_file = "./test/data/approved_ena_submission_list_test.json"


class ApiTest(unittest.TestCase):
    def setUp(self) -> None:
        self.config: Config = get_config(config_file)
        self.db_engine = db_init(
            self.config.db_password, self.config.db_username, self.config.db_url
        )

    @patch("ena_deposition.api.get_insdc_accessions")
    @patch("ena_deposition.api.get_bio_sample_accessions")
    def test_submit(
        self, mock_get_bio_sample_accessions: Mock, mock_get_insdc_accessions: Mock
    ) -> None:
        """
        Test the full ENA submission pipeline with accurate data - this should succeed
        """
        mock_get_bio_sample_accessions.return_value = mock_biosamples
        mock_get_insdc_accessions.return_value = mock_insdc_accessions

        app.state.config = self.config
        app.state.engine = self.db_engine

        response = client.get("/submitted")

        assert response.status_code == codes.ok
        assert response.json() == {
            "status": "ok",
            "insdcAccessions": ["INS001", "INS002", "INS003"],
            "biosampleAccessions": list(mock_biosamples.values()),
        }

    @patch("ena_deposition.trigger_submission_to_ena.fetch_suppressed_accessions")
    def test_submit_entries(self, mock_suppressed: Mock) -> None:
        """Entries end up in the submission_table like entries from the approved list on GitHub"""
        delete_records_in_db(self.db_engine, SubmissionTableEntry, {})
        app.state.config = self.config
        app.state.engine = self.db_engine
        mock_suppressed.return_value = {AccessionVersion("LOC_SUPPRESSED", 1)}
        with open(approved_list_file, encoding="utf-8") as f:
            entries = json.load(f)
        (accession_version, entry), *_ = entries.items()
        entry["metadata"]["specimenCollectorSampleId"] = None

        response = client.post("/submit", json=entries | {"LOC_SUPPRESSED.1": entry})

        assert response.status_code == codes.ok
        assert response.json() == {"status": "ok", "inserted": [accession_version]}
        rows = find_conditions_in_db(self.db_engine, SubmissionTableEntry, {})
        assert len(rows) == 1
        assert rows[0].status_all == StatusAll.READY_TO_SUBMIT
        assert rows[0].organism == entry["organism"]
        assert rows[0].unaligned_nucleotide_sequences == entry["unalignedNucleotideSequences"]
        assert (
            rows[0].seq_metadata["specimenCollectorSampleId"] == entry["metadata"]["submissionId"]
        )

        # Entries that were already added, e.g. from GitHub, are skipped
        response = client.post("/submit", json=entries)
        assert response.json() == {"status": "ok", "inserted": []}

    @patch("ena_deposition.trigger_submission_to_ena.fetch_suppressed_accessions")
    def test_submit_maps_loculus_organism_to_ena_organism(self, mock_suppressed: Mock) -> None:
        delete_records_in_db(self.db_engine, SubmissionTableEntry, {})
        mock_suppressed.return_value = set()
        for ena_organism in ("ev-a71", "ev-d68"):
            self.config.enaOrganisms[ena_organism] = self.config.enaOrganisms[
                "west-nile"
            ].model_copy(
                update={"loculusOrganism": "enteroviruses", "referenceIdentifierField": "genotype"}
            )
        app.state.config = self.config
        app.state.engine = self.db_engine
        entry = {
            "organism": "enteroviruses",
            "hasSubmitterProvidedEnaMetadata": False,  # sent by the backend, ignored
            "metadata": {"accessionVersion": "LOC_1.1", "groupId": 2, "genotype": "ev-d68"},
            "unalignedNucleotideSequences": {"main": "ACTG"},
        }

        response = client.post("/submit", json={"LOC_1.1": entry})

        assert response.status_code == codes.ok
        rows = find_conditions_in_db(self.db_engine, SubmissionTableEntry, {})
        assert [row.organism for row in rows] == ["ev-d68"]

    @patch("ena_deposition.trigger_submission_to_ena.fetch_suppressed_accessions")
    def test_submit_unknown_organism(self, mock_suppressed: Mock) -> None:
        mock_suppressed.return_value = set()
        app.state.config = self.config
        app.state.engine = self.db_engine
        entry = {"organism": "unknown", "metadata": {}, "unalignedNucleotideSequences": {}}

        response = client.post("/submit", json={"LOC_1.1": entry})

        assert response.status_code == codes.unprocessable_entity
        assert "unknown" in response.json()["detail"]

    def test_submissions(self) -> None:
        for table in (
            SubmissionTableEntry,
            ProjectTableEntry,
            SampleTableEntry,
            AssemblyTableEntry,
        ):
            delete_records_in_db(self.db_engine, table, {})
        app.state.engine = self.db_engine
        project = add_to_db(
            self.db_engine,
            ProjectTableEntry(group_id=2, organism="west-nile", status=Status.SUBMITTED),
        )
        assert project
        for accession, status in (("LOC_1", Status.SUBMITTED), ("LOC_2", Status.HAS_ERRORS)):
            errors = ["rejected"] if status == Status.HAS_ERRORS else None
            for entry in (
                SubmissionTableEntry(
                    accession=accession,
                    version=1,
                    organism="west-nile",
                    group_id=2,
                    status_all=StatusAll.SUBMITTED_PROJECT,
                    project_id=project.project_id,
                ),
                SampleTableEntry(accession=accession, version=1, status=status, errors=errors),
            ):
                assert add_to_db(self.db_engine, entry)
        # An entry of another version must not be mixed up with the submission
        assert add_to_db(self.db_engine, AssemblyTableEntry(accession="LOC_1", version=2))

        response = client.get("/submissions")
        assert response.status_code == codes.ok
        assert response.json()["totalCount"] == 2  # noqa: PLR2004
        latest, oldest = response.json()["submissions"]
        assert latest.pop("startedAt")
        assert latest == {
            "accession": "LOC_2",
            "version": 1,
            "organism": "west-nile",
            "groupId": 2,
            "statusAll": "SUBMITTED_PROJECT",
            "project": {"status": "SUBMITTED", "errors": None},
            "sample": {"status": "HAS_ERRORS", "errors": ["rejected"]},
            "rawReads": None,
            "assembly": None,
        }
        assert oldest["accession"] == "LOC_1"
        assert oldest["assembly"] is None

        response = client.get("/submissions", params={"page": 1, "size": 1})
        assert response.json() == {"totalCount": 2, "submissions": [oldest]}

        response = client.get("/submissions", params={"onlyErrors": True})
        assert response.json()["totalCount"] == 1
        assert [it["accession"] for it in response.json()["submissions"]] == ["LOC_2"]


if __name__ == "__main__":
    import pytest

    pytest.main([__file__])
