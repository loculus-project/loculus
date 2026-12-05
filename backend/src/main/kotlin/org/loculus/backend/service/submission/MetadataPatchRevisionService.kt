package org.loculus.backend.service.submission

import mu.KotlinLogging
import org.apache.commons.csv.CSVException
import org.apache.commons.csv.CSVFormat
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.core.max
import org.jetbrains.exposed.v1.jdbc.batchInsert
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.select
import org.loculus.backend.auth.AuthenticatedUser
import org.loculus.backend.config.BackendConfig
import org.loculus.backend.errors.UnprocessableEntityException
import org.loculus.backend.log.AuditLogger
import org.loculus.backend.model.ACCESSION_HEADER
import org.loculus.backend.model.FASTA_IDS_HEADER
import org.loculus.backend.model.FILES_HEADER_PREFIX
import org.loculus.backend.model.METADATA_ID_HEADER
import org.loculus.backend.model.METADATA_ID_HEADER_ALTERNATE_FOR_BACKCOMPAT
import org.loculus.backend.service.submission.dbtables.CurrentProcessingPipelineTable
import org.loculus.backend.service.submission.dbtables.PreprocessingQueueVersionsTable
import org.loculus.backend.types.AccessionVersion
import org.loculus.backend.types.Organism
import org.loculus.backend.types.PreprocessingStatus.UNPROCESSED
import org.loculus.backend.types.Status
import org.loculus.backend.types.SubmissionIdMapping
import org.loculus.backend.types.SubmittedData
import org.loculus.backend.types.toPairs
import org.loculus.backend.utils.Accession
import org.loculus.backend.utils.DateProvider
import org.loculus.backend.utils.Version
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.io.InputStream
import java.io.InputStreamReader

private val log = KotlinLogging.logger { }

/** Optional column of a metadata patch: the version whose submitted data the revision starts from. */
const val PATCH_BASE_VERSION_HEADER = "version"

/** A patch cell with this value sets the field to empty. An empty cell leaves the field unchanged. */
const val PATCH_CLEAR_VALUE = "<clear>"

/** Not carried over from the base version: a new revision gets a new comment or none. */
const val VERSION_COMMENT_FIELD = "versionComment"

/**
 * One row of a metadata patch.
 *
 * [changes] maps a metadata field to its new value; an empty string clears the field.
 * Fields not in [changes] keep the base version's value.
 */
data class MetadataPatch(val accession: Accession, val baseVersion: Version?, val changes: Map<String, String>)

fun parseMetadataPatchTsv(inputStream: InputStream): List<MetadataPatch> {
    val parser = try {
        CSVFormat.TDF.builder().setHeader().setSkipHeaderRecord(true).get().parse(InputStreamReader(inputStream))
    } catch (e: CSVException) {
        throw UnprocessableEntityException("The metadata patch is not a valid TSV file: ${e.message}")
    }

    val headers = parser.headerNames
    if (!headers.contains(ACCESSION_HEADER)) {
        throw UnprocessableEntityException("The metadata patch must have an '$ACCESSION_HEADER' column.")
    }
    val unsupported = headers.filter {
        it in listOf(METADATA_ID_HEADER, METADATA_ID_HEADER_ALTERNATE_FOR_BACKCOMPAT, FASTA_IDS_HEADER) ||
            it.startsWith(FILES_HEADER_PREFIX)
    }
    if (unsupported.isNotEmpty()) {
        throw UnprocessableEntityException(
            "A metadata patch cannot change ${unsupported.joinToString(", ") { "'$it'" }}: " +
                "it keeps the submission id, sequences and files of the base version. Use a full revision instead.",
        )
    }
    val fieldHeaders = headers.filter { it != ACCESSION_HEADER && it != PATCH_BASE_VERSION_HEADER }
    if (fieldHeaders.isEmpty()) {
        throw UnprocessableEntityException("The metadata patch has no metadata columns to change.")
    }

    val patches = try {
        parser.mapIndexed { index, record ->
            val rowNumber = index + 1
            val accession = record[ACCESSION_HEADER]?.trim().orEmpty()
            if (accession.isEmpty()) {
                throw UnprocessableEntityException("Row $rowNumber of the metadata patch has no accession.")
            }
            val baseVersion = if (headers.contains(PATCH_BASE_VERSION_HEADER)) {
                val cell = record[PATCH_BASE_VERSION_HEADER]?.trim().orEmpty()
                if (cell.isEmpty()) {
                    null
                } else {
                    cell.toLongOrNull() ?: throw UnprocessableEntityException(
                        "Row $rowNumber ($accession): '$PATCH_BASE_VERSION_HEADER' must be a number, got '$cell'.",
                    )
                }
            } else {
                null
            }
            val changes = fieldHeaders.mapNotNull { field ->
                when (val cell = record[field].orEmpty()) {
                    "" -> null
                    PATCH_CLEAR_VALUE -> field to ""
                    else -> field to cell
                }
            }.toMap()
            if (changes.isEmpty()) {
                throw UnprocessableEntityException(
                    "Row $rowNumber ($accession) of the metadata patch changes nothing. " +
                        "Leave out rows without changes, or write '$PATCH_CLEAR_VALUE' to clear a field.",
                )
            }
            MetadataPatch(accession, baseVersion, changes)
        }
    } catch (e: IllegalStateException) {
        throw UnprocessableEntityException("The metadata patch is not a valid TSV file: ${e.message}")
    } catch (e: IllegalArgumentException) {
        throw UnprocessableEntityException("The metadata patch is not a valid TSV file: ${e.message}")
    }

    if (patches.isEmpty()) {
        throw UnprocessableEntityException("The metadata patch has no rows.")
    }
    val duplicates = patches.groupingBy { it.accession }.eachCount().filter { it.value > 1 }.keys
    if (duplicates.isNotEmpty()) {
        throw UnprocessableEntityException(
            "The metadata patch lists these accessions more than once: ${duplicates.joinToString(", ")}",
        )
    }
    return patches
}

