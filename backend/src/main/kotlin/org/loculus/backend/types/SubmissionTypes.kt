package org.loculus.backend.types

import com.fasterxml.jackson.annotation.JsonInclude
import com.fasterxml.jackson.annotation.JsonProperty
import com.fasterxml.jackson.annotation.JsonValue
import com.fasterxml.jackson.core.JsonParser
import com.fasterxml.jackson.databind.DeserializationContext
import com.fasterxml.jackson.databind.JsonDeserializer
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.annotation.JsonDeserialize
import io.swagger.v3.oas.annotations.media.Schema
import org.loculus.backend.errors.UnprocessableEntityException
import org.loculus.backend.model.FastaId
import org.loculus.backend.model.SubmissionId
import org.loculus.backend.service.files.FileId
import org.loculus.backend.utils.Accession
import org.loculus.backend.utils.Version
import org.springframework.core.convert.converter.Converter
import org.springframework.stereotype.Component
import java.util.UUID

data class Accessions(val accessions: List<Accession>)

interface AccessionVersionInterface {
    val accession: Accession
    val version: Version

    fun displayAccessionVersion() = "$accession.$version"
}

data class AccessionVersion(override val accession: Accession, override val version: Version) :
    AccessionVersionInterface {
    companion object {
        fun fromString(value: String): AccessionVersion {
            val accession = value.substringBeforeLast('.', missingDelimiterValue = "")
            val versionString = value.substringAfterLast('.', missingDelimiterValue = "")

            if (accession.isEmpty() || versionString.isEmpty() || '.' in accession) {
                throw UnprocessableEntityException(
                    "Invalid accession version format '$value', expected 'accession.version'",
                )
            }

            val version = versionString.toLongOrNull()
                ?: throw UnprocessableEntityException(
                    "Invalid version in accession version '$value', expected a number",
                )
            if (version < 1) {
                throw UnprocessableEntityException(
                    "Invalid version in accession version '$value', version must be at least 1",
                )
            }

            return AccessionVersion(accession, version)
        }
    }
}

/**
 * An accession that may or may not be pinned to a specific version.
 * A null [version] means "the latest version of [accession]".
 * The string form is either "accession" or "accession.version", which [parse] splits.
 */
data class AccessionWithOptionalVersion(val accession: Accession, val version: Version?) {
    fun display(): String = version?.let { "$accession.$it" } ?: accession

    companion object {
        fun parse(value: String): AccessionWithOptionalVersion = if ('.' in value) {
            val accessionVersion = AccessionVersion.fromString(value)
            AccessionWithOptionalVersion(accessionVersion.accession, accessionVersion.version)
        } else {
            AccessionWithOptionalVersion(value, null)
        }
    }
}

data class SubmissionIdMapping(
    override val accession: Accession,
    override val version: Version,
    val submissionId: String,
) : AccessionVersionInterface

fun <T : AccessionVersionInterface> List<T>.toPairs() = map { Pair(it.accession, it.version) }

enum class DeleteSequenceScope {
    ALL,
    PROCESSED_WITH_ERRORS,
    PROCESSED_WITH_WARNINGS,
}

const val ACCESSION_VERSIONS_FILTER_DESCRIPTION =
    "A List of accession versions that the operation will be restricted to. " +
        "Omit or set to null to consider all sequences."

data class AccessionVersionsFilterWithDeletionScope(
    @Schema(
        description = ACCESSION_VERSIONS_FILTER_DESCRIPTION,
    )
    val accessionVersionsFilter: List<AccessionVersion>? = null,
    val groupIdsFilter: List<Int>? = null,
    @Schema(
        description = "Scope for deletion. If scope is set to 'ALL', all sequences are deleted. " +
            "If scope is set to 'PROCESSED_WITH_ERRORS', only processed sequences with errors are deleted. " +
            "If scope is set to 'PROCESSED_WITH_WARNINGS', only processed sequences in `AWAITING_APPROVAL` " +
            "with warnings are deleted.",
    )
    val scope: DeleteSequenceScope,
)

data class AccessionsToRevokeWithComment(
    @Schema(
        description = "List of accessions to revoke.",
    )
    val accessions: List<Accession>,
    @Schema(
        description = "Reason for revocation or other details",
    )
    val versionComment: String? = null,
)

enum class ApproveDataScope {
    ALL,
    WITHOUT_WARNINGS,
}

