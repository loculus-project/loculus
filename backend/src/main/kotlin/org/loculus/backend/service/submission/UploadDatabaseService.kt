package org.loculus.backend.service.submission

import kotlinx.datetime.LocalDateTime
import mu.KotlinLogging
import org.jetbrains.exposed.v1.core.ArrayColumnType
import org.jetbrains.exposed.v1.core.JoinType
import org.jetbrains.exposed.v1.core.TextColumnType
import org.jetbrains.exposed.v1.core.VarCharColumnType
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.less
import org.jetbrains.exposed.v1.core.statements.StatementType
import org.jetbrains.exposed.v1.core.stringLiteral
import org.jetbrains.exposed.v1.exceptions.ExposedSQLException
import org.jetbrains.exposed.v1.jdbc.batchInsert
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.insertIgnore
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.loculus.backend.auth.AuthenticatedUser
import org.loculus.backend.errors.UnprocessableEntityException
import org.loculus.backend.log.AuditLogger
import org.loculus.backend.model.FastaId
import org.loculus.backend.model.SubmissionId
import org.loculus.backend.model.SubmissionParams
import org.loculus.backend.service.GenerateAccessionFromNumberService
import org.loculus.backend.service.datauseterms.DataUseTermsDatabaseService
import org.loculus.backend.service.groupmanagement.GroupManagementPreconditionValidator
import org.loculus.backend.service.submission.MetadataUploadAuxTable.accessionColumn
import org.loculus.backend.service.submission.MetadataUploadAuxTable.fastaIdsColumn
import org.loculus.backend.service.submission.MetadataUploadAuxTable.filesColumn
import org.loculus.backend.service.submission.MetadataUploadAuxTable.groupIdColumn
import org.loculus.backend.service.submission.MetadataUploadAuxTable.metadataColumn
import org.loculus.backend.service.submission.MetadataUploadAuxTable.organismColumn
import org.loculus.backend.service.submission.MetadataUploadAuxTable.submissionIdColumn
import org.loculus.backend.service.submission.MetadataUploadAuxTable.submitterColumn
import org.loculus.backend.service.submission.MetadataUploadAuxTable.uploadIdColumn
import org.loculus.backend.service.submission.MetadataUploadAuxTable.uploadedAtColumn
import org.loculus.backend.service.submission.SequenceUploadAuxTable.compressedSequenceDataColumn
import org.loculus.backend.service.submission.SequenceUploadAuxTable.fastaIdColumn
import org.loculus.backend.service.submission.SequenceUploadAuxTable.sequenceUploadIdColumn
import org.loculus.backend.service.submission.dbtables.CurrentProcessingPipelineTable
import org.loculus.backend.service.submission.dbtables.PreprocessingQueueVersionsTable
import org.loculus.backend.types.Organism
import org.loculus.backend.types.PreprocessingStatus.UNPROCESSED
import org.loculus.backend.types.Status
import org.loculus.backend.types.SubmissionIdFilesMap
import org.loculus.backend.types.SubmissionIdMapping
import org.loculus.backend.utils.DatabaseConstants
import org.loculus.backend.utils.FastaEntry
import org.loculus.backend.utils.MetadataEntry
import org.loculus.backend.utils.RevisionEntry
import org.loculus.backend.utils.chunkedForDatabase
import org.loculus.backend.utils.extractDuplicateRecordId
import org.loculus.backend.utils.getNextSequenceNumbers
import org.loculus.backend.utils.processInDatabaseSafeChunks
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional

private val log = KotlinLogging.logger { }

private const val SEQUENCE_INSERT_COLUMNS = 4
private const val METADATA_INSERT_COLUMNS = 8
private const val SEQUENCE_BATCH_SIZE = DatabaseConstants.POSTGRESQL_PARAMETER_LIMIT / SEQUENCE_INSERT_COLUMNS
private const val METADATA_BATCH_SIZE = DatabaseConstants.POSTGRESQL_PARAMETER_LIMIT / METADATA_INSERT_COLUMNS

