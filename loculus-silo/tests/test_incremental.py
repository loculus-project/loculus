"""Tests for applying get-released-data-changes to the SILO database."""

# ruff:file-ignore[assert]
from __future__ import annotations

import json
from pathlib import Path
from unittest.mock import patch

import pytest
import yaml
from helpers import MockHttpResponse, compress_ndjson, mock_records
from rhydb import Database
from silo_import import lineage
from silo_import.config import ImporterConfig
from silo_import.download_manager import DownloadManager, HttpResponse
from silo_import.paths import ImporterPaths
from silo_import.runner import ImporterRunner

CURSOR_1 = "v2:1:abc:100"
CURSOR_2 = "v2:1:abc:105"
HOST_TAXON = "hostTaxonId"


@pytest.fixture(autouse=True)
def hierarchy_service(monkeypatch: pytest.MonkeyPatch) -> None:
    monkeypatch.setattr(lineage, "fetch_updated_hierarchy", lambda *_: None)


def make_runner(tmp_path: Path, incremental: bool = True) -> ImporterRunner:
    config = ImporterConfig(
        backend_base_url="http://backend",
        lineage_definitions=None,
        hard_refresh_interval=1000,
        poll_interval=1,
        silo_run_timeout=60,
        root_dir=tmp_path,
        preprocessing_config=tmp_path / "config.yaml",
        hierarchical_filters={HOST_TAXON: "http://taxonomy"},
        incremental=incremental,
    )
    return ImporterRunner(config, ImporterPaths.from_root(tmp_path, config.preprocessing_config))


class RecordingBackend:
    """Mock backend that answers with the given responses in order and records the URLs."""

    def __init__(self, responses: list[MockHttpResponse]) -> None:
        self.responses = list(responses)
        self.urls: list[str] = []

    def __call__(
        self,
        url: str,
        output_path: Path,
        etag: str | None = None,  # ruff:ignore[unused-method-argument]
        timeout: int = 300,  # ruff:ignore[unused-method-argument]
    ) -> HttpResponse:
        self.urls.append(url)
        response = self.responses.pop(0)
        output_path.write_bytes(response.body or b"")
        return HttpResponse(
            status_code=response.status,
            headers={k.lower(): v for k, v in response.headers.items()},
        )


def full(records: list[dict], etag: str = 'W/"1"', cursor: str = CURSOR_1) -> MockHttpResponse:
    return MockHttpResponse(
        status=200,
        headers={"ETag": etag, "x-total-records": str(len(records)), "x-changes-cursor": cursor},
        body=compress_ndjson(records),
    )


def changes(
    lines: list[dict], total: int, etag: str = 'W/"2"', cursor: str = CURSOR_2
) -> MockHttpResponse:
    return MockHttpResponse(
        status=200,
        headers={"ETag": etag, "x-total-records": str(total), "x-changes-cursor": cursor},
        body=compress_ndjson(lines),
    )


def record(accession: str, version: int = 1, sequence: str = "ATCG", taxon: str = "9606") -> dict:
    base = mock_records()[0]
    base["metadata"] = {
        "pipelineVersion": "1",
        "accession": accession,
        "accessionVersion": f"{accession}.{version}",
        HOST_TAXON: taxon,
    }
    base["unalignedNucleotideSequences"] = {"main": sequence}
    base["alignedNucleotideSequences"] = {"main": sequence}
    base["nucleotideInsertions"] = {"main": []}
    base["aminoAcidInsertions"] = {"gene1": []}
    return base


def run(runner: ImporterRunner, backend: RecordingBackend, real_silo: bool = False) -> list:
    """Run one cycle; returns the calls of SILO preprocessing."""
    runner.download_manager = DownloadManager(download_func=backend)
    if real_silo:
        with patch.object(
            runner.silo, "run_preprocessing", wraps=runner.silo.run_preprocessing
        ) as preprocessing:
            runner.run_once()
    else:
        with patch.object(runner.silo, "run_preprocessing") as preprocessing:
            runner.run_once()
    assert not backend.responses, "all responses should be used"
    return preprocessing.call_args_list


