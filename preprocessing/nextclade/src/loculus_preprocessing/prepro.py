import logging
import time
from collections import defaultdict
from collections.abc import Sequence
from pathlib import Path
from tempfile import TemporaryDirectory
from typing import Any

from pydantic import ValidationError

from .backend import (
    download_diamond_db,
    download_minimizer,
    fetch_unprocessed_sequences,
    request_upload,
    submit_processed_sequences,
    upload_embl_file_to_presigned_url,
)
from .config import (
    ASSIGNED_REFERENCE_PREFIX,
    FILES_PREFIX,
    LENGTH,
    LENGTH_PREFIX,
    NEXTCLADE_PREFIX,
    PROCESSED_PREFIX,
    RAW_READS_PREFIX,
    AlignmentRequirement,
    Config,
    ProcessingSpec,
    SequenceName,
)
from .datatypes import (
    DERIVED_FILE_COUNTS,
    AccessionVersion,
    AminoAcidInsertion,
    AminoAcidSequence,
    AnnotationSource,
    AnnotationSourceType,
    FileCategory,
    FileIdAndNameAndReadUrl,
    GeneName,
    InputData,
    InputMetadata,
    NucleotideInsertion,
    NucleotideSequence,
    ProcessedData,
    ProcessedEntry,
    ProcessedMetadata,
    ProcessedMetadataValue,
    ProcessingAnnotation,
    ProcessingAnnotationAlignment,
    ProcessingContext,
    ProcessingResult,
    SegmentClassificationMethod,
    SegmentName,
    SubmissionData,
    UnprocessedAfterNextclade,
    UnprocessedEntry,
    _internal_error_message,
)
from .embl import create_flatfile
from .external_services import DerivedFilesRequest, ExternalServices, UploadTarget
from .nextclade import (
    assign_segment_using_header,
    download_nextclade_dataset,
    enrich_with_nextclade,
)
from .nextclade_annotation import NextcladeAnnotation
from .processing_functions import (
    ProcessingFunctions,
    null_per_backend,
    process_frameshifts,
    process_labeled_mutations,
    process_mutations_from_clade_founder,
    process_phenotype_values,
    process_stop_codons,
)
from .sequence_checks import error_on_excess_sequences, errors_if_non_iupac

logger = logging.getLogger(__name__)


def accession_from_str(id_str: AccessionVersion) -> str:
    return id_str.split(".")[0]


def version_from_str(id_str: AccessionVersion) -> int:
    return int(id_str.split(".")[1])


class MultipleSequencesPerSegmentError(Exception):
    def __init__(self, references: list[str]):
        self.references = references
        super().__init__()

    def get_processing_annotation(
        self, processed_field_name: str, organism: str
    ) -> ProcessingAnnotation:
        return ProcessingAnnotation(
            unprocessedFields=[
                AnnotationSource(name=reference, type=AnnotationSourceType.NUCLEOTIDE_SEQUENCE)
                for reference in self.references
            ],
            processedFields=[
                AnnotationSource(name=processed_field_name, type=AnnotationSourceType.METADATA)
            ],
            message=(
                f"Organism {organism} is configured to only accept one sequence per segment, "
                f"found multiple valid sequences: {self.references}."
            ),
        )


def get_dataset_name(
    segment: SegmentName,
    data_per_dataset: dict[SequenceName, Any] | None,
    config: Config,
    reference: str | None = None,
) -> str | None:
    """Returns the name of the dataset to use based on spec args"""
    valid_datasets = (
        [key for key, value in data_per_dataset.items() if value] if data_per_dataset else []
    )
    lapis_names = [
        dataset
        for dataset in valid_datasets
        if config.get_dataset_by_name(dataset).segment == segment
    ]
    if reference is not None:
        lapis_names = [
            dataset
            for dataset in lapis_names
            if config.get_dataset_by_name(dataset).reference_name == reference
        ]
    if not lapis_names:
        return None
    if len(lapis_names) > 1:
        raise MultipleSequencesPerSegmentError(lapis_names)
    return lapis_names[0]