data class AccessionVersionsFilterWithApprovalScope(
    @Schema(
        description = ACCESSION_VERSIONS_FILTER_DESCRIPTION,
    )
    val accessionVersionsFilter: List<AccessionVersion>? = null,
    val groupIdsFilter: List<Int>? = null,
    val submitterNamesFilter: List<String>? = null,
    @Schema(
        description = "Scope for approval. If scope is set to 'ALL', all sequences are approved. " +
            "If scope is set to 'WITHOUT_WARNINGS', only sequences without warnings are approved.",
    )
    val scope: ApproveDataScope,
)

data class SubmittedProcessedData(
    override val accession: Accession,
    override val version: Version,
    @Schema(description = "The id returned by extract-unprocessed-data when this accession version was claimed")
    val processingAttemptId: UUID,
    val data: ProcessedData<GeneticSequence>,
    @Schema(description = "The processing failed due to these errors.")
    val errors: List<PreprocessingAnnotation>? = null,
    @Schema(
        description =
        "Issues where data is not necessarily wrong, but the submitter might want to look into those warnings.",
    )
    val warnings: List<PreprocessingAnnotation>? = null,
) : AccessionVersionInterface {
    fun processingResult(): ProcessingResult {
        if (errors.orEmpty().isNotEmpty()) {
            return ProcessingResult.HAS_ERRORS
        } else if (warnings.orEmpty().isNotEmpty()) {
            return ProcessingResult.HAS_WARNINGS
        } else {
            return ProcessingResult.NO_ISSUES
        }
    }
}

data class SequenceEntryVersionToEdit(
    override val accession: Accession,
    override val version: Version,
    val status: Status,
    val groupId: Int,
    val processedData: ProcessedData<GeneticSequence>,
    val submittedData: SubmittedData<GeneticSequence>,
    @Schema(description = "The preprocessing will be considered failed if this is not empty")
    val errors: List<PreprocessingAnnotation>? = null,
    @Schema(
        description =
        "Issues where data is not necessarily wrong, but the user might want to look into those warnings.",
    )
    val warnings: List<PreprocessingAnnotation>? = null,
    val submissionId: String,
) : AccessionVersionInterface

typealias SegmentName = String
typealias GeneName = String
typealias GeneticSequence = String
typealias MetadataMap = Map<String, JsonNode>

data class ProcessedData<SequenceType>(
    @Schema(
        example = """{"date": "2020-01-01", "country": "Germany", "age": 42, "qc": 0.95}""",
        description = "Key value pairs of metadata, correctly typed",
    )
    val metadata: MetadataMap,
    @Schema(
        example = """{"segment1": "ACTG", "segment2": "GTCA"}""",
        description = "The key is the segment name, the value is the nucleotide sequence",
    )
    val unalignedNucleotideSequences: Map<SegmentName, SequenceType?>,
    @Schema(
        example = """{"segment1": "ACTG", "segment2": "GTCA"}""",
        description = "The key is the segment name, the value is the aligned nucleotide sequence",
    )
    val alignedNucleotideSequences: Map<SegmentName, SequenceType?>,
    @Schema(
        example = """{"segment1": ["123:GTCA", "345:AAAA"], "segment2": ["123:GTCA", "345:AAAA"]}""",
        description = "The key is the segment name, the value is a list of nucleotide insertions",
    )
    val nucleotideInsertions: Map<SegmentName, List<Insertion>>,
    @Schema(
        example = """{"gene1": "NRNR", "gene2": "NRNR"}""",
        description = "The key is the gene name, the value is the amino acid sequence",
    )
    val alignedAminoAcidSequences: Map<GeneName, SequenceType?>,
    @Schema(
        example = """{"gene1": ["123:RRN", "345:NNN"], "gene2": ["123:NNR", "345:RN"]}""",
        description = "The key is the gene name, the value is a list of amino acid insertions",
    )
    val aminoAcidInsertions: Map<GeneName, List<Insertion>>,
    @Schema(
        example = """{"segment1": "fastaHeader1", "segment2": "fastaHeader2"}""",
        description = "The key is the segment name, the value is the fastaHeader of the originally submitted data",
    )
    val sequenceNameToFastaId: Map<SegmentName, String> = emptyMap(),
    @Schema(
        example = """{"rawReads": [{"fileId": "s0m3-uUiDd", "name": "data.fastaq"}], "sequenceLogs": []}""",
        description = "The key is the file category name, the value is a list of files, with ID and name.",
    )
    val files: FileCategoryFilesMap?,
)

