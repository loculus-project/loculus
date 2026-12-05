import gzip
import random
import shutil
from pathlib import Path

import pytest
from conftest import missing_dependency

from raw_reads_processing import derived_files
from raw_reads_processing.datatypes import DerivedFilesRequest, UploadTarget
from raw_reads_processing.derived_files import (
    FILES_PER_CATEGORY,
    DerivedCategory,
    DerivedFilesSettings,
    _artefact_note,
    _is_tandem,
    coverage_svg,
    derive_files,
    diff_metrics,
)

COMPLEMENT = str.maketrans("ACGT", "TGCA")


@pytest.fixture
def mapping_tools(request):
    for tool in ("minimap2", "samtools", "fastp"):
        if shutil.which(tool) is None:
            missing_dependency(request, f"{tool} not found")


def _simulate_pairs(reference: str, n: int, tmp_path: Path) -> list[Path]:
    rng = random.Random(1)
    r1, r2 = tmp_path / "reads_1.fastq.gz", tmp_path / "reads_2.fastq.gz"
    with gzip.open(r1, "wt") as f1, gzip.open(r2, "wt") as f2:
        for i in range(n):
            start = rng.randrange(0, len(reference) - 400)
            fragment = reference[start : start + 400]
            mate2 = fragment[-150:].translate(COMPLEMENT)[::-1]
            f1.write(f"@r{i}/1\n{fragment[:150]}\n+\n{'I' * 150}\n")
            f2.write(f"@r{i}/2\n{mate2}\n+\n{'I' * 150}\n")
    return [r1, r2]


def test_is_tandem():
    assert _is_tandem("ATATACATT" * 6)
    assert _is_tandem("AAAA")
    assert not _is_tandem("A")
    assert not _is_tandem("ACGTTGCAAC")


def test_artefact_notes():
    sub = "ACGTTTTTGCA" + "ATATACATT" * 5 + "GG"
    assert (
        _artefact_note("del", "T", sub, 4, long_reads=True)
        == "likely_artefact:homopolymer"
    )
    assert _artefact_note("del", "T", sub, 4, long_reads=False) == ""
    assert _artefact_note("ins", "ATATACATT" * 2, sub, 11, long_reads=False) == (
        "likely_artefact:tandem_repeat"
    )
    assert _artefact_note("del", "C", sub, 1, long_reads=True) == ""


def test_coverage_svg_skips_contigs_without_reads():
    svg = coverage_svg({"DENV-1": [0, 5, 20, 20], "DENV-2": [0, 0, 0, 0]}, "x", 10)
    assert "DENV-1" in svg
    assert "DENV-2" not in svg
    assert svg.startswith("<svg")


def test_derive_files_maps_reads_and_uploads_every_file(
    tmp_path, monkeypatch, mapping_tools
):
    rng = random.Random(0)
    reference = "".join(rng.choice("ACGT") for _ in range(5000))
    submitted = (
        reference[:2000]
        + ("G" if reference[2000] != "G" else "C")
        + reference[2001:3000]
        + "N" * 10
        + reference[3010:]
    )
    reads = _simulate_pairs(reference, 3000, tmp_path)

    uploaded = {}
    monkeypatch.setattr(
        derived_files,
        "_upload",
        lambda path, target, timeout: uploaded.__setitem__(
            target.fileId, path.read_bytes()
        ),
    )
    categories = list(DerivedCategory)
    n_files = sum(len(FILES_PER_CATEGORY[c]) for c in categories)
    request = DerivedFilesRequest(
        categories=[c.value for c in categories],
        reference={"main": reference},
        submitted={"main": submitted},
        uploads=[
            UploadTarget(fileId=f"F{i}", url=f"https://s3/F{i}") for i in range(n_files)
        ],
    )
    settings = DerivedFilesSettings(
        threads=2,
        view_depth=50,
        consensus_min_depth=10,
        consensus_call_fraction=0.75,
        timeout_seconds=120,
    )

    result, metrics = derive_files("PP_TEST.1", reads, request, settings, tmp_path)

    assert [(f.category, f.name) for f in result] == [
        ("alignment", "PP_TEST.1.reads.bam"),
        ("alignment", "PP_TEST.1.reads.bam.bai"),
        ("coverage", "PP_TEST.1.depth.tsv.gz"),
        ("coverage", "PP_TEST.1.coverage.svg"),
        ("coverage", "PP_TEST.1.coverage_summary.tsv"),
        ("readConsensus", "PP_TEST.1.read_consensus.fasta"),
        ("readConsensus", "PP_TEST.1.read_consensus_diff.tsv"),
    ]
    assert set(uploaded) == {f"F{i}" for i in range(n_files)}

    consensus = uploaded["F5"].decode().splitlines()
    assert consensus[0] == ">PP_TEST.1|main"
    assert sum(a == b for a, b in zip(consensus[1], reference, strict=False)) > 4500

    diff = uploaded["F6"].decode().splitlines()
    assert diff[0].startswith("segment\tsubmitted_pos\tkind")
    assert any(row.split("\t")[1:3] == ["2001", "snp"] for row in diff[1:])

    full_depth = gzip.decompress(uploaded["F2"]).decode().splitlines()
    assert full_depth[0] == "segment\tposition\tdepth"
    assert len(full_depth) == 5001

    assert metrics["readsCount"] == 6000
    assert metrics["readsQ30Pct"] == 100
    assert metrics["readsMappedPct"] > 95
    assert metrics["readsMeanDepth"] > 100
    assert metrics["readsCovered10xPct"] > 95
    assert metrics["readsConsensusDisagreements"] == 1
    assert metrics["readsNsResolved"] == 10


def test_diff_metrics():
    diff = (
        "segment\tsubmitted_pos\tkind\tsubmitted\tconsensus\tnote\n"
        "main\t5\tsnp\tA\tG\t\n"
        "main\t9\tdel\tT\t-\tlikely_artefact:homopolymer\n"
        "main\t20\tins\t-\tAC\t\n"
        "main\t30\tambiguous\tN\tC\t\n"
        "main\t31\tambiguous\tA\tN\t\n"
        "main\t100\tunaligned\t50bp/50N\t50bp/2N\t\n"
        "main\t200\tunaligned\t10bp/3N\t10bp/0N\t\n"
    )
    assert diff_metrics(diff) == {
        "readsConsensusDisagreements": 2,
        "readsNsResolved": 49,
    }


def test_derive_files_without_mapped_reads_raises(tmp_path, mapping_tools):
    reads = _simulate_pairs(
        "".join(random.Random(2).choice("ACGT") for _ in range(3000)), 50, tmp_path
    )
    request = DerivedFilesRequest(
        categories=["coverage"],
        reference={
            "main": "".join(random.Random(3).choice("ACGT") for _ in range(3000))
        },
        uploads=[UploadTarget(fileId=f"F{i}", url="https://s3/x") for i in range(3)],
    )
    settings = DerivedFilesSettings(2, 50, 10, 0.75, 60)
    with pytest.raises(ValueError, match="no reads mapped"):
        derive_files("PP_TEST.1", reads, request, settings, tmp_path)