def truncate_after_wildcard(path: str, separator: str = ".") -> str:
    parts = path.split(separator)
    if "*" in parts:
        return separator.join(parts[: parts.index("*")])
    return path


def get_nested_metadata(metadata: dict[str, Any], path: str, separator: str = ".") -> Any | None:
    value: Any = metadata
    for part in path.split(separator):
        if not isinstance(value, dict):
            return None
        value = value.get(part)
        if value is None:
            return None
    return value


def add_nextclade_metadata(
    spec: ProcessingSpec,
    unprocessed: UnprocessedAfterNextclade,
    nextclade_path: str,
    config: Config,
) -> InputData:
    try:
        segment = spec.args.get("segment", "main") if spec.args else "main"
        if not isinstance(segment, str):
            msg = f"add_nextclade_metadata: segment must be str, got {type(segment)}"
            raise TypeError(msg)
        reference = spec.args.get("reference", None) if spec.args else None
        if not isinstance(reference, str) and reference is not None:
            msg = f"add_nextclade_metadata: reference must be str, got {type(reference)}"
            raise TypeError(msg)
        sequence_name = get_dataset_name(
            segment,
            unprocessed.nextcladeMetadata,
            config,
            reference,
        )
    except MultipleSequencesPerSegmentError as e:
        error_annotation = e.get_processing_annotation(
            processed_field_name=nextclade_path, organism=config.organism
        )
        logger.error(error_annotation.message)
        return InputData(datum=None, errors=[error_annotation])

    if (
        not unprocessed.nextcladeMetadata
        or sequence_name not in unprocessed.nextcladeMetadata
        or unprocessed.nextcladeMetadata[sequence_name] is None
    ):
        return InputData(datum=None)

    raw: Any | None = get_nested_metadata(
        unprocessed.nextcladeMetadata[sequence_name],
        truncate_after_wildcard(nextclade_path),
    )

    match nextclade_path:
        case "frameShifts":
            return process_frameshifts(raw)
        case "qc.stopCodons.stopCodons":
            return process_stop_codons(raw)
        case "phenotypeValues":
            return process_phenotype_values(raw, spec.args)
        case (
            "cladeFounderInfo.aaMutations.*.privateSubstitutions"
            | "cladeNodeAttrFounderInfo.outbreak.aaMutations.*.privateSubstitutions"
        ):
            return process_mutations_from_clade_founder(raw, spec.args)
        case "privateAaMutations.*.labeledSubstitutions.substitution":
            return process_labeled_mutations(raw, spec.args)
        case _:
            return InputData(datum=str(raw))


def add_assigned_reference(
    spec: ProcessingSpec,
    unprocessed: UnprocessedAfterNextclade,
    config: Config,
) -> InputData:
    if not unprocessed.unalignedNucleotideSequences:
        return InputData(datum=None)
    segment = spec.args.get("segment", "main") if spec.args else "main"
    if not isinstance(segment, str):
        msg = f"add_assigned_reference: segment must be str, got {type(segment)}"
        raise TypeError(msg)
    name = get_dataset_name(segment, unprocessed.unalignedNucleotideSequences, config)
    if not name:
        return InputData(datum=None)
    reference = config.get_dataset_by_name(name).reference_name
    if not reference:
        return InputData(datum=None)
    return InputData(datum=reference)


def add_input_metadata(
    spec: ProcessingSpec,
    unprocessed: UnprocessedAfterNextclade,
    input_path: str,
    config: Config,
) -> InputData:
    """Returns value of input_path in unprocessed metadata"""
    if input_path.startswith(ASSIGNED_REFERENCE_PREFIX):
        return add_assigned_reference(spec, unprocessed, config=config)
    # If field starts with "nextclade.", take from nextclade metadata
    if input_path.startswith(NEXTCLADE_PREFIX):
        nextclade_path = input_path[len(NEXTCLADE_PREFIX) :]
        return add_nextclade_metadata(spec, unprocessed, nextclade_path, config=config)
    if input_path.startswith(RAW_READS_PREFIX):
        value = unprocessed.rawReadsMetrics.get(input_path.removeprefix(RAW_READS_PREFIX))
        # As a string like submitted metadata, so that a 0 is kept (identity drops falsy input)
        return InputData(datum=None if value is None else str(value))
    if input_path not in unprocessed.metadata:
        return InputData(datum=None)
    return InputData(datum=unprocessed.metadata[input_path])