data class ReleasedData(
    @Schema(
        example = """{"date": "2020-01-01", "country": "Germany", "age": 42, "qc": 0.95}""",
        description = "Key value pairs of metadata, correctly typed",
    )
    val metadata: MetadataMap,
    @Schema(
        example = """{"segment1": "ACTG", "segment2": "GTCA"}""",
        description = "The key is the segment name, the value is the nucleotide sequence",
    )
    val unalignedNucleotideSequences: Map<SegmentName, GeneticSequence?>,
    @Schema(
        example = """{"segment1": "ACTG", "segment2": "GTCA"}""",
        description = "The key is the segment name, the value is the aligned nucleotide sequence",
    )
    val alignedNucleotideSequences: Map<SegmentName, GeneticSequence?>,
    @Schema(
        example = """{"segment1": ["123:GTCA", "345:AAAA"], "segment2": ["123:GTCA", "345:AAAA"]}""",
        description = "The key is the segment name, the value is a list of nucleotide insertions",
    )
    val nucleotideInsertions: Map<SegmentName, List<Insertion>>,
    @Schema(
        example = """{"gene1": "NRNR", "gene2": "NRNR"}""",
        description = "The key is the gene name, the value is the amino acid sequence",
    )
    val alignedAminoAcidSequences: Map<GeneName, GeneticSequence?>,
    @Schema(
        example = """{"gene1": ["123:RRN", "345:NNN"], "gene2": ["123:NNR", "345:RN"]}""",
        description = "The key is the gene name, the value is a list of amino acid insertions",
    )
    val aminoAcidInsertions: Map<GeneName, List<Insertion>>,
)

data class EnaSubmissionCandidates(
    @Schema(description = "Total number of candidates, not affected by pagination")
    val totalCount: Long,
    @Schema(
        description = "The key is the accession version. " +
            "Can be sent as is to the /submit endpoint of the ena-deposition pod.",
    )
    val entries: Map<String, EnaSubmissionEntry>,
)

data class EnaSubmissionEntry(
    val organism: String,
    val metadata: MetadataMap,
    val unalignedNucleotideSequences: Map<SegmentName, GeneticSequence?>,
    @Schema(
        description = "Whether the submitter filled in ENA external metadata fields, e.g. a bioproject accession. " +
            "This might be a user error and should be reviewed before depositing the entry.",
    )
    val hasSubmitterProvidedEnaMetadata: Boolean,
)

data class ExternalSubmittedData(
    val accession: Accession,
    @Schema(
        description = "If set, the external metadata only applies to this accession version. " +
            "If omitted, the external metadata applies to all versions of the accession " +
            "(including future revisions). Version-scoped external metadata takes precedence " +
            "over accession-scoped external metadata.",
        nullable = true,
    )
    val version: Version? = null,
    val externalMetadata: MetadataMap,
) {
    fun displayAccessionOrAccessionVersion() = if (version == null) accession else "$accession.$version"

    fun toAccessionVersionOrNull() = version?.let { AccessionVersion(accession, it) }
}

@JsonDeserialize(using = InsertionDeserializer::class)
data class Insertion(
    @Schema(example = "123", description = "Position in the sequence where the insertion starts")
    val position: Int,
    @Schema(example = "GTCA", description = "Inserted sequence")
    val sequence: String,
) {
    companion object {
        fun fromString(insertionString: String): Insertion {
            val parts = insertionString.split(":")
            if (parts.size != 2) {
                throw IllegalArgumentException("Invalid insertion string: $insertionString")
            }
            return Insertion(parts[0].toInt(), parts[1])
        }
    }

    @JsonValue
    override fun toString(): String = "$position:$sequence"
}

class InsertionDeserializer : JsonDeserializer<Insertion>() {
    override fun deserialize(p: JsonParser, ctxt: DeserializationContext): Insertion =
        Insertion.fromString(p.valueAsString)
}

data class PreprocessingAnnotation(
    val unprocessedFields: List<PreprocessingAnnotationSource>,
    val processedFields: List<PreprocessingAnnotationSource>,
    @Schema(description = "A descriptive message that helps the submitter to fix the issue") val message: String,
)