def applied_total_records(calls: list) -> int:
    assert len(calls) == 1
    assert calls[0].kwargs.get("changes") is not None, "expected changes, not a full rebuild"
    return calls[0].kwargs["total_records"]


@pytest.fixture
def runner(tmp_path: Path) -> ImporterRunner:
    runner = make_runner(tmp_path)
    calls = run(runner, RecordingBackend([full([record("A"), record("B"), record("C")])]))
    assert calls[0].kwargs.get("changes") is None
    assert runner.changes_cursor == CURSOR_1
    return runner


def test_changes_are_applied_to_the_database(runner: ImporterRunner) -> None:
    backend = RecordingBackend(
        [changes([record("B", 2), record("D"), {"removedAccession": "C"}], total=4)]
    )
    seen: dict = {}

    def capture(_timeout: int, **kwargs: object) -> None:
        seen["accessions"] = (
            Path(str(kwargs["changed_accessions"])).read_text(encoding="utf-8").split()
        )
        seen["total"] = kwargs["total_records"]

    runner.download_manager = DownloadManager(download_func=backend)
    with patch.object(runner.silo, "run_preprocessing", side_effect=capture):
        runner.run_once()

    assert "get-released-data-changes" in backend.urls[0]
    assert "since=v2%3A1%3Aabc%3A100" in backend.urls[0]
    assert seen == {"accessions": ["B", "C", "D"], "total": 4}
    assert runner.changes_cursor == CURSOR_2
    assert runner.current_etag == 'W/"2"'
    assert not [p for p in runner.paths.input_dir.iterdir() if p.is_dir()], "cleaned up"


def test_no_changed_records_skips_silo_and_moves_the_cursor(runner: ImporterRunner) -> None:
    calls = run(runner, RecordingBackend([changes([], total=3)]))

    assert calls == []
    assert runner.changes_cursor == CURSOR_2
    assert runner.current_etag == 'W/"2"'


def test_not_modified_keeps_the_cursor(runner: ImporterRunner) -> None:
    calls = run(runner, RecordingBackend([MockHttpResponse(status=304, headers={})]))

    assert calls == []
    assert runner.changes_cursor == CURSOR_1


@pytest.mark.parametrize("status", [404, 410])
def test_falls_back_to_full_download(runner: ImporterRunner, status: int) -> None:
    backend = RecordingBackend(
        [
            MockHttpResponse(status=status, headers={}),
            full([record("X")], etag='W/"9"', cursor="v2:2:abc:200"),
        ]
    )

    calls = run(runner, backend)

    assert "get-released-data?" in backend.urls[1]
    assert calls[0].kwargs.get("changes") is None
    assert runner.changes_cursor == "v2:2:abc:200"


def test_new_hierarchical_filter_value_rebuilds(runner: ImporterRunner) -> None:
    backend = RecordingBackend(
        [
            changes([record("D", taxon="10090")], total=4),
            full([record("A"), record("B"), record("C"), record("D", taxon="10090")], etag='W/"3"'),
        ]
    )

    calls = run(runner, backend)

    assert "get-released-data?" in backend.urls[1]
    assert calls[0].kwargs.get("changes") is None


def test_failed_update_rebuilds_next_time(runner: ImporterRunner) -> None:
    backend = RecordingBackend([changes([record("D")], total=4)])
    runner.download_manager = DownloadManager(download_func=backend)
    with (
        patch.object(runner.silo, "run_preprocessing", side_effect=RuntimeError("row count")),
        pytest.raises(RuntimeError),
    ):
        runner.run_once()

    assert runner.changes_cursor is None
    backend = RecordingBackend([full([record("A")], etag='W/"5"')])
    run(runner, backend)
    assert "get-released-data?" in backend.urls[0]