def _call_processing_function(  # noqa: PLR0913, PLR0917
    spec: ProcessingSpec,
    output_field: str,
    input_data: InputMetadata,
    input_fields: list[str],
    context: ProcessingContext,
    external_services: ExternalServices,
) -> ProcessingResult:
    args = dict(spec.args) if spec.args else {}

    try:
        processing_result = ProcessingFunctions.call_function(
            spec.function,
            args,
            input_data,
            output_field,
            input_fields,
            context,
            external_services,
        )
    except Exception as e:
        msg = f"Processing for spec: {spec} with input data: {input_data} failed with {e}"
        raise RuntimeError(msg) from e

    return processing_result


def processed_entry_no_alignment(
    unprocessed: UnprocessedEntry,
    output_metadata: ProcessedMetadata,
    errors: list[ProcessingAnnotation],
    warnings: list[ProcessingAnnotation],
    sequenceNameToFastaId: dict[SequenceName, str],  # noqa: N803
) -> SubmissionData:
    """Process a single sequence without alignment"""

    aligned_nucleotide_sequences: dict[SequenceName, NucleotideSequence | None] = {}
    aligned_aminoacid_sequences: dict[GeneName, AminoAcidSequence | None] = {}
    nucleotide_insertions: dict[SequenceName, list[NucleotideInsertion]] = {}
    amino_acid_insertions: dict[GeneName, list[AminoAcidInsertion]] = {}

    accession_version = unprocessed.context.accession_version

    return SubmissionData(
        processed_entry=ProcessedEntry(
            accession=accession_from_str(accession_version),
            version=version_from_str(accession_version),
            processingAttemptId=unprocessed.context.processing_attempt_id,
            data=ProcessedData(
                metadata=output_metadata,
                files=unprocessed.files,
                unalignedNucleotideSequences=unprocessed.unalignedNucleotideSequences,
                alignedNucleotideSequences=aligned_nucleotide_sequences,
                nucleotideInsertions=nucleotide_insertions,
                alignedAminoAcidSequences=aligned_aminoacid_sequences,
                aminoAcidInsertions=amino_acid_insertions,
                sequenceNameToFastaId=sequenceNameToFastaId,
            ),
            errors=errors,
            warnings=warnings,
        ),
        group_id=unprocessed.context.group_id,
    )


def get_sequence_length(
    unaligned_nucleotide_sequences: dict[SegmentName, NucleotideSequence | None],
    name: SequenceName | None,
) -> int:
    if name is None:
        return 0
    sequence = unaligned_nucleotide_sequences.get(name)
    return len(sequence) if sequence else 0


def _try_compute_length_field(
    output_field: str,
    spec: ProcessingSpec,
    unprocessed: UnprocessedEntry | UnprocessedAfterNextclade,
    config: Config,
) -> tuple[bool, int | None]:
    """Compute the output_metadata value for a `length` or `length_<segment>` field.

    Returns (True, value) if `output_field` is a length field (value may be None on error).
    Returns (False, None) if `output_field` is not a length field, so the caller should fall
    through to normal processing_spec-based handling.
    """
    if output_field == LENGTH:
        try:
            segment = spec.args.get("segment", "main") if spec.args else "main"
            if not isinstance(segment, str):
                msg = f"get_output_metadata: segment must be str, got {type(segment)}"
                raise TypeError(msg)
            sequence_name = get_dataset_name(
                segment, unprocessed.unalignedNucleotideSequences, config
            )
        except MultipleSequencesPerSegmentError as e:
            error_annotation = e.get_processing_annotation(
                processed_field_name=output_field, organism=config.organism
            )
            logger.error(error_annotation.message)
            return True, None
        return True, get_sequence_length(unprocessed.unalignedNucleotideSequences, sequence_name)

    if output_field.startswith(LENGTH_PREFIX):
        sequence_name = get_dataset_name(
            output_field.removeprefix(LENGTH_PREFIX),
            unprocessed.unalignedNucleotideSequences,
            config,
        )
        return True, get_sequence_length(unprocessed.unalignedNucleotideSequences, sequence_name)

    return False, None


