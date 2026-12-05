"""Files derived from raw reads that passed validation, for quick inspection.

Reads are mapped to the organism reference(s) sent by preprocessing. Each derived
file category produces a fixed list of files, uploaded to presigned URLs that
preprocessing requested from the backend:

- alignment:     viewer BAM (downsampled to ~view_depth per window) and its index
- coverage:      per-base depth TSV.gz, coverage plot SVG, `samtools coverage` summary
- readConsensus: read-based consensus FASTA and its differences from the submitted sequences

These are a convenience, never a reason to reject a submission: callers turn any
failure into a warning.
"""

import gzip
import html
import json
import logging
import math
import random
import re
import subprocess
from collections.abc import Iterator
from dataclasses import dataclass
from enum import StrEnum
from pathlib import Path

import requests
from xopen import xopen

from raw_reads_processing.datatypes import (
    DerivedFile,
    DerivedFilesRequest,
    UploadTarget,
)

logger = logging.getLogger(__name__)


class DerivedCategory(StrEnum):
    ALIGNMENT = "alignment"
    COVERAGE = "coverage"
    READ_CONSENSUS = "readConsensus"


# Kept in sync with DERIVED_FILE_COUNTS in preprocessing, which requests one upload URL per file.
FILES_PER_CATEGORY: dict[DerivedCategory, tuple[str, ...]] = {
    DerivedCategory.ALIGNMENT: ("reads.bam", "reads.bam.bai"),
    DerivedCategory.COVERAGE: ("depth.tsv.gz", "coverage.svg", "coverage_summary.tsv"),
    DerivedCategory.READ_CONSENSUS: ("read_consensus.fasta", "read_consensus_diff.tsv"),
}

LONG_READ_MEAN_LENGTH = 500
COVERED_MIN_DEPTH = 10

# Scalar metrics returned to preprocessing, which maps them to metadata fields (input `rawReads.<key>`)
METRICS = (
    "readsCount",
    "readsQ30Pct",
    "readsMappedPct",
    "readsMeanDepth",
    "readsCovered10xPct",
    "readsConsensusDisagreements",
    "readsNsResolved",
)
WINDOW = 500
ACGT = frozenset("ACGT")


@dataclass(frozen=True)
class DerivedFilesSettings:
    threads: int
    view_depth: int
    consensus_min_depth: int
    consensus_call_fraction: float
    timeout_seconds: float


def _run(cmd: list[str] | str, timeout: float, **kwargs) -> subprocess.CompletedProcess:
    shell = isinstance(cmd, str)
    if shell:
        cmd = f"set -o pipefail; {cmd}"
    return subprocess.run(
        cmd,
        shell=shell,
        executable="/bin/bash" if shell else None,
        check=True,
        capture_output=True,
        text=True,
        timeout=timeout,
        **kwargs,
    )


def _mean_read_length(path: Path, max_reads: int = 2000) -> float:
    lengths = []
    with xopen(path, "rt") as f:
        for i, line in enumerate(f):
            if i % 4 == 1:
                lengths.append(len(line.strip()))
                if len(lengths) >= max_reads:
                    break
    return sum(lengths) / len(lengths) if lengths else 0.0


def _count_reads(paths: list[Path]) -> int:
    n = 0
    for path in paths:
        with xopen(path, "rb") as f:
            n += sum(1 for _ in f)
    return n // 4


def _pct(part: float, whole: float) -> float | None:
    return round(100 * part / whole, 2) if whole else None


def coverage_metrics(depth: dict[str, list[int]]) -> dict[str, float | None]:
    values = [d for seg in depth.values() for d in seg]
    return {
        "readsMeanDepth": round(sum(values) / len(values), 1) if values else None,
        "readsCovered10xPct": _pct(
            sum(d >= COVERED_MIN_DEPTH for d in values), len(values)
        ),
    }


