# ruff: noqa: S101 (allow asserts in tests))
import json
import tempfile
import unittest
from collections.abc import Iterator
from pathlib import Path
from typing import Any
from unittest.mock import ANY, Mock, patch

import get_ena_submission_list
import orjsonl
from deepdiff import DeepDiff
from ena_deposition.call_loculus import fetch_ena_submission_candidates
from ena_deposition.config import get_config
from ena_deposition.trigger_submission_to_ena import loculus_organism_to_ena_organism

CONFIG_FILE = "./test/test_config.yaml"
GET_RELEASED_ENTRIES_PATH = "./test/data/get-released-data.ndjson"

APPROVED_RELEASED_DATA_PATH = "./test/data/approved_ena_submission_list_test.json"


def json_diff(path_a, path_b):
    with open(path_a, encoding="utf-8") as fa, open(path_b, encoding="utf-8") as fb:
        a = json.load(fa)
        b = json.load(fb)

    changes = DeepDiff(a, b)
    assert not changes, f"JSON files {path_a} and {path_b} differ: {changes}"


def fake_fetch_released_entries(config, organism) -> Iterator[dict[str, Any]]:  # noqa: ARG001
    if organism != "cchf":
        return iter([])

    return (
        {k: v for k, v in record.items() if k in {"metadata", "unalignedNucleotideSequences"}}
        for record in orjsonl.stream(GET_RELEASED_ENTRIES_PATH)
    )


def fake_fetch_candidates(config, organism) -> dict[str, dict[str, Any]]:
    """Like the backend, return the latest version of each accession.
    The submitter provided ENA fields for LOC_000PS6H.2"""
    candidates = {
        entry["metadata"]["accessionVersion"]: {
            **entry,
            "organism": organism,
            "hasSubmitterProvidedEnaMetadata": entry["metadata"]["accession"] == "LOC_000PS6H",
        }
        for entry in fake_fetch_released_entries(config, organism)
    }
    candidates.pop("LOC_000PS6H.1", None)
    return candidates


def fake_fetch_revocations(config, organism) -> Iterator[dict[str, Any]]:
    """The first entry was revoked, the revocation of the second one was revised"""
    entries = list(fake_fetch_released_entries(config, organism))[:2]
    for entry, version_status in zip(entries, ["LATEST_VERSION", "REVISED"], strict=False):
        entry["metadata"] |= {
            "accessionVersion": entry["metadata"]["accession"] + ".5",
            "isRevocation": True,
            "versionStatus": version_status,
        }
    return iter(entries)


@patch(
    "ena_deposition.trigger_submission_to_ena.fetch_suppressed_accessions", Mock(return_value=set())
)
class GetSubmissionListTests(unittest.TestCase):
    @patch("get_ena_submission_list.fetch_suppressed_accessions")
    @patch("get_ena_submission_list.fetch_released_entries")
    @patch("get_ena_submission_list.fetch_ena_submission_candidates")
    @patch("get_ena_submission_list.upload_file_with_comment")
    @patch("get_ena_submission_list.highest_version_in_submission_table")
    @patch("get_ena_submission_list.db_init")
    def test_happy_path_single_upload_and_file_content(
        self,
        mock_db_init: Mock,
        mock_highest_version_in_submission_table: Mock,
        mock_upload_file_with_comment: Mock,
        mock_fetch_candidates: Mock,
        mock_fetch_released_entries: Mock,
        mock_fetch_suppressed_accessions: Mock,
    ):
        # Mock database calls, adding a LOC_submitted entry with version 1
        class DummyPool: ...

        mock_db_init.return_value = DummyPool()
        mock_highest_version_in_submission_table.return_value = {"LOC_submitted": 1}

        mock_upload_file_with_comment.return_value = {"ok": True}
        mock_fetch_candidates.side_effect = fake_fetch_candidates
        mock_fetch_released_entries.side_effect = fake_fetch_released_entries
        mock_fetch_suppressed_accessions.return_value = {"LOC01.1"}

        with tempfile.TemporaryDirectory() as output_dir:
            get_ena_submission_list.get_ena_submission_list.callback(  # type: ignore
                config_file=str(CONFIG_FILE), output_dir=output_dir
            )
            mock_upload_file_with_comment.assert_called()
            mock_upload_file_with_comment.assert_any_call(
                ANY,
                Path(output_dir) / "cchf_ena_submission_list.json",
                "http://localhost:8079: cchf - ENA Submission pipeline wants to submit 1 sequences",
            )
            assert mock_upload_file_with_comment.call_args.args[2].startswith(
                "http://localhost:8079: cchf - ENA Submission pipeline found 1 sequences with ena"
            )
            json_diff(
                mock_upload_file_with_comment.call_args_list[0].args[1], APPROVED_RELEASED_DATA_PATH
            )

    @patch("get_ena_submission_list.fetch_suppressed_accessions", Mock(return_value=set()))
    @patch("get_ena_submission_list.fetch_released_entries", fake_fetch_revocations)
    @patch("get_ena_submission_list.fetch_ena_submission_candidates", Mock(return_value={}))
    @patch("get_ena_submission_list.highest_version_in_submission_table", Mock(return_value={}))
    def test_revocations(self):
        config = get_config(CONFIG_FILE)

        results = get_ena_submission_list.get_submission_results(
            config, Mock(), "cchf", loculus_organism_to_ena_organism(config)["cchf"]
        )

        assert list(results.revoked_entries) == ["LOC_0001TLY.5"]
        assert not results.entries_to_submit
        assert not results.entries_with_ext_metadata_to_submit


class FetchCandidatesTests(unittest.TestCase):
    @patch("ena_deposition.call_loculus.make_request")
    def test_fetches_all_pages(self, mock_make_request: Mock):
        pages = [{"LOC_1.1": {}}, {"LOC_2.1": {}}]
        mock_make_request.side_effect = [
            Mock(json=Mock(return_value={"totalCount": 101, "entries": page})) for page in pages
        ]

        candidates = fetch_ena_submission_candidates(get_config(CONFIG_FILE), "cchf")

        assert set(candidates) == {"LOC_1.1", "LOC_2.1"}
        requested_pages = [c.kwargs["params"]["page"] for c in mock_make_request.call_args_list]
        assert requested_pages == [0, 1]


if __name__ == "__main__":
    unittest.main()