def _check_submitted_metadata(
    submitted_metadata: InputMetadata,
    config: Config,
) -> list[ProcessingAnnotation]:
    """Validates that metadata submitted by the user matches the config:
    - adds a warning if a user-provided field is not recognized (it will be ignored)
    - adds a warning if a user provided a value for a field marked `noInput`

    For fields without a value, validation is skipped (e.g. an empty
    column in a submitted metadata file).
    """
    warnings: list[ProcessingAnnotation] = []
    for field_name, value in submitted_metadata.items():
        if null_per_backend(value):
            continue
        if not config.is_existing_field(field_name):
            message = f"Metadata field `{field_name}` is not recognized and will be ignored."
            warnings.append(
                ProcessingAnnotation.from_single(
                    field_name, AnnotationSourceType.METADATA, message
                ),
            )
        elif not config.is_user_input(field_name):
            message = (
                f"Metadata field `{field_name}` may not be provided as input and will be ignored."
            )
            warnings.append(
                ProcessingAnnotation.from_single(
                    field_name, AnnotationSourceType.METADATA, message
                ),
            )
    return warnings


def get_output_metadata(  # noqa: C901
    unprocessed: UnprocessedEntry | UnprocessedAfterNextclade,
    config: Config,
) -> tuple[ProcessedMetadata, list[ProcessingAnnotation], list[ProcessingAnnotation]]:
    errors: list[ProcessingAnnotation] = []
    warnings: list[ProcessingAnnotation] = []
    output_metadata: ProcessedMetadata = {}

    external_services = config._external_services
    context = unprocessed.context

    if not context.is_insdc_ingest_group:
        warnings.extend(_check_submitted_metadata(unprocessed.metadata, config))
        unprocessed.metadata = {
            field: value
            for field, value in unprocessed.metadata.items()
            if not config.is_existing_field(field) or config.is_user_input(field)
        }

    for output_field in config.processing_order:
        spec = config.processing_spec[output_field]
        input_data: InputMetadata = {}
        input_fields: list[str] = []

        is_length_field, length_value = _try_compute_length_field(
            output_field, spec, unprocessed, config
        )
        if is_length_field:
            output_metadata[output_field] = length_value
            continue

        for arg_name, input_path in spec.inputs.items():
            get_from_processed = input_path.startswith(PROCESSED_PREFIX)
            resolved_path = input_path.removeprefix(PROCESSED_PREFIX)

            if get_from_processed:
                input_data[arg_name] = output_metadata.get(resolved_path)  # type: ignore
            elif isinstance(unprocessed, UnprocessedAfterNextclade):
                input_metadata = add_input_metadata(spec, unprocessed, resolved_path, config=config)
                input_data[arg_name] = input_metadata.datum
                errors.extend(input_metadata.errors)
                warnings.extend(input_metadata.warnings)
            else:
                input_data[arg_name] = unprocessed.metadata.get(resolved_path)

            input_fields.append(resolved_path)

        processing_result = _call_processing_function(
            spec=spec,
            output_field=output_field,
            input_data=input_data,
            input_fields=input_fields,
            context=context,
            external_services=external_services,
        )

        output_metadata[output_field] = processing_result.datum
        errors.extend(processing_result.errors)
        warnings.extend(processing_result.warnings)

        if (
            not null_per_backend(processing_result.datum)
            or processing_result.errors
            or context.is_insdc_ingest_group
        ):
            # skip requirement checks when the field has a value, when processing already
            # reported why the value is missing in output (e.g. not in the list of options),
            # or for INSDC ingested data.
            continue

        requirement_errors: list[str] = []
        if spec.required:
            requirement_errors.append(
                build_missing_required_msg(output_field, input_fields, config)
            )

        for condition in spec.required_when:
            if (
                required_when_error := check_required_when_condition(
                    condition, output_field, unprocessed, output_metadata
                )
            ) is not None:
                requirement_errors.append(required_when_error)

        errors.extend(
            ProcessingAnnotation.from_fields(
                spec.inputs.values(),
                [output_field],
                AnnotationSourceType.METADATA,
                message=msg,
            )
            for msg in requirement_errors
        )

    logger.debug(f"Processed {context.accession_version}: {output_metadata}")
    return output_metadata, errors, warnings


