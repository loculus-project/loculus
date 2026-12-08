from __future__ import annotations

import logging
from collections.abc import Iterable
from dataclasses import dataclass, field
from enum import StrEnum, unique
from typing import Any, Final

from .nextclade_annotation import NextcladeAnnotation

logger = logging.getLogger(__name__)

AccessionVersion = str  # {accession}.{version}
GeneName = str
SegmentName = str
SequenceName = str
NucleotideSequence = str
AminoAcidSequence = str
GenericSequence = AminoAcidSequence | NucleotideSequence
NucleotideInsertion = str
AminoAcidInsertion = str
FunctionName = str  # Name of function present in processing_functions
ArgName = str  # Name of argument present in processing_functions
ArgValue = (
    list[str] | str | bool | int | float | None
)  # Value of an argument passed to processing_functions
InputField = str  # Name of field in input data, either submitted metadata or NextcladeMetadata
ProcessedMetadataValue = str | int | float | bool | None
ProcessedMetadata = dict[str, ProcessedMetadataValue]
InputMetadataValue = str | None
InputMetadata = dict[str, InputMetadataValue]
FastaId = str
ProcessingAttemptId = str

ProcessingAnnotationAlignment: Final = "alignment"


@unique
class FileCategory(StrEnum):
    RAW_READS = "rawReads"
    ANNOTATIONS = "annotations"
    # Derived from raw reads by the raw-reads processing service
    ALIGNMENT = "alignment"
    COVERAGE = "coverage"
    READ_CONSENSUS = "readConsensus"


# Files the raw-reads processing service writes per derived category (one upload URL each).
DERIVED_FILE_COUNTS = {
    FileCategory.ALIGNMENT: 2,
    FileCategory.COVERAGE: 3,
    FileCategory.READ_CONSENSUS: 2,
}


@unique
class AnnotationSourceType(StrEnum):
    METADATA = "Metadata"
    NUCLEOTIDE_SEQUENCE = "NucleotideSequence"
    FILE = "File"


@dataclass(frozen=True)
class AnnotationSource:
    name: str
    type: AnnotationSourceType

    def __hash__(self):
        return hash((self.name, self.type))


@dataclass(frozen=True)
class ProcessingAnnotation:
    unprocessedFields: list[AnnotationSource]  # noqa: N815
    processedFields: list[AnnotationSource]  # noqa: N815
    message: str

    def __post_init__(self):
        object.__setattr__(self, "unprocessedFields", tuple(self.unprocessedFields))
        object.__setattr__(self, "processedFields", tuple(self.processedFields))

    def __hash__(self):
        return hash((self.unprocessedFields, self.processedFields, self.message))

    @classmethod
    def from_fields(
        cls,
        input_fields: Iterable[str],
        output_fields: Iterable[str],
        type: AnnotationSourceType,
        message: str,
    ):
        return cls(
            unprocessedFields=[AnnotationSource(name=f, type=type) for f in input_fields],
            processedFields=[AnnotationSource(name=f, type=type) for f in output_fields],
            message=message,
        )

    @classmethod
    def from_single(cls, name: str, type, message: str):
        return cls.from_fields([name], [name], type, message)


@dataclass
class FileIdAndNameAndReadUrl:
    fileId: str  # noqa: N815
    name: str
    url: str | None = None


@dataclass(frozen=True)
class ProcessingContext:
    """Runtime context that is the same for every processing function call for a given
    accession, as opposed to `FunctionArgs` which holds the literal, per-function arguments
    declared in the organism's YAML config.
    """

    accession_version: AccessionVersion
    submission_id: str
    group_id: int
    insdc_ingest_group_id: int
    submitted_at: str
    # Identifies the claim, returned unchanged with the result
    processing_attempt_id: ProcessingAttemptId
    # Unix timestamp at which the claim expires
    lease_until: int
    # NCBI biosample/raw reads accessions that the entry may link despite being a direct submission
    allowed_ncbi_accessions: frozenset[str] = frozenset()

    @property
    def is_insdc_ingest_group(self) -> bool:
        return self.group_id == self.insdc_ingest_group_id


@dataclass
class UnprocessedEntry:
    context: ProcessingContext
    metadata: InputMetadata
    unalignedNucleotideSequences: dict[SequenceName, NucleotideSequence | None]  # noqa: N815
    files: dict[FileCategory, list[FileIdAndNameAndReadUrl]] | None


FunctionInputs = dict[ArgName, InputField]
FunctionArgs = dict[ArgName, ArgValue]


@dataclass
class UnprocessedAfterNextclade:
    metadata: InputMetadata
    context: ProcessingContext
    files: dict[FileCategory, list[FileIdAndNameAndReadUrl]] | None
    # Derived metadata produced by Nextclade
    nextcladeMetadata: dict[SequenceName, Any] | None  # noqa: N815
    unalignedNucleotideSequences: dict[SequenceName, NucleotideSequence | None]  # noqa: N815
    alignedNucleotideSequences: dict[SequenceName, NucleotideSequence | None]  # noqa: N815
    nucleotideInsertions: dict[SequenceName, list[NucleotideInsertion]]  # noqa: N815
    alignedAminoAcidSequences: dict[GeneName, AminoAcidSequence | None]  # noqa: N815
    aminoAcidInsertions: dict[GeneName, list[AminoAcidInsertion]]  # noqa: N815
    sequenceNameToFastaId: dict[SequenceName, FastaId]  # noqa: N815
    errors: list[ProcessingAnnotation]
    warnings: list[ProcessingAnnotation]
    # QC metrics of the raw reads, from the raw-reads processing service
    rawReadsMetrics: dict[str, int | float | None] = field(default_factory=dict)  # noqa: N815