def diff_metrics(diff_tsv: str) -> dict[str, int]:
    """Disagreements (SNPs and indels not flagged as likely artefacts) and submitted Ns the reads resolve."""
    disagreements = resolved = 0
    for line in diff_tsv.splitlines()[1:]:
        _seg, _pos, kind, sub, cons, note = line.split("\t")
        if kind in {"snp", "ins", "del"} and not note:
            disagreements += 1
        elif kind == "ambiguous" and sub == "N" and cons in ACGT:
            resolved += 1
        elif kind == "unaligned":
            # "<length>bp/<count>N": a run of Ns in the submitted sequence filled by the reads
            sub_len, sub_n = (int(x) for x in sub.removesuffix("N").split("bp/"))
            cons_len, cons_n = (int(x) for x in cons.removesuffix("N").split("bp/"))
            if sub_len and sub_n == sub_len:
                resolved += min(sub_n, cons_len - cons_n)
    return {"readsConsensusDisagreements": disagreements, "readsNsResolved": resolved}


def _write_fasta(path: Path, sequences: dict[str, str]) -> None:
    with path.open("w", encoding="utf-8") as f:
        for name, seq in sequences.items():
            f.write(f">{name}\n{seq}\n")


def _read_fasta(text: str) -> dict[str, str]:
    seqs: dict[str, list[str]] = {}
    name = None
    for raw in text.splitlines():
        line = raw.strip()
        if line.startswith(">"):
            name = line[1:].split()[0]
            seqs[name] = []
        elif name is not None:
            seqs[name].append(line)
    return {k: "".join(v).upper() for k, v in seqs.items()}


def _read_depth(path: Path) -> dict[str, list[int]]:
    depth: dict[str, list[int]] = {}
    with path.open(encoding="utf-8") as f:
        for line in f:
            contig, _, d = line.rstrip("\n").split("\t")
            depth.setdefault(contig, []).append(int(d))
    return depth