data class PreprocessingAnnotationSource(
    val type: PreprocessingAnnotationSourceType,
    @Schema(description = "Field or sequence segment name") val name: String,
)

enum class PreprocessingAnnotationSourceType {
    Metadata,
    NucleotideSequence,
    File,
}

data class GetSequenceResponse(
    val sequenceEntries: List<SequenceEntryStatus>,
    val statusCounts: Map<Status, Int>,
    val processingResultCounts: Map<ProcessingResult, Int>,
)

data class SequenceEntryStatus(
    override val accession: Accession,
    override val version: Version,
    val status: Status,
    val processingResult: ProcessingResult?,
    val groupId: Int,
    val submitter: String,
    val isRevocation: Boolean = false,
    val submissionId: String,
    val dataUseTerms: DataUseTerms,
    @get:JsonInclude(JsonInclude.Include.NON_NULL)
    val reviewData: SequenceReviewData? = null,
) : AccessionVersionInterface

data class SequenceReviewData(
    val metadata: MetadataMap,
    val errors: List<PreprocessingAnnotation>?,
    val warnings: List<PreprocessingAnnotation>?,
    val files: FileCategoryFilesMap?,
    val revision: RevisionReviewData?,
)

data class RevisionReviewData(
    val previousVersion: Version?,
    // Null when no processed baseline is available.
    val previousMetadata: MetadataMap?,
    val nucleotideChanges: Map<SegmentName, NucleotideSequenceReview>,
)

data class NucleotideSequenceReview(val changed: Boolean, val previousLength: Int?, val currentLength: Int?)

data class EditedSequenceEntryData(
    @Schema(example = "LOC_000S01D") override val accession: Accession,
    @Schema(example = "1") override val version: Version,
    val data: SubmittedData<GeneticSequence>,
) : AccessionVersionInterface

data class UnprocessedData(
    @Schema(example = "LOC_000S01D") override val accession: Accession,
    @Schema(example = "1") override val version: Version,
    @Schema(description = "Identifies this claim. Processing results must be submitted with the same id.")
    val processingAttemptId: UUID,
    @Schema(example = "1720305313", description = "Unix timestamp in seconds until which this claim is held")
    val leaseUntil: Long,
    val data: SubmittedContentWithFileUrls<GeneticSequence>,
    @Schema(description = "The submission id that was used in the upload to link metadata and sequences")
    val submissionId: String,
    @Schema(description = "The username of the submitter")
    val submitter: String,
    @Schema(example = "42", description = "The id of the group that this sequence entry was submitted by")
    val groupId: Int,
    @Schema(example = "1720304713", description = "Unix timestamp in seconds")
    val submittedAt: Long,
) : AccessionVersionInterface

data class SubmittedContentInternal<SequenceType, FilesType>(
    @Schema(
        example = "{\"date\": \"2020-01-01\", \"country\": \"Germany\"}",
        description = "Key value pairs of metadata, as submitted in the metadata file",
    )
    val metadata: Map<String, String>,
    @Schema(
        example = "{\"segment1\": \"ACTG\", \"segment2\": \"GTCA\"}",
        description = "The key is the fastaID, the value is the nucleotide sequence",
    )
    val unalignedNucleotideSequences: Map<FastaId, SequenceType?>,
    @Schema(
        example = """{"rawReads": [{"fileId": "f1le-uuId-asdf", "name": "myfile.fastaq"]}""",
        description = "A map from file categories, to lists of files. The files can also have URLs.",
    )
    val files: Map<String, List<FilesType>>? = null,
)

typealias SubmittedData<SequenceType> = SubmittedContentInternal<SequenceType, FileIdAndName>
typealias SubmittedContentWithFileUrls<SequenceType> =
    SubmittedContentInternal<SequenceType, FileIdAndNameAndReadUrl>

data class AccessionVersionSubmittedMetadata(
    override val accession: Accession,
    override val version: Version,
    val submitter: String,
    val isRevocation: Boolean,
    val submittedMetadata: Map<String, String?>?,
) : AccessionVersionInterface

data class GetSubmittedDataRequest(
    @Schema(
        description = "The group ID to download data for.",
    )
    val groupId: Int,
    @Schema(
        description = "Required, non-empty list of accession versions to download. Exactly these versions " +
            "are returned (if they belong to the group, are released and are not revocations), " +
            "even if a newer version exists.",
    )
    val accessionVersionsFilter: List<AccessionVersion>,
)