@dataclass
class ProcessedData:
    metadata: ProcessedMetadata
    files: dict[FileCategory, list[FileIdAndNameAndReadUrl]] | None
    unalignedNucleotideSequences: dict[SequenceName, Any]  # noqa: N815
    alignedNucleotideSequences: dict[SequenceName, Any]  # noqa: N815
    nucleotideInsertions: dict[SequenceName, Any]  # noqa: N815
    alignedAminoAcidSequences: dict[GeneName, Any]  # noqa: N815
    aminoAcidInsertions: dict[GeneName, Any]  # noqa: N815
    sequenceNameToFastaId: dict[SequenceName, FastaId]  # noqa: N815


@dataclass
class Annotation:
    message: str


@dataclass
class Alert:
    errors: list[ProcessingAnnotation] = field(default_factory=list)
    warnings: list[ProcessingAnnotation] = field(default_factory=list)


Alerts = dict[AccessionVersion, Alert]


@dataclass
class ProcessedEntry:
    accession: str
    version: int
    # The claim id from extract-unprocessed-data, returned unchanged
    processingAttemptId: ProcessingAttemptId  # noqa: N815
    data: ProcessedData
    errors: list[ProcessingAnnotation] = field(default_factory=list)
    warnings: list[ProcessingAnnotation] = field(default_factory=list)


@dataclass
class SubmissionData:
    """Wraps a processed entry together with group ID and annotation information.
    The processed entry is submitted as usual,
    but the annotations need to be uploaded separately."""

    processed_entry: ProcessedEntry
    group_id: int
    annotations: dict[SequenceName, NextcladeAnnotation | None] | None = None


@dataclass
class InputData:
    datum: InputMetadataValue
    warnings: list[ProcessingAnnotation] = field(default_factory=list)
    errors: list[ProcessingAnnotation] = field(default_factory=list)


@dataclass
class ProcessingResult:
    datum: ProcessedMetadataValue
    warnings: list[ProcessingAnnotation] = field(default_factory=list)
    errors: list[ProcessingAnnotation] = field(default_factory=list)


@dataclass
class RawProcessingResult:
    """A simplified ProcessingResult where warnings/errors are plain strings.

    Processing functions return this type; the caller (call_function) converts
    it into a full ProcessingResult by attaching input_fields, output_field,
    and annotation source type information.
    """

    datum: ProcessedMetadataValue = None
    warnings: list[str] = field(default_factory=list)
    errors: list[str] = field(default_factory=list)


def processing_error(message: str) -> RawProcessingResult:
    """Helper to create a RawProcessingResult with a single error and no datum."""
    return RawProcessingResult(datum=None, errors=[message])


@unique
class SegmentClassificationMethod(StrEnum):
    """
    Methods for classifying genomic segments.

    - ALIGN: Best accuracy but slower; uses Nextclade datasets.
    - MINIMIZER: Fast; suitable for well-characterized organisms with low diversity.
    - DIAMOND: Protein-based alignment; useful for highly divergent sequences.
    """

    ALIGN = "align"
    MINIMIZER = "minimizer"
    DIAMOND = "diamond"

    @property
    def display_name(self) -> str:
        return {
            SegmentClassificationMethod.ALIGN: "nextclade align",
            SegmentClassificationMethod.MINIMIZER: "nextclade sort",
            SegmentClassificationMethod.DIAMOND: "diamond",
        }[self]


@dataclass
class SequenceAssignment:
    unalignedNucleotideSequences: dict[SequenceName, NucleotideSequence | None] = field(  # noqa: N815
        default_factory=dict
    )
    sequenceNameToFastaId: dict[SequenceName, FastaId] = field(default_factory=dict)  # noqa: N815
    alert: Alert = field(default_factory=Alert)


@dataclass
class SequenceAssignmentBatch:
    unalignedNucleotideSequences: dict[  # noqa: N815
        AccessionVersion, dict[SequenceName, NucleotideSequence | None]
    ] = field(default_factory=dict)
    sequenceNameToFastaId: dict[AccessionVersion, dict[SequenceName, FastaId]] = field(  # noqa: N815
        default_factory=dict
    )
    alerts: Alerts = field(default_factory=Alerts)


@dataclass
class FileUploadInfo:
    """Objects of this type are returned by the /files/request-upload endpoint."""

    fileId: str  # noqa: N815
    url: str
    headers: dict = field(default_factory=dict)


class MoleculeType(StrEnum):
    GENOMIC_DNA = "genomic DNA"
    GENOMIC_RNA = "genomic RNA"
    VIRAL_CRNA = "viral cRNA"


class Topology(StrEnum):
    LINEAR = "linear"
    CIRCULAR = "circular"


def _internal_error_message(message: str) -> str:
    full = f"Internal Error. {message} Please contact the administrator."
    logger.error(full)
    return full


def raw_internal_error(message: str) -> RawProcessingResult:
    return processing_error(_internal_error_message(message))