def coverage_svg(depth: dict[str, list[int]], title: str, min_depth: int) -> str:
    """One log-scale depth panel per contig with reads, as a dependency-free SVG."""
    contigs = [c for c, d in depth.items() if any(d)] or list(depth)
    width, panel_h, left, top = 1000, 140, 60, 30
    height = top + len(contigs) * (panel_h + 40)
    out = [
        (
            f'<svg xmlns="http://www.w3.org/2000/svg" width="{width}" height="{height}" '
            'font-family="sans-serif" font-size="11">'
        ),
        f'<text x="{left}" y="18" font-size="13">{html.escape(title)}</text>',
    ]
    plot_w = width - left - 20
    for i, contig in enumerate(contigs):
        d = depth[contig]
        y0 = top + i * (panel_h + 40) + 15
        top_val = max(max(d, default=1), min_depth, 1) * 1.5
        log_max = math.log10(top_val)

        def y(v: float, y0: int = y0, log_max: float = log_max) -> float:
            return y0 + panel_h - panel_h * (math.log10(max(v, 1)) / log_max)

        bins = min(len(d), plot_w)
        points = [f"{left},{y0 + panel_h}"]
        for b in range(bins):
            lo, hi = (
                b * len(d) // bins,
                max((b + 1) * len(d) // bins, b * len(d) // bins + 1),
            )
            points.append(f"{left + b * plot_w / bins:.1f},{y(max(d[lo:hi])):.1f}")
        points.append(f"{left + plot_w},{y0 + panel_h}")
        mean = sum(d) / len(d) if d else 0
        covered = sum(v >= min_depth for v in d) / len(d) if d else 0
        out += [
            (
                f'<text x="{left}" y="{y0 - 3}">{html.escape(contig)}: mean depth {mean:,.0f}, '
                f"{covered:.1%} of {len(d):,} positions &#8805; {min_depth}x</text>"
            ),
            f'<rect x="{left}" y="{y0}" width="{plot_w}" height="{panel_h}" fill="none" stroke="#999"/>',
            f'<polygon points="{" ".join(points)}" fill="#4477aa"/>',
            (
                f'<line x1="{left}" x2="{left + plot_w}" y1="{y(min_depth):.1f}" '
                f'y2="{y(min_depth):.1f}" stroke="#cc3311" stroke-dasharray="4 3"/>'
            ),
        ]
        for exp in range(int(log_max) + 1):
            out.append(
                f'<text x="{left - 5}" y="{y(10**exp) + 4:.1f}" text-anchor="end">{10**exp:,}</text>'
            )
        out.append(
            f'<text x="{left + plot_w}" y="{y0 + panel_h + 14}" text-anchor="end">{len(d):,} bp</text>'
        )
    out.append("</svg>")
    return "\n".join(out)


def _downsample_sam(
    lines: Iterator[str], window_mean: dict[tuple[str, int], float], target: int
) -> Iterator[str]:
    """Keep a read with probability target / mean depth of the window it starts in."""
    rng = random.Random(42)
    for line in lines:
        if line.startswith("@"):
            yield line
            continue
        fields = line.split("\t", 4)
        mean = window_mean.get((fields[2], (int(fields[3]) - 1) // WINDOW), 0.0)
        if mean <= target or rng.random() < target / mean:
            yield line


def _window_means(depth: dict[str, list[int]]) -> dict[tuple[str, int], float]:
    means = {}
    for contig, d in depth.items():
        for w in range(0, len(d), WINDOW):
            chunk = d[w : w + WINDOW]
            means[(contig, w // WINDOW)] = sum(chunk) / len(chunk)
    return means


def _is_tandem(seq: str, max_period: int = 12) -> bool:
    """True if seq is at least two copies of a unit of up to max_period bases."""
    for p in range(1, min(max_period, len(seq) // 2) + 1):
        if all(seq[i] == seq[i + p] for i in range(len(seq) - p)):
            return True
    return False


def _homopolymer_run(seq: str, start: int, end: int, base: str) -> int:
    """Length of the run of `base` around seq[start:end], including that slice."""
    left = start
    while left > 0 and seq[left - 1] == base:
        left -= 1
    right = end
    while right < len(seq) and seq[right] == base:
        right += 1
    return right - left


def _artefact_note(kind: str, val: str, sub: str, pos: int, long_reads: bool) -> str:
    if _is_tandem(val) and len(val) >= 4:
        # Short reads rarely span tandem repeats; copy numbers are uncertain on both sides.
        return "likely_artefact:tandem_repeat"
    if long_reads and len(set(val)) == 1:
        # pos is 0-based: start of the deleted bases, or where the bases are inserted.
        deleted = len(val) if kind.endswith("del") else 0
        run = _homopolymer_run(sub, pos, pos + deleted, val[0]) + (len(val) - deleted)
        if run >= 3:
            # Nanopore basecalls are unreliable in homopolymers; a pileup consensus inherits that.
            return "likely_artefact:homopolymer"
    return ""


def diff_consensus(
    submitted: dict[str, str],
    consensus: dict[str, str],
    tmp: Path,
    timeout: float,
    long_reads: bool = False,
) -> str:
    """TSV of differences between read consensus and submitted sequence, in submitted coordinates.

    kind: snp, ins, del (real disagreements); ambiguous* (N on one side); unaligned (between
    alignment blocks, usually N runs). note flags indels that are likely artefacts: inside a
    short tandem repeat (e.g. the mpox ATATACATT repeat near 178 kb), or homopolymer indels in
    long-read data.
    """
    rows = ["segment\tsubmitted_pos\tkind\tsubmitted\tconsensus\tnote"]
    pairs = []
    for seg, cons in consensus.items():
        if seg in submitted:
            pairs.append((seg, submitted[seg], cons))
    if not pairs and len(submitted) == 1 and consensus:
        # Multi-reference organisms: the submitted sequence and the best-covered reference.
        seg, sub = next(iter(submitted.items()))
        best = max(consensus.values(), key=lambda s: sum(c in ACGT for c in s))
        pairs.append((seg, sub, best))
    for seg, sub, cons in pairs:
        sub_path, cons_path = tmp / "diff_submitted.fa", tmp / "diff_consensus.fa"
        _write_fasta(sub_path, {"s": sub})
        _write_fasta(cons_path, {"c": cons})
        paf = _run(
            [
                "minimap2",
                "-c",
                "-x",
                "asm5",
                "--cs=long",
                "--secondary=no",
                str(sub_path),
                str(cons_path),
            ],
            timeout,
        ).stdout.splitlines()
        blocks = []
        for f in sorted((line.split("\t") for line in paf), key=lambda f: -int(f[9])):
            q0, q1, t0, t1 = int(f[2]), int(f[3]), int(f[7]), int(f[8])
            if f[4] != "+":
                continue
            if all(
                (t1 <= b[2] and q1 <= b[0]) or (t0 >= b[3] and q0 >= b[1])
                for b in blocks
            ):
                cs = next(x[5:] for x in f[12:] if x.startswith("cs:Z:"))
                blocks.append((q0, q1, t0, t1, cs))
        blocks.sort(key=lambda b: b[2])
        for i, (q0, _q1, t0, _t1, cs) in enumerate(blocks):
            if i:
                prev = blocks[i - 1]
                gap_s, gap_c = sub[prev[3] : t0], cons[prev[1] : q0]
                if gap_s or gap_c:
                    rows.append(
                        f"{seg}\t{prev[3] + 1}\tunaligned\t{len(gap_s)}bp/{gap_s.count('N')}N\t"
                        f"{len(gap_c)}bp/{gap_c.count('N')}N\t"
                    )
            pos = t0
            for op, val in re.findall(r"([=*+\-~])([a-zA-Z0-9]+)", cs):
                val = val.upper()
                if op == "=":
                    pos += len(val)
                elif op == "*":
                    ref_b, alt_b = val[0], val[1]
                    kind = "snp" if ref_b in ACGT and alt_b in ACGT else "ambiguous"
                    rows.append(f"{seg}\t{pos + 1}\t{kind}\t{ref_b}\t{alt_b}\t")
                    pos += 1
                elif op in "+-":
                    kind = "ins" if op == "+" else "del"
                    if set(val) <= {"N"}:
                        kind = f"ambiguous_{kind}"
                    note = _artefact_note(kind, val, sub, pos, long_reads)
                    if op == "+":
                        rows.append(f"{seg}\t{pos}\t{kind}\t-\t{val}\t{note}")
                    else:
                        rows.append(f"{seg}\t{pos + 1}\t{kind}\t{val}\t-\t{note}")
                        pos += len(val)
    return "\n".join(rows) + "\n"


def _upload(path: Path, target: UploadTarget, timeout: float) -> None:
    with path.open("rb") as f:
        response = requests.put(
            target.url,
            data=f,
            headers={"Content-Type": "application/octet-stream", **target.headers},
            timeout=timeout,
        )
    response.raise_for_status()


def derive_files(
    accession_version: str,
    reads: list[Path],
    request: DerivedFilesRequest,
    settings: DerivedFilesSettings,
    work_dir: Path,
) -> tuple[list[DerivedFile], dict[str, int | float | None]]:
    """Map reads, compute the requested categories' files and upload them; also return metrics."""
    categories = [DerivedCategory(c) for c in request.categories]
    names = [n for c in categories for n in FILES_PER_CATEGORY[c]]
    if len(request.uploads) < len(names):
        msg = f"need {len(names)} upload URLs, got {len(request.uploads)}"
        raise ValueError(msg)
    t = settings.timeout_seconds
    threads = str(settings.threads)
    work = work_dir / "derived"
    work.mkdir()
    ref = work / "reference.fasta"
    _write_fasta(ref, request.reference)

    metrics: dict[str, int | float | None] = dict.fromkeys(METRICS)
    long_reads = _mean_read_length(reads[0]) >= LONG_READ_MEAN_LENGTH
    if long_reads:
        mapped_input, preset = [str(r) for r in reads], "map-ont"
        metrics["readsCount"] = _count_reads(reads)
    else:
        trimmed = [work / f"trimmed_{i}.fastq.gz" for i in range(len(reads))]
        cmd = [
            "fastp",
            "-w",
            threads,
            "-j",
            str(work / "fastp.json"),
            "-h",
            "/dev/null",
            "-i",
            str(reads[0]),
            "-o",
            str(trimmed[0]),
        ]
        if len(reads) == 2:
            cmd += [
                "-I",
                str(reads[1]),
                "-O",
                str(trimmed[1]),
                "--detect_adapter_for_pe",
            ]
        _run(cmd, t)
        mapped_input, preset = [str(p) for p in trimmed], "sr"
        before = json.loads((work / "fastp.json").read_text(encoding="utf-8"))[
            "summary"
        ]["before_filtering"]
        metrics["readsCount"] = before["total_reads"]
        metrics["readsQ30Pct"] = round(100 * before["q30_rate"], 2)

    full_bam = work / "full.bam"
    _run(
        f"minimap2 -t {threads} -ax {preset} --secondary=no {ref} {' '.join(mapped_input)} 2>/dev/null"
        f" | samtools view -u -F 4 - | samtools sort -@ {threads} -m 512M -o {full_bam} -",
        t,
    )
    _run(["samtools", "index", str(full_bam)], t)

    depth_txt = work / "depth.txt"
    _run(f"samtools depth -a -J {full_bam} > {depth_txt}", t)
    depth = _read_depth(depth_txt)
    if not any(any(d) for d in depth.values()):
        msg = "no reads mapped to the reference"
        raise ValueError(msg)
    metrics |= coverage_metrics(depth)
    mapped = int(
        _run(["samtools", "view", "-c", "-F", "0x904", str(full_bam)], t).stdout
    )
    metrics["readsMappedPct"] = _pct(mapped, metrics["readsCount"] or 0)

    acc = accession_version
    out: dict[str, Path] = {}
    if DerivedCategory.ALIGNMENT in categories:
        view_bam = work / f"{acc}.reads.bam"
        window_mean = _window_means(depth)
        with (
            subprocess.Popen(
                ["samtools", "view", "-h", str(full_bam)],
                stdout=subprocess.PIPE,
                text=True,
            ) as reader,
            subprocess.Popen(
                ["samtools", "view", "-b", "-o", str(view_bam), "-"],
                stdin=subprocess.PIPE,
                text=True,
            ) as writer,
        ):
            assert reader.stdout is not None and writer.stdin is not None
            writer.stdin.writelines(
                _downsample_sam(reader.stdout, window_mean, settings.view_depth)
            )
            writer.stdin.close()
        _run(["samtools", "index", str(view_bam)], t)
        out["reads.bam"] = view_bam
        out["reads.bam.bai"] = Path(f"{view_bam}.bai")
    if DerivedCategory.COVERAGE in categories:
        depth_gz = work / f"{acc}.depth.tsv.gz"
        with depth_txt.open("rb") as src, gzip.open(depth_gz, "wb") as dst:
            dst.write(b"segment\tposition\tdepth\n")
            dst.writelines(src)
        svg = work / f"{acc}.coverage.svg"
        svg.write_text(
            coverage_svg(
                depth, f"{acc}: read depth (log scale)", settings.consensus_min_depth
            ),
            encoding="utf-8",
        )
        summary = work / f"{acc}.coverage_summary.tsv"
        summary.write_text(
            _run(["samtools", "coverage", str(full_bam)], t).stdout, encoding="utf-8"
        )
        out |= {
            "depth.tsv.gz": depth_gz,
            "coverage.svg": svg,
            "coverage_summary.tsv": summary,
        }
    if DerivedCategory.READ_CONSENSUS in categories:
        raw = _run(
            [
                "samtools",
                "consensus",
                "-a",
                "-m",
                "simple",
                "--show-del",
                "no",
                "--show-ins",
                "yes",
                "--min-MQ",
                "20",
                "--min-BQ",
                "20",
                "-d",
                str(settings.consensus_min_depth),
                "-c",
                str(settings.consensus_call_fraction),
                str(full_bam),
            ],
            t,
        ).stdout
        consensus = {k: v for k, v in _read_fasta(raw).items() if v.strip("N")}
        fasta = work / f"{acc}.read_consensus.fasta"
        _write_fasta(fasta, {f"{acc}|{k}": v for k, v in consensus.items()})
        diff = work / f"{acc}.read_consensus_diff.tsv"
        submitted = {k: v.upper() for k, v in request.submitted.items() if v}
        diff_tsv = diff_consensus(submitted, consensus, work, t, long_reads=long_reads)
        diff.write_text(diff_tsv, encoding="utf-8")
        metrics |= diff_metrics(diff_tsv)
        out |= {"read_consensus.fasta": fasta, "read_consensus_diff.tsv": diff}

    derived = []
    for category, target in zip(
        [c for c in categories for _ in FILES_PER_CATEGORY[c]],
        request.uploads,
        strict=False,
    ):
        name = names[len(derived)]
        path = out[name]
        _upload(path, target, t)
        derived.append(
            DerivedFile(category=category.value, fileId=target.fileId, name=path.name)
        )
        logger.info(
            "Uploaded derived file %s (%d bytes) for %s",
            path.name,
            path.stat().st_size,
            acc,
        )
    logger.info("Read metrics for %s: %s", acc, metrics)
    return derived, metrics