def build_missing_required_msg(output_field: str, input_fields: list[str], config: Config):
    message = f"Metadata field `{output_field}` is required."
    user_inputs = [field for field in input_fields if config.is_user_input(field)]
    if any(field != output_field for field in user_inputs):
        message += (
            f" Please provide input metadata field(s): "
            f"{', '.join(f'`{field}`' for field in user_inputs)}"
        )
    return message


def check_required_when_condition(
    condition: str,
    output_field: str,
    unprocessed: UnprocessedEntry | UnprocessedAfterNextclade,
    output_metadata: ProcessedMetadata,
) -> str | None:
    error_message = None
    if condition.startswith(FILES_PREFIX):
        file_category = FileCategory(condition.removeprefix(FILES_PREFIX))
        if unprocessed.files and unprocessed.files.get(file_category):
            error_message = (
                f"Metadata field `{output_field}` is required when "
                f"`{file_category}` files are provided."
            )
    elif condition.startswith(PROCESSED_PREFIX):
        field_name = condition.removeprefix(PROCESSED_PREFIX)
        if not null_per_backend(output_metadata.get(field_name)):
            error_message = (
                f"Metadata field `{output_field}` is required when `{field_name}` exists."
            )
    elif not null_per_backend(unprocessed.metadata.get(condition)):
        error_message = (
            f"Metadata field `{output_field}` is required when `{condition}` is provided."
        )

    return error_message


def alignment_errors_warnings(
    unprocessed: UnprocessedAfterNextclade,
    config: Config,
) -> tuple[list[ProcessingAnnotation], list[ProcessingAnnotation]]:
    errors: list[ProcessingAnnotation] = []
    warnings: list[ProcessingAnnotation] = []
    if not unprocessed.nextcladeMetadata and unprocessed.unalignedNucleotideSequences:
        message = (
            "An unknown internal error occurred while aligning sequences, "
            "please contact the administrator."
        )
        errors.append(
            ProcessingAnnotation.from_single(
                ProcessingAnnotationAlignment,
                AnnotationSourceType.NUCLEOTIDE_SEQUENCE,
                message=message,
            )
        )
        return (errors, warnings)
    aligned_sequences = set()
    for sequence_and_dataset in config.nextclade_sequence_and_datasets:
        name = sequence_and_dataset.name
        if name not in unprocessed.unalignedNucleotideSequences:
            continue
        if unprocessed.nextcladeMetadata and (
            name not in unprocessed.nextcladeMetadata
            or (unprocessed.nextcladeMetadata[name] is None)
        ):
            message = (
                "Nucleotide sequence failed to align"
                if not config.multi_datasets
                else f"Nucleotide sequence for {name} failed to align"
            )
            annotation = ProcessingAnnotation.from_single(
                name, AnnotationSourceType.NUCLEOTIDE_SEQUENCE, message=message
            )
            if config.multi_datasets and config.alignment_requirement == AlignmentRequirement.ANY:
                warnings.append(annotation)
            else:
                errors.append(annotation)
            continue
        aligned_sequences.add(name)

    if (
        not aligned_sequences
        and unprocessed.unalignedNucleotideSequences
        and config.multi_datasets
        and config.alignment_requirement == AlignmentRequirement.ANY
    ):
        errors.append(
            ProcessingAnnotation.from_single(
                ProcessingAnnotationAlignment,
                AnnotationSourceType.NUCLEOTIDE_SEQUENCE,
                message="No sequence aligned.",
            )
        )
    return (errors, warnings)