def test_hard_refresh_uses_full_download(runner: ImporterRunner) -> None:
    runner.last_hard_refresh = 0
    backend = RecordingBackend([full([record("A")], etag='W/"7"')])

    run(runner, backend)

    assert "get-released-data?" in backend.urls[0]


def test_disabled_incremental_mode_uses_full_download(tmp_path: Path) -> None:
    runner = make_runner(tmp_path, incremental=False)
    run(runner, RecordingBackend([full([record("A")])]))
    backend = RecordingBackend([full([record("B")], etag='W/"2"')])

    run(runner, backend)

    assert "get-released-data?" in backend.urls[0]


# --- With a real RhyDB database ---


def make_database_runner(tmp_path: Path) -> ImporterRunner:
    runner = make_runner(tmp_path)
    input_dir = runner.paths.input_dir
    schema = {
        "instanceName": "test",
        "metadata": [
            {"name": "accession", "type": "string"},
            {"name": "accessionVersion", "type": "string"},
            {"name": "pipelineVersion", "type": "string"},
            {"name": HOST_TAXON, "type": "string", "generateIndex": True},
        ],
        "primaryKey": "accessionVersion",
    }
    reference_genomes = {
        "nucleotideSequences": [{"name": "main", "sequence": "ATCG"}],
        "genes": [{"name": "gene1", "sequence": "MYKW"}],
    }
    preprocessing_config = {
        "inputDirectory": str(input_dir),
        "outputDirectory": str(runner.paths.output_dir),
        "ndjsonInputFilename": "data.ndjson.zst",
        "referenceGenomeFilename": "reference_genomes.json",
    }
    (input_dir / "database_config.yaml").write_text(yaml.safe_dump({"schema": schema}))
    (input_dir / "reference_genomes.json").write_text(json.dumps(reference_genomes))
    runner.config.preprocessing_config.write_text(yaml.safe_dump(preprocessing_config))
    return runner


def read_database(runner: ImporterRunner) -> dict:
    database = Database(str(runner.paths.output_dir))
    data = database.query("data").to_pydict()
    mutation = "nucleotideEquals(position:=3, symbol:='G', sequenceName:='main')"
    return {
        "rows": sorted(zip(*(data[column] for column in sorted(data)), strict=True)),
        "mutation": len(database.get_filtered_bitmap("data", mutation)),
    }


def test_incremental_update_matches_full_rebuild(tmp_path: Path) -> None:
    before = [record("A"), record("B"), record("C")]
    # B gets a second version (G at position 3), C is gone, D is new
    after = [record("A"), record("B"), record("B", 2, "ATGG"), record("D")]

    incremental = make_database_runner(tmp_path / "incremental")
    run(incremental, RecordingBackend([full(before)]), real_silo=True)
    update = [record("B"), record("B", 2, "ATGG"), record("D"), {"removedAccession": "C"}]
    calls = run(incremental, RecordingBackend([changes(update, total=4)]), real_silo=True)
    assert applied_total_records(calls) == 4  # ruff:ignore[magic-value-comparison]

    rebuilt = make_database_runner(tmp_path / "full")
    run(rebuilt, RecordingBackend([full(after)]), real_silo=True)

    database = read_database(incremental)
    assert database == read_database(rebuilt)
    assert (len(database["rows"]), database["mutation"]) == (4, 1)


def test_update_with_unexpected_row_count_saves_nothing(tmp_path: Path) -> None:
    runner = make_database_runner(tmp_path)
    run(runner, RecordingBackend([full([record("A")])]), real_silo=True)
    checkpoints = sorted(runner.paths.output_dir.iterdir())

    with pytest.raises(RuntimeError, match="exit code 1"):
        run(runner, RecordingBackend([changes([record("B")], total=5)]), real_silo=True)

    assert sorted(runner.paths.output_dir.iterdir()) == checkpoints
    assert len(read_database(runner)["rows"]) == 1
    assert runner.changes_cursor is None