data class SubmittedDataDownloadEntry(
    override val accession: Accession,
    override val version: Version,
    val submissionId: String,
    val submittedData: SubmittedData<GeneticSequence>,
) : AccessionVersionInterface

enum class Status {
    @JsonProperty("RECEIVED")
    RECEIVED,

    @JsonProperty("IN_PROCESSING")
    IN_PROCESSING,

    @JsonProperty("PROCESSED")
    PROCESSED,

    @JsonProperty("APPROVED_FOR_RELEASE")
    APPROVED_FOR_RELEASE,
    ;

    companion object {
        private val stringToEnumMap: Map<String, Status> = entries.associateBy { it.name }

        fun fromString(statusString: String): Status = stringToEnumMap[statusString]
            ?: throw IllegalArgumentException("Unknown status: $statusString")
    }
}

enum class ProcessingResult {
    /** The sequence has no warnings or errors */
    @JsonProperty("NO_ISSUES")
    NO_ISSUES,

    /** The sequence has warnings but no errors */
    @JsonProperty("HAS_WARNINGS")
    HAS_WARNINGS,

    /** The sequence has errors (and optionally warnings too) */
    @JsonProperty("HAS_ERRORS")
    HAS_ERRORS,
    ;

    companion object {
        private val stringToEnumMap: Map<String, ProcessingResult> = ProcessingResult.entries.associateBy { it.name }

        fun fromString(processingResultString: String?): ProcessingResult? {
            if (processingResultString == null) {
                return null
            }
            return stringToEnumMap[processingResultString]
                ?: throw IllegalArgumentException("Unknown status: $processingResultString")
        }
    }
}

enum class PreprocessingStatus {
    UNPROCESSED,
    IN_PROCESSING,
    PROCESSED,
}

enum class VersionStatus {
    REVOKED, // This is not the highest version of the sequence entry, and a higher version is a revocation
    REVISED, // This is not the highest version of the sequence entry, and no higher version is a revocation
    LATEST_VERSION, // This is the highest version of the sequence entry
}

enum class CompressionFormat(val compressionName: String) {
    ZSTD("zstd"),
}

@Component
class CompressionFormatConverter : Converter<String, CompressionFormat> {
    override fun convert(source: String): CompressionFormat = CompressionFormat.entries.firstOrNull {
        it.compressionName.equals(source, ignoreCase = true)
    }
        ?: throw IllegalArgumentException("Unknown compression: $source")
}

typealias SubmissionIdFilesMap = Map<SubmissionId, FileCategoryFilesMap>

fun SubmissionIdFilesMap.getAllFileIds(): Set<FileId> = this.values.flatMap {
    it.fileIds
}.toSet()

/**
 * A file category like 'rawReads' or 'logs'.
 */
typealias FileCategory = String

/**
 * Stores a list of file IDs and file names for each file category.
 * These are the files that were submitted for the given category.
 */
typealias FileCategoryFilesMap = Map<FileCategory, List<FileIdAndName>>

val FileCategoryFilesMap.categories: Set<FileCategory>
    get() = this.keys

/** All file IDs used in the map. */
val FileCategoryFilesMap.fileIds: Set<FileId>
    get() = this.values.flatMap { it.map { it.fileId } }.toSet()

fun FileCategoryFilesMap.getFileId(fileCategory: FileCategory, fileName: String): FileId? =
    this[fileCategory]?.find { fileIdAndName -> fileIdAndName.name == fileName }?.fileId

fun FileCategoryFilesMap.getDuplicateFileNames(category: FileCategory): Set<String> {
    val nameCounts = this[category]!!
        .groupingBy { it.name }
        .eachCount()

    return nameCounts.filterValues { it > 1 }.keys
}

/**
 * File IDs used more than once within [category].
 *
 * Consumers key their local copy by file ID, so duplicate entries collapse onto one downloaded
 * file - for paired-end reads that still passes validation and would archive one mate twice.
 */
fun FileCategoryFilesMap.getDuplicateFileIds(category: FileCategory): Set<FileId> {
    val idCounts = this[category]!!
        .groupingBy { it.fileId }
        .eachCount()

    return idCounts.filterValues { it > 1 }.keys
}