def unpack_annotations(
    config: Config,
    accession_version: AccessionVersion,
    nextclade_metadata: dict[str, Any] | None,
) -> tuple[dict[SequenceName, NextcladeAnnotation | None] | None, list[ProcessingAnnotation]]:
    """Lift the annotation the EMBL renderer needs out of Nextclade's raw result."""
    if not config.create_embl_file or not nextclade_metadata:
        return None, []
    annotations: dict[SequenceName, NextcladeAnnotation | None] = {}
    errors: list[ProcessingAnnotation] = []
    for sequence_and_dataset in config.nextclade_sequence_and_datasets:
        name = sequence_and_dataset.name
        if name not in nextclade_metadata:
            continue
        annotations[name] = None
        raw = (nextclade_metadata[name] or {}).get("annotation")
        if raw is None:
            continue
        try:
            annotations[name] = NextcladeAnnotation.model_validate(raw)
        except ValidationError as error:
            logger.error(
                "Nextclade annotation for %s sequence %s does not match the expected shape: %s",
                accession_version,
                name,
                error,
            )
            errors.append(
                ProcessingAnnotation.from_single(
                    name,
                    AnnotationSourceType.NUCLEOTIDE_SEQUENCE,
                    _internal_error_message(
                        f"Nextclade's annotation of sequence {name} could not be read, "
                        "so its flatfile has no gene or CDS features."
                    ),
                )
            )
    return annotations, errors


def derived_files_request(
    unprocessed: UnprocessedAfterNextclade, config: Config
) -> DerivedFilesRequest | None:
    """Ask the raw-reads service to derive files, with one upload URL per file it will write."""
    if not (
        config.derived_file_categories
        and config._reference_sequences
        and unprocessed.files
        and unprocessed.files.get(FileCategory.RAW_READS)
    ):
        return None
    categories = [FileCategory(c) for c in config.derived_file_categories]
    try:
        uploads = request_upload(
            unprocessed.context.group_id,
            sum(DERIVED_FILE_COUNTS[c] for c in categories),
            config,
        )
    except Exception:
        logger.exception("Could not request upload URLs for derived files")
        return None
    return DerivedFilesRequest(
        categories=[c.value for c in categories],
        reference=config._reference_sequences,
        submitted={k: v for k, v in unprocessed.unalignedNucleotideSequences.items() if v},
        uploads=[UploadTarget(fileId=u.fileId, url=u.url, headers=u.headers) for u in uploads],
    )


def process_single(
    unprocessed: UnprocessedAfterNextclade,
    config: Config,
) -> SubmissionData:
    """Process a single sequence per config"""
    accession_version = unprocessed.context.accession_version

    # process files first as S3 read URLs have a limited lifetime
    file_errors = []
    file_warnings = []
    files = unprocessed.files
    if unprocessed.files and any(unprocessed.files.values()):
        file_result = config._file_processing_service.process_files(
            unprocessed.files,
            accession_version=accession_version,
            derived_files=derived_files_request(unprocessed, config),
        )
        file_errors, file_warnings = file_result.errors, file_result.warnings
        if file_result.derived_files:
            files = {**unprocessed.files, **file_result.derived_files}
        unprocessed.rawReadsMetrics = file_result.metrics

    iupac_errors = errors_if_non_iupac(unprocessed.unalignedNucleotideSequences)

    max_seq_errors = error_on_excess_sequences(
        len(unprocessed.unalignedNucleotideSequences),
        config,
    )

    alignment_errors, alignment_warnings = alignment_errors_warnings(
        unprocessed,
        config,
    )

    output_metadata, metadata_errors, metadata_warnings = get_output_metadata(unprocessed, config)

    annotations, annotation_errors = unpack_annotations(
        config, accession_version, unprocessed.nextcladeMetadata
    )

    processed_entry = ProcessedEntry(
        accession=accession_from_str(accession_version),
        version=version_from_str(accession_version),
        processingAttemptId=unprocessed.context.processing_attempt_id,
        data=ProcessedData(
            metadata=output_metadata,
            files=files,
            unalignedNucleotideSequences=unprocessed.unalignedNucleotideSequences,
            alignedNucleotideSequences=unprocessed.alignedNucleotideSequences,
            nucleotideInsertions=unprocessed.nucleotideInsertions,
            alignedAminoAcidSequences=unprocessed.alignedAminoAcidSequences,
            aminoAcidInsertions=unprocessed.aminoAcidInsertions,
            sequenceNameToFastaId=unprocessed.sequenceNameToFastaId,
        ),
        errors=list(
            set(
                unprocessed.errors
                + iupac_errors
                + max_seq_errors
                + alignment_errors
                + metadata_errors
                + file_errors
                + annotation_errors
            )
        ),
        warnings=list(
            set(unprocessed.warnings + alignment_warnings + metadata_warnings + file_warnings)
        ),
    )

    return SubmissionData(
        processed_entry=processed_entry,
        annotations=annotations,
        group_id=unprocessed.context.group_id,
    )


