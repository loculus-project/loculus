"""Check that the pod understands the responses of the fake ENA used in the integration tests."""

# ruff: noqa: S101
import gzip
import threading
import time
from collections.abc import Iterator
from pathlib import Path
from unittest.mock import Mock
from urllib.parse import urlsplit

import pytest
import requests
import uvicorn
import xmltodict
from ena_deposition.config import Config, get_config, secure_ena_connection
from ena_deposition.ena_client import (
    accession_exists,
    create_ena_assembly,
    create_ena_raw_reads,
    get_ena_analysis_process,
    post_webin_with_retry,
)
from fake_ena import app


@pytest.fixture(autouse=True)
def ena_dev_only(monkeypatch: pytest.MonkeyPatch):
    """Replaces the guard from conftest.py: only the fake ENA may be contacted, not even ENA dev."""
    original_send = requests.Session.send

    def send(session, request, **kwargs):
        assert urlsplit(request.url).hostname == "127.0.0.1"
        return original_send(session, request, **kwargs)

    monkeypatch.setattr(requests.Session, "send", send)
    monkeypatch.setattr("subprocess.Popen", Mock(side_effect=AssertionError))


@pytest.fixture
def config() -> Iterator[Config]:
    server = uvicorn.Server(uvicorn.Config(app, host="127.0.0.1", port=0, log_level="warning"))
    thread = threading.Thread(target=server.run)
    thread.start()
    while not server.started:
        time.sleep(0.01)
    port = server.servers[0].sockets[0].getsockname()[1]

    config = get_config("test/test_config.yaml")
    config.ena_test_url = f"http://127.0.0.1:{port}"
    secure_ena_connection(config)
    yield config

    server.should_exit = True
    thread.join()


def test_project_and_sample_accessions_depend_on_the_alias(config: Config):
    def submit(kind: str, alias: str) -> dict:
        xml = {
            "SUBMISSION": "<SUBMISSION/>",
            kind: f'<{kind}_SET><{kind} center_name="Center" alias="{alias}"/></{kind}_SET>',
        }
        response = post_webin_with_retry(config, xml)
        assert response.ok
        return xmltodict.parse(response.text)["RECEIPT"][kind]

    assert submit("PROJECT", "a")["@accession"].startswith("PRJEB")
    sample = submit("SAMPLE", "a")
    assert sample["EXT_ID"]["@accession"].startswith("SAMEA")
    assert submit("SAMPLE", "a") == sample
    assert submit("SAMPLE", "b") != sample


def test_raw_reads(config: Config, tmp_path: Path):
    manifest = tmp_path / "manifest.tsv"
    manifest.write_text("ASSEMBLYNAME\ttest\n", encoding="utf-8")

    raw_reads = create_ena_raw_reads(config, str(manifest)).result
    assert raw_reads
    assert raw_reads.keys() == {"erx_accession", "run_accession"}


@pytest.mark.parametrize(("organism", "segments"), [("west-nile", ["main"]), ("cchf", ["L", "M"])])
def test_assembly(config: Config, tmp_path: Path, organism: str, segments: list[str]):
    chromosome_list = tmp_path / "chromosome_list.gz"
    chromosome_list.write_bytes(gzip.compress("\n".join(segments).encode()))
    manifest = tmp_path / "manifest.tsv"
    manifest.write_text(f"CHROMOSOME_LIST\t{chromosome_list}\n", encoding="utf-8")

    assembly = create_ena_assembly(config, str(manifest)).result
    assert assembly
    result = get_ena_analysis_process(
        config, str(assembly["erz_accession"]), segments, config.enaOrganisms[organism]
    ).result
    assert result
    assert str(result["gca_accession"]).startswith("GCA_")
    insdc_accessions = [v for k, v in result.items() if k.startswith("insdc_accession_full")]
    assert len(set(insdc_accessions)) == len(segments)


def test_accession_exists(config: Config):
    assert accession_exists("PRJEB1", config)