/**
 * Creates a new version of each patched accession from a base version's submitted data:
 * sequences, files, submission id and every field not in the patch are copied unchanged.
 */
@Service
@Transactional
class MetadataPatchRevisionService(
    private val accessionPreconditionValidator: AccessionPreconditionValidator,
    private val backendConfig: BackendConfig,
    private val dateProvider: DateProvider,
    private val auditLogger: AuditLogger,
) {
    fun revise(
        organism: Organism,
        authenticatedUser: AuthenticatedUser,
        patches: List<MetadataPatch>,
    ): List<SubmissionIdMapping> {
        val accessions = patches.map { it.accession }
        log.info { "Patch revision of ${accessions.size} sequence entries" }

        accessionPreconditionValidator.validate {
            thatAccessionsExist(accessions)
                .andThatUserIsAllowedToEditSequenceEntries(authenticatedUser)
                .andThatSequenceEntriesAreInStates(listOf(Status.APPROVED_FOR_RELEASE))
                .andThatLatestVersionsAreNotRevocations()
                .andThatOrganismIs(organism)
        }

        val latestVersions = SequenceEntriesTable
            .select(SequenceEntriesTable.accessionColumn, SequenceEntriesTable.versionColumn.max())
            .where { SequenceEntriesTable.accessionColumn inList accessions }
            .groupBy(SequenceEntriesTable.accessionColumn)
            .associate { it[SequenceEntriesTable.accessionColumn] to it[SequenceEntriesTable.versionColumn.max()]!! }

        val baseVersions = patches.map { patch ->
            val latest = latestVersions.getValue(patch.accession)
            val base = patch.baseVersion ?: latest
            if (base < 1 || base > latest) {
                throw UnprocessableEntityException(
                    "Base version ${patch.accession}.$base does not exist; the latest version is $latest.",
                )
            }
            AccessionVersion(patch.accession, base)
        }

        val baseRows = SequenceEntriesTable
            .select(
                SequenceEntriesTable.accessionColumn,
                SequenceEntriesTable.versionColumn,
                SequenceEntriesTable.submissionIdColumn,
                SequenceEntriesTable.groupIdColumn,
                SequenceEntriesTable.isRevocationColumn,
                SequenceEntriesTable.submittedDataColumn,
            )
            .where {
                Pair(SequenceEntriesTable.accessionColumn, SequenceEntriesTable.versionColumn) inList
                    baseVersions.toPairs()
            }
            .associateBy { it[SequenceEntriesTable.accessionColumn] }

        val revocationBases = baseRows.values.filter { it[SequenceEntriesTable.isRevocationColumn] }
        if (revocationBases.isNotEmpty()) {
            throw UnprocessableEntityException(
                "These base versions are revocations and have no data to patch: " +
                    revocationBases.joinToString(", ") {
                        "${it[SequenceEntriesTable.accessionColumn]}.${it[SequenceEntriesTable.versionColumn]}"
                    },
            )
        }

        validateFieldNames(organism, patches, baseRows.values.map { it[SequenceEntriesTable.submittedDataColumn] })

        val now = dateProvider.getCurrentDateTime()
        val newEntries = patches.map { patch ->
            val base = baseRows.getValue(patch.accession)
            val baseData = base[SequenceEntriesTable.submittedDataColumn]
                ?: throw IllegalStateException("${patch.accession} has no submitted data")
            NewEntry(
                accession = patch.accession,
                version = latestVersions.getValue(patch.accession) + 1,
                submissionId = base[SequenceEntriesTable.submissionIdColumn],
                groupId = base[SequenceEntriesTable.groupIdColumn],
                submittedData = baseData.copy(metadata = applyPatch(baseData.metadata, patch.changes)),
            )
        }

        // Not batchInsert: Exposed rejects batches that leave the nullable-in-DB approver column unset.
        newEntries.forEach {
            SequenceEntriesTable.insert { row ->
                row[accessionColumn] = it.accession
                row[versionColumn] = it.version
                row[organismColumn] = organism.name
                row[submissionIdColumn] = it.submissionId
                row[submitterColumn] = authenticatedUser.username
                row[groupIdColumn] = it.groupId
                row[submittedAtTimestampColumn] = now
                row[submittedDataColumn] = it.submittedData
                row[archiveOfSubmittedDataColumn] = it.submittedData
            }
        }

        enqueueForPreprocessing(organism, newEntries)

        auditLogger.log(
            username = authenticatedUser.username,
            description = "Revised ${newEntries.size} sequences by metadata patch: " +
                newEntries.joinToString { "${it.accession}.${it.version}" },
        )

        return newEntries.map { SubmissionIdMapping(it.accession, it.version, it.submissionId) }
    }

    private fun validateFieldNames(
        organism: Organism,
        patches: List<MetadataPatch>,
        baseData: List<SubmittedData<CompressedSequence>?>,
    ) {
        val knownFields = baseData.flatMap { it?.metadata?.keys.orEmpty() }.toSet() +
            backendConfig.getInstanceConfig(organism).schema.metadata.map { it.name } +
            VERSION_COMMENT_FIELD
        val unknownFields = patches.flatMap { it.changes.keys }.toSet() - knownFields
        if (unknownFields.isNotEmpty()) {
            throw UnprocessableEntityException(
                "The metadata patch has columns that none of the patched entries were submitted with and " +
                    "that are not in the schema: ${unknownFields.sorted().joinToString(", ")}",
            )
        }
    }

    // Same queue entries as a revision upload; keep it in this transaction, see UploadDatabaseService.
    private fun enqueueForPreprocessing(organism: Organism, entries: List<NewEntry>) {
        CurrentProcessingPipelineTable.getVersionForShare(organism.name)
        val pipelineVersions = PreprocessingQueueVersionsTable
            .select(PreprocessingQueueVersionsTable.pipelineVersionColumn)
            .where { PreprocessingQueueVersionsTable.organismColumn inList listOf(organism.name) }
            .map { it[PreprocessingQueueVersionsTable.pipelineVersionColumn] }
        val queueRows = entries.flatMap { entry -> pipelineVersions.map { entry to it } }
        SequenceEntriesPreprocessedDataTable.batchInsert(queueRows, ignore = true) { (entry, pipelineVersion) ->
            this[SequenceEntriesPreprocessedDataTable.accessionColumn] = entry.accession
            this[SequenceEntriesPreprocessedDataTable.versionColumn] = entry.version
            this[SequenceEntriesPreprocessedDataTable.pipelineVersionColumn] = pipelineVersion
            this[SequenceEntriesPreprocessedDataTable.organismColumn] = organism.name
            this[SequenceEntriesPreprocessedDataTable.processingStatusColumn] = UNPROCESSED.name
        }
    }

    private data class NewEntry(
        val accession: Accession,
        val version: Version,
        val submissionId: String,
        val groupId: Int,
        val submittedData: SubmittedData<CompressedSequence>,
    )
}

fun applyPatch(baseMetadata: Map<String, String>, changes: Map<String, String>): Map<String, String> =
    baseMetadata - VERSION_COMMENT_FIELD + changes