def process_single_unaligned(
    unprocessed: UnprocessedEntry,
    config: Config,
) -> SubmissionData:
    """Process a single sequence per config"""
    # process files first as S3 read URLs have a limited lifetime
    file_errors = []
    if unprocessed.files and any(unprocessed.files.values()):
        file_errors = config._file_processing_service.process_files(
            unprocessed.files, accession_version=unprocessed.context.accession_version
        ).errors

    segment_assignment = assign_segment_using_header(
        input_unaligned_sequences=unprocessed.unalignedNucleotideSequences,
        config=config,
    )
    unprocessed.unalignedNucleotideSequences = segment_assignment.unalignedNucleotideSequences
    iupac_errors = errors_if_non_iupac(unprocessed.unalignedNucleotideSequences)

    output_metadata, metadata_errors, metadata_warnings = get_output_metadata(unprocessed, config)

    return processed_entry_no_alignment(
        unprocessed=unprocessed,
        output_metadata=output_metadata,
        errors=list(
            set(iupac_errors + metadata_errors + segment_assignment.alert.errors + file_errors)
        ),
        warnings=list(set(metadata_warnings)),
        sequenceNameToFastaId=segment_assignment.sequenceNameToFastaId,
    )


def processed_entry_with_errors(context: ProcessingContext) -> SubmissionData:
    accession_version = context.accession_version
    return SubmissionData(
        processed_entry=ProcessedEntry(
            accession=accession_from_str(accession_version),
            version=version_from_str(accession_version),
            processingAttemptId=context.processing_attempt_id,
            data=ProcessedData(
                metadata=dict[str, ProcessedMetadataValue](),
                files=None,
                unalignedNucleotideSequences=defaultdict(dict[str, Any]),
                alignedNucleotideSequences=defaultdict(dict[str, Any]),
                nucleotideInsertions=defaultdict(dict[str, Any]),
                alignedAminoAcidSequences=defaultdict(dict[str, Any]),
                aminoAcidInsertions=defaultdict(dict[str, Any]),
                sequenceNameToFastaId=defaultdict(str),
            ),
            errors=[
                ProcessingAnnotation.from_single(
                    "unknown",
                    AnnotationSourceType.METADATA,
                    message=(
                        f"Failed to process submission with id: {accession_version} - please "
                        "review your submission or reach out to an administrator if "
                        "this error persists."
                    ),
                ),
            ],
            warnings=[],
        ),
        group_id=context.group_id,
    )


def process_all(
    unprocessed: Sequence[UnprocessedEntry], dataset_dir: str, config: Config
) -> Sequence[SubmissionData]:
    processed_results = []
    logger.debug(f"Processing {len(unprocessed)} unprocessed sequences")
    if config.alignment_requirement != AlignmentRequirement.NONE:
        nextclade_results = enrich_with_nextclade(unprocessed, dataset_dir, config)
        for result in nextclade_results.values():
            try:
                processed_single = process_single(result, config)
            except Exception as e:
                logger.error(
                    f"Processing failed for {result.context.accession_version} with error: {e}"
                )
                processed_single = processed_entry_with_errors(result.context)
            processed_results.append(processed_single)
    else:
        for entry in unprocessed:
            try:
                processed_single = process_single_unaligned(entry, config)
            except Exception as e:
                logger.error(
                    f"Processing failed for {entry.context.accession_version} with error: {e}"
                )
                processed_single = processed_entry_with_errors(entry.context)
            processed_results.append(processed_single)

    return processed_results