@Service
@Transactional
class UploadDatabaseService(
    private val compressor: CompressionService,
    private val accessionPreconditionValidator: AccessionPreconditionValidator,
    private val dataUseTermsDatabaseService: DataUseTermsDatabaseService,
    private val groupManagementPreconditionValidator: GroupManagementPreconditionValidator,
    private val generateAccessionFromNumberService: GenerateAccessionFromNumberService,
    private val auditLogger: AuditLogger,
) {

    fun batchInsertMetadataInAuxTable(
        uploadId: String,
        authenticatedUser: AuthenticatedUser,
        groupId: Int,
        submittedOrganism: Organism,
        uploadedMetadataBatch: List<MetadataEntry>,
        uploadedAt: LocalDateTime,
    ) {
        uploadedMetadataBatch.chunked(METADATA_BATCH_SIZE).forEach { batch ->
            MetadataUploadAuxTable.batchInsert(batch, shouldReturnGeneratedValues = false) {
                this[submitterColumn] = authenticatedUser.username
                this[groupIdColumn] = groupId
                this[uploadedAtColumn] = uploadedAt
                this[submissionIdColumn] = it.submissionId
                this[fastaIdsColumn] = it.fastaIds?.toList()
                this[metadataColumn] = it.metadata
                this[filesColumn] = it.files
                this[organismColumn] = submittedOrganism.name
                this[uploadIdColumn] = uploadId
            }
        }
    }

    fun batchInsertRevisedMetadataInAuxTable(
        uploadId: String,
        authenticatedUser: AuthenticatedUser,
        submittedOrganism: Organism,
        uploadedRevisedMetadataBatch: List<RevisionEntry>,
        uploadedAt: LocalDateTime,
    ) {
        try {
            uploadedRevisedMetadataBatch.chunked(METADATA_BATCH_SIZE).forEach { batch ->
                MetadataUploadAuxTable.batchInsert(batch, shouldReturnGeneratedValues = false) {
                    this[accessionColumn] = it.accession
                    this[submitterColumn] = authenticatedUser.username
                    this[uploadedAtColumn] = uploadedAt
                    this[submissionIdColumn] = it.submissionId
                    this[fastaIdsColumn] = it.fastaIds?.toList()
                    this[metadataColumn] = it.metadata
                    this[filesColumn] = it.files
                    this[organismColumn] = submittedOrganism.name
                    this[uploadIdColumn] = uploadId
                }
            }
        } catch (e: ExposedSQLException) {
            val duplicateId = e.extractDuplicateRecordId(uploadId) ?: run {
                log.error(e) { "Error inserting revised metadata for upload $uploadId with SQL state ${e.sqlState}" }
                throw UnprocessableEntityException(
                    "Error inserting revised metadata in aux table - please contact an administrator.",
                )
            }
            throw UnprocessableEntityException(
                "Metadata file contains at least one duplicate ${duplicateId.field}: ${duplicateId.value}",
            )
        }
    }

    fun batchInsertSequencesInAuxTable(
        uploadId: String,
        submittedOrganism: Organism,
        uploadedSequencesBatch: List<FastaEntry>,
    ) {
        uploadedSequencesBatch.chunkedForDatabase(
            { batch ->
                SequenceUploadAuxTable.batchInsert(batch, shouldReturnGeneratedValues = false) {
                    this[fastaIdColumn] = it.fastaId
                    this[sequenceUploadIdColumn] = uploadId
                    this[compressedSequenceDataColumn] = compressor.compressSubmittedSequence(
                        it.sequence,
                        submittedOrganism,
                    )
                }
                emptyList<Unit>()
            },
            SEQUENCE_INSERT_COLUMNS,
        )
    }

    fun getFilesForUpload(uploadId: String): SubmissionIdFilesMap = MetadataUploadAuxTable
        .select(
            submissionIdColumn,
            filesColumn,
        )
        .where { uploadIdColumn eq uploadId }
        .mapNotNull { row -> row[filesColumn]?.let { row[submissionIdColumn] to it } }
        .toMap()

    fun getFastaIdsForMetadata(uploadId: String): List<List<String>> = MetadataUploadAuxTable
        .select(
            uploadIdColumn,
            fastaIdsColumn,
        )
        .where { uploadIdColumn eq uploadId }
        .map { it[fastaIdsColumn] ?: emptyList() }

    fun getSequenceUploadSubmissionIds(uploadId: String): List<SubmissionId> = SequenceUploadAuxTable
        .select(
            sequenceUploadIdColumn,
            fastaIdColumn,
        )
        .where { sequenceUploadIdColumn eq uploadId }
        .map {
            it[fastaIdColumn]
        }

    fun deleteAuxTableEntriesOlderThan(thresholdDateTime: LocalDateTime): Int {
        val numberDeleted = MetadataUploadAuxTable.deleteWhere {
            uploadedAtColumn.less(thresholdDateTime)
        }
        log.info {
            "Deleted $numberDeleted entries from ${MetadataUploadAuxTable.tableName} older than $thresholdDateTime"
        }
        return numberDeleted
    }

    fun mapAndCopy(uploadId: String, submissionParams: SubmissionParams): List<SubmissionIdMapping> = transaction {
        log.debug {
            "mapping and copying sequences with UploadId $uploadId and uploadType: $submissionParams.uploadType"
        }

        val mapAndCopySql = """
            INSERT INTO sequence_entries (
                accession,
                version,
                organism,
                submission_id,
                submitter,
                group_id,
                submitted_at,
                submitted_data,
                archive_of_submitted_data
            )
            SELECT
                m.accession,
                m.version,
                m.organism,
                m.submission_id,
                m.submitter,
                m.group_id,
                m.uploaded_at,                                                                                                                                                                                                                                                                                                                                                                                                                                                            
                built.data,
                built.data                                                                                                                                                                                                                                                                                                                                                                                                                                                            
            FROM metadata_upload_aux_table AS m
            LEFT JOIN LATERAL (
                SELECT jsonb_object_agg(s.fasta_id, s.compressed_sequence_data::jsonb) AS seq_map
                FROM sequence_upload_aux_table AS s
                WHERE s.upload_id = m.upload_id
                AND s.fasta_id = ANY (COALESCE(m.fasta_ids, ARRAY[]::text[]))
            ) AS x ON TRUE
            CROSS JOIN LATERAL (
                SELECT jsonb_build_object(
                    'metadata', m.metadata,
                    'files',    m.files,
                    'unalignedNucleotideSequences', COALESCE(x.seq_map, '{}'::jsonb)
                ) AS data
            ) AS built
            WHERE m.upload_id = ?
            RETURNING accession, version, submission_id;
        """.trimIndent()
        val insertionResult = exec(
            mapAndCopySql,
            listOf(
                Pair(VarCharColumnType(), uploadId),
            ),
            explicitStatementType = StatementType.SELECT,
        ) { rs ->
            val result = mutableListOf<SubmissionIdMapping>()
            while (rs.next()) {
                result += SubmissionIdMapping(
                    rs.getString("accession"),
                    rs.getLong("version"),
                    rs.getString("submission_id"),
                )
            }
            result.toList()
        } ?: emptyList()

        enqueueForPreprocessing(uploadId, submissionParams.organism)

        if (submissionParams is SubmissionParams.OriginalSubmissionParams) {
            log.debug { "Setting data use terms for submission $uploadId to ${submissionParams.dataUseTerms}" }
            // setNewDataUseTerms authorized the groups of the affected entries in chunks, which
            // the set based insert cannot do. rows of an original upload all carry the submitted
            // group, so the group is authorized once for the whole upload instead.
            groupManagementPreconditionValidator.validateUserIsAllowedToModifyGroup(
                submissionParams.groupId,
                submissionParams.authenticatedUser,
            )
            dataUseTermsDatabaseService.setInitialDataUseTerms(
                authenticatedUser = submissionParams.authenticatedUser,
                uploadId = uploadId,
                expectedCount = insertionResult.size,
                newDataUseTerms = submissionParams.dataUseTerms,
            )
        }

        auditLogger.log(
            username = submissionParams.authenticatedUser.username,
            description = "Submitted or revised ${insertionResult.size} sequences: " +
                insertionResult.joinToString { it.displayAccessionVersion() },
        )

        return@transaction insertionResult
    }

    // Queues the new entries for each registered pipeline version of their organism.
    // Keep the enqueue in the submission transaction. Registration and retirement wait for its
    // shared version-row lock, so the enqueue sees every version registered before it acquired the lock.
    private fun enqueueForPreprocessing(uploadId: String, organism: Organism) {
        CurrentProcessingPipelineTable.getVersionForShare(organism.name)
        val upload = MetadataUploadAuxTable
        val queueVersions = PreprocessingQueueVersionsTable
        val queue = SequenceEntriesPreprocessedDataTable
        val newEntries = upload
            .join(queueVersions, JoinType.INNER) { upload.organismColumn eq queueVersions.organismColumn }
            .select(
                upload.accessionColumn,
                upload.versionColumn,
                queueVersions.pipelineVersionColumn,
                upload.organismColumn,
                stringLiteral(UNPROCESSED.name),
            )
            .where { upload.uploadIdColumn eq uploadId }
        queue.insertIgnore(
            newEntries,
            columns = listOf(
                queue.accessionColumn,
                queue.versionColumn,
                queue.pipelineVersionColumn,
                queue.organismColumn,
                queue.processingStatusColumn,
            ),
        )
    }

    fun deleteUploadData(uploadId: String) {
        log.debug { "deleting upload data with UploadId $uploadId" }

        MetadataUploadAuxTable.deleteWhere { uploadIdColumn eq uploadId }
        SequenceUploadAuxTable.deleteWhere { sequenceUploadIdColumn eq uploadId }
    }

    fun associateRevisedDataWithExistingSequenceEntries(
        uploadId: String,
        organism: Organism,
        authenticatedUser: AuthenticatedUser,
    ) {
        val accessions =
            MetadataUploadAuxTable
                .select(accessionColumn)
                .where { uploadIdColumn eq uploadId }
                .map { it[accessionColumn]!! }

        accessions.processInDatabaseSafeChunks { chunk ->
            accessionPreconditionValidator.validate {
                thatAccessionsExist(chunk)
                    .andThatUserIsAllowedToEditSequenceEntries(authenticatedUser)
                    .andThatSequenceEntriesAreInStates(listOf(Status.APPROVED_FOR_RELEASE))
                    .andThatOrganismIs(organism)
            }
        }

        val updateSql = """
            UPDATE metadata_upload_aux_table m
            SET
                version = sequence_entries.version + 1,
                group_id = sequence_entries.group_id
            FROM sequence_entries
            WHERE
                m.upload_id = ?
                AND m.accession = sequence_entries.accession
                AND ${SequenceEntriesTable.isMaxVersion}
        """.trimIndent()
        transaction {
            exec(
                updateSql,
                listOf(
                    Pair(VarCharColumnType(), uploadId),
                ),
            )
        }
    }

    fun getSubmissionIdToGroupMapping(uploadId: String): Map<String, Int> = MetadataUploadAuxTable
        .select(submissionIdColumn, groupIdColumn)
        .where { uploadIdColumn eq uploadId }
        .associate { Pair(it[submissionIdColumn], it[groupIdColumn]!!) }

    fun generateNewAccessionsForOriginalUpload(uploadId: String) {
        val submissionIds =
            MetadataUploadAuxTable
                .select(submissionIdColumn)
                .where { uploadIdColumn eq uploadId }
                .map { it[submissionIdColumn] }

        val nextAccessions = getNextSequenceNumbers("accession_sequence", submissionIds.size).map {
            generateAccessionFromNumberService.generateCustomId(it)
        }

        if (submissionIds.size != nextAccessions.size) {
            throw IllegalStateException(
                "Mismatched sizes: accessions=${submissionIds.size}, nextAccessions=${nextAccessions.size}",
            )
        }

        log.info { "Generated ${nextAccessions.size} new accessions for original upload with UploadId $uploadId" }

        val updateSql = """
            UPDATE metadata_upload_aux_table AS m
            SET
                accession = generated.accession,
                version = 1
            FROM unnest(?::text[], ?::text[]) AS generated(submission_id, accession)
            WHERE
                m.upload_id = ?
                AND m.submission_id = generated.submission_id
        """.trimIndent()
        val textArrayColumnType = ArrayColumnType<String, List<String>>(TextColumnType())
        transaction {
            exec(
                updateSql,
                listOf(
                    Pair(textArrayColumnType, submissionIds),
                    Pair(textArrayColumnType, nextAccessions),
                    Pair(VarCharColumnType(), uploadId),
                ),
            )
        }
    }
}