def upload_flatfiles(processed: Sequence[SubmissionData], config: Config) -> None:
    for submission_data in processed:
        accession = submission_data.processed_entry.accession
        version = submission_data.processed_entry.version
        try:
            file_content = create_flatfile(config, submission_data)
            if not file_content:
                continue
            file_name = f"{accession}.{version}.embl"
            upload_info = request_upload(submission_data.group_id, 1, config)[0]
            file_id = upload_info.fileId
            upload_embl_file_to_presigned_url(file_content, upload_info.url, upload_info.headers)
            processed_files = submission_data.processed_entry.data.files or {}
            processed_files.setdefault(FileCategory.ANNOTATIONS, []).append(
                FileIdAndNameAndReadUrl(fileId=file_id, name=file_name)
            )
            submission_data.processed_entry.data.files = processed_files
        except Exception as e:
            logger.error(
                "Error creating or uploading EMBL file for %s.%s: %s", accession, version, e
            )
            submission_data.processed_entry.errors.append(
                ProcessingAnnotation(
                    unprocessedFields=[
                        AnnotationSource(name="embl_upload", type=AnnotationSourceType.METADATA)
                    ],
                    processedFields=[
                        AnnotationSource(name="embl_upload", type=AnnotationSourceType.METADATA)
                    ],
                    message="Failed to create or upload EMBL file. "
                    "Please contact your administrator.",
                )
            )


def load_reference_sequences(dataset_dir: str, config: Config) -> dict[str, str]:
    """Reference sequence of each Nextclade dataset, keyed by sequence name."""
    references = {}
    for dataset in config.nextclade_sequence_and_datasets:
        path = Path(dataset_dir) / dataset.name / "reference.fasta"
        with path.open(encoding="utf-8") as f:
            references[dataset.name] = "".join(
                line.strip() for line in f if not line.startswith(">")
            )
    logger.info("Loaded reference sequences for derived files: %s", list(references))
    return references


def run(config: Config) -> None:  # noqa: C901
    with TemporaryDirectory(delete=not config.keep_tmp_dir) as dataset_dir:
        if config.alignment_requirement != AlignmentRequirement.NONE:
            download_nextclade_dataset(dataset_dir, config)
            if config.derived_file_categories:
                config._reference_sequences = load_reference_sequences(dataset_dir, config)
        if (
            config.segment_classification_method == SegmentClassificationMethod.MINIMIZER
            or config.require_nextclade_sort_match
        ):
            download_minimizer(config, dataset_dir + "/minimizer/minimizer.json")
        if config.segment_classification_method == SegmentClassificationMethod.DIAMOND:
            if not config.diamond_dmnd_url:
                msg = "Diamond database URL must be provided for diamond segment classification"
                raise ValueError(msg)
            download_diamond_db(config, dataset_dir + "/diamond/diamond.dmnd")

        total_processed = 0
        etag = None
        last_force_refresh = time.time()
        while True:
            logger.debug("Fetching unprocessed sequences")
            # Reset etag every hour just in case
            if last_force_refresh + 3600 < time.time():
                etag = None
                last_force_refresh = time.time()
            etag, unprocessed = fetch_unprocessed_sequences(etag, config)
            if not unprocessed:
                # sleep 1 sec and try again
                logger.debug("No unprocessed sequences found. Sleeping for 1 second.")
                time.sleep(1)
                continue
            # Don't use etag if we just got data
            # preprocessing only asks for 100 sequences to process at a time, so there might be more
            etag = None
            try:
                processed = process_all(unprocessed, dataset_dir, config)
            except Exception as e:
                logger.exception(
                    f"Processing failed. Traceback : {e}. Unprocessed data: {unprocessed}"
                )
                continue

            if config.create_embl_file:
                upload_flatfiles(processed, config)

            try:
                processed_entries = [
                    submission_data.processed_entry for submission_data in processed
                ]
                submit_processed_sequences(processed_entries, dataset_dir, config)
            except RuntimeError as e:
                logger.exception("Submitting processed data failed. Traceback : %s", e)
                continue
            total_processed += len(processed)
            logger.info("Processed %s sequences", len(processed))
