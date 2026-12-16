package org.loculus.backend.model

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.node.BooleanNode
import com.fasterxml.jackson.databind.node.IntNode
import com.fasterxml.jackson.databind.node.LongNode
import com.fasterxml.jackson.databind.node.NullNode
import com.fasterxml.jackson.databind.node.TextNode
import mu.KotlinLogging
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.core.isNull
import org.jetbrains.exposed.v1.core.or
import org.jetbrains.exposed.v1.jdbc.andWhere
import org.jetbrains.exposed.v1.jdbc.select
import org.loculus.backend.config.BackendConfig
import org.loculus.backend.config.FileUrlType
import org.loculus.backend.service.datauseterms.DATA_USE_TERMS_TABLE_NAME
import org.loculus.backend.service.files.S3Service
import org.loculus.backend.service.groupmanagement.GROUPS_TABLE_NAME
import org.loculus.backend.service.submission.METADATA_UPLOAD_AUX_TABLE_NAME
import org.loculus.backend.service.submission.RELEASED_DATA_CHANGES_TABLE_NAME
import org.loculus.backend.service.submission.RawProcessedData
import org.loculus.backend.service.submission.ReleasedDataChangesCursor
import org.loculus.backend.service.submission.ReleasedDataChangesService
import org.loculus.backend.service.submission.SEQUENCE_ENTRIES_PREPROCESSED_DATA_TABLE_NAME
import org.loculus.backend.service.submission.SEQUENCE_ENTRIES_TABLE_NAME
import org.loculus.backend.service.submission.SEQUENCE_UPLOAD_AUX_TABLE_NAME
import org.loculus.backend.service.submission.SubmissionDatabaseService
import org.loculus.backend.service.submission.UpdateTrackerTable
import org.loculus.backend.service.submission.dbtables.CURRENT_PROCESSING_PIPELINE_TABLE_NAME
import org.loculus.backend.service.submission.dbtables.EXTERNAL_METADATA_TABLE_NAME
import org.loculus.backend.types.DataUseTerms
import org.loculus.backend.types.FileCategory
import org.loculus.backend.types.FileCategoryFilesMap
import org.loculus.backend.types.FileIdAndNameAndReadUrl
import org.loculus.backend.types.MetadataMap
import org.loculus.backend.types.Organism
import org.loculus.backend.types.ReleasedData
import org.loculus.backend.types.VersionStatus
import org.loculus.backend.utils.Accession
import org.loculus.backend.utils.DateProvider
import org.loculus.backend.utils.EarliestReleaseDateFinder
import org.loculus.backend.utils.Version
import org.loculus.backend.utils.toTimestamp
import org.loculus.backend.utils.toUtcDateString
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import org.springframework.web.util.UriUtils.encodePathSegment
import java.nio.charset.StandardCharsets

private val log = KotlinLogging.logger { }

private const val CHANGED_ACCESSIONS_CHUNK_SIZE = 1000

/** Line of get-released-data-changes: [removedAccession] has no released version any more. */
data class RemovedAccession(val removedAccession: Accession)

val RELEASED_DATA_RELATED_TABLES: List<String> =
    listOf(
        CURRENT_PROCESSING_PIPELINE_TABLE_NAME,
        EXTERNAL_METADATA_TABLE_NAME,
        GROUPS_TABLE_NAME,
        SEQUENCE_ENTRIES_TABLE_NAME,
        SEQUENCE_ENTRIES_PREPROCESSED_DATA_TABLE_NAME,
        DATA_USE_TERMS_TABLE_NAME,
        RELEASED_DATA_CHANGES_TABLE_NAME,
    )

@Service
open class ReleasedDataModel(
    private val submissionDatabaseService: SubmissionDatabaseService,
    private val backendConfig: BackendConfig,
    private val dateProvider: DateProvider,
    private val s3Service: S3Service,
    private val objectMapper: ObjectMapper,
    private val releasedDataChangesService: ReleasedDataChangesService,
) {
    @Transactional(readOnly = true)
    open fun getReleasedData(organism: Organism): Sequence<ReleasedData> {
        log.info { "Fetching released submissions from database for organism $organism" }
        return streamReleasedData(organism, submissionDatabaseService.streamReleasedSubmissions(organism))
    }

    /**
     * Released data of the accessions that changed since [cursor], in the same format as [getReleasedData]:
     * all released versions of each changed accession, sorted by accession and version. Then one
     * [RemovedAccession] for each changed accession without any released version left.
     *
     * Consumers replace all rows of every accession in the response.
     * Must be called inside a transaction.
     */
    open fun getReleasedDataChanges(organism: Organism, cursor: ReleasedDataChangesCursor): Sequence<Any> {
        val changedAccessions = releasedDataChangesService.changedAccessions(organism, cursor)
        log.info { "Fetching released data of ${changedAccessions.size} changed accessions for organism $organism" }

        // Sorted chunks keep the overall order by accession and version that EarliestReleaseDateFinder needs.
        val rawData = changedAccessions.asSequence()
            .chunked(CHANGED_ACCESSIONS_CHUNK_SIZE)
            .flatMap { chunk -> submissionDatabaseService.streamReleasedSubmissions(organism, chunk) }

        val accessionsWithReleasedData = HashSet<Accession>()
        val records = streamReleasedData(organism, rawData).onEach {
            accessionsWithReleasedData.add(it.metadata["accession"]!!.textValue())
        }
        return sequence {
            yieldAll(records)
            changedAccessions
                .filterNot { it in accessionsWithReleasedData }
                .forEach { yield(RemovedAccession(it)) }
        }
    }

    private fun streamReleasedData(organism: Organism, rawData: Sequence<RawProcessedData>): Sequence<ReleasedData> {
        val latestVersions = submissionDatabaseService.getLatestVersions(organism)
        val latestRevocationVersions = submissionDatabaseService.getLatestRevocationVersions(organism)

        val earliestReleaseDateConfig = backendConfig.getInstanceConfig(organism).schema.earliestReleaseDate
        val finder = if (earliestReleaseDateConfig.enabled) {
            EarliestReleaseDateFinder(earliestReleaseDateConfig.externalFields)
        } else {
            null
        }

        log.info { "Starting to stream released submissions for organism $organism" }
        return rawData
            .map {
                computeAdditionalMetadataFields(
                    it,
                    latestVersions,
                    latestRevocationVersions,
                    finder,
                    organism,
                )
            }
    }

    /**
     * Returns the latest tracked database-write timestamp matching the filters,
     * or an empty string if none exists, for use in ETags.
     *
     * By default, includes all tables, all organisms and all pipeline versions.
     * [tableNames] restricts the lookup to the specified tables.
     * [organism] restricts it to that organism and rows with no organism scope.
     * When [organism] is supplied, uses its current pipeline version unless
     * [pipelineVersion] overrides it, also including rows with no pipeline scope.
     *
     * All filters apply together: unscoped rows are included only from matching tables.
     * [pipelineVersion] requires [organism].
     */
    private fun getLastDatabaseWrite(
        tableNames: List<String>? = null,
        organism: Organism? = null,
        pipelineVersion: Long? = null,
    ): String {
        require(pipelineVersion == null || organism != null) {
            "pipelineVersion can only be specified together with organism"
        }
        // For an organism, use the requested pipeline version or default to its current version.
        val effectivePipelineVersion = organism?.let {
            pipelineVersion ?: submissionDatabaseService.getCurrentProcessingPipelineVersion(it)
        }
        val query = UpdateTrackerTable.select(UpdateTrackerTable.lastTimeUpdatedDbColumn)
        tableNames?.let { query.andWhere { UpdateTrackerTable.tableNameColumn inList it } }
        organism?.let { o ->
            query.andWhere {
                UpdateTrackerTable.organismColumn.isNull() or (UpdateTrackerTable.organismColumn eq o.name)
            }
        }
        effectivePipelineVersion?.let { v ->
            query.andWhere {
                UpdateTrackerTable.pipelineVersionColumn.isNull() or (UpdateTrackerTable.pipelineVersionColumn eq v)
            }
        }

        val lastUpdateTime = query
            .mapNotNull { it[UpdateTrackerTable.lastTimeUpdatedDbColumn] }
            .maxOrNull()
            // Replace not strictly necessary but does no harm and a) shows UTC, b) simplifies silo import script logic
            ?.replace(" ", "Z")
            ?: ""
        return lastUpdateTime
    }

    /** ETag for the last relevant database write. */
    @Transactional(readOnly = true)
    open fun getLastDatabaseWriteETag(
        tableNames: List<String>? = null,
        organism: Organism? = null,
        pipelineVersion: Long? = null,
    ): String = // ETag must be enclosed in double quotes
        "\"${getLastDatabaseWrite(tableNames, organism, pipelineVersion)}\""

    /**
     * Same as [getLastDatabaseWriteETag], but also includes the current date.
     * Useful because RESTRICTED entries can lapse to OPEN with no database write, so an ETag based on write
     * timestamps alone would keep serving 304s past the `restrictedUntil` date.
     */
    @Transactional(readOnly = true)
    open fun getLastDatabaseWriteETagWithDate(tableNames: List<String>? = null, organism: Organism? = null): String =
        // ETag must be enclosed in double quotes
        "\"${getLastDatabaseWrite(tableNames, organism)}|${dateProvider.getCurrentDate()}\""

    private fun conditionalMetadata(condition: Boolean, values: () -> MetadataMap): MetadataMap =
        if (condition) values() else emptyMap()

    private fun computeAdditionalMetadataFields(
        rawProcessedData: RawProcessedData,
        latestVersions: Map<Accession, Version>,
        latestRevocationVersions: Map<Accession, Version>,
        earliestReleaseDateFinder: EarliestReleaseDateFinder?,
        organism: Organism,
    ): ReleasedData {
        val versionStatus = computeVersionStatus(rawProcessedData, latestVersions, latestRevocationVersions)

        val currentDataUseTerms = computeDataUseTerm(rawProcessedData)
        val restrictedDataUseTermsUntil = if (currentDataUseTerms is DataUseTerms.Restricted) {
            TextNode(currentDataUseTerms.restrictedUntil.toString())
        } else {
            NullNode.getInstance()
        }
        val dataBecameOpenAt = computeDataBecameOpenAt(rawProcessedData, currentDataUseTerms)

        val earliestReleaseDate = earliestReleaseDateFinder?.calculateEarliestReleaseDate(rawProcessedData)

        val dataUseTermsUrl: String? = backendConfig.dataUseTerms.urls?.let { urls ->
            when (currentDataUseTerms) {
                DataUseTerms.Open -> urls.open
                is DataUseTerms.Restricted -> urls.restricted
            }
        }

        val filesFieldNames = backendConfig.getInstanceConfig(organism).schema.files.map { it.name }

        val metadata = rawProcessedData.processedData.metadata +
            mapOf(
                ("accession" to TextNode(rawProcessedData.accession)),
                ("version" to LongNode(rawProcessedData.version)),
                ("submissionId" to TextNode(rawProcessedData.submissionId)),
                ("accessionVersion" to TextNode(rawProcessedData.displayAccessionVersion())),
                ("isRevocation" to BooleanNode.valueOf(rawProcessedData.isRevocation)),
                ("submitter" to TextNode(rawProcessedData.submitter)),
                ("groupId" to IntNode(rawProcessedData.groupId)),
                ("groupName" to TextNode(rawProcessedData.groupName)),
                ("submittedDate" to TextNode(rawProcessedData.submittedAtTimestamp.toUtcDateString())),
                ("submittedAtTimestamp" to LongNode(rawProcessedData.submittedAtTimestamp.toTimestamp())),
                ("releasedAtTimestamp" to LongNode(rawProcessedData.releasedAtTimestamp.toTimestamp())),
                ("releasedDate" to TextNode(rawProcessedData.releasedAtTimestamp.toUtcDateString())),
                ("versionStatus" to TextNode(versionStatus.name)),
                ("pipelineVersion" to LongNode(rawProcessedData.pipelineVersion)),
            ) +
            conditionalMetadata(
                backendConfig.dataUseTerms.enabled,
                {
                    mapOf(
                        "dataUseTerms" to TextNode(currentDataUseTerms.type.name),
                        "dataUseTermsRestrictedUntil" to restrictedDataUseTermsUntil,
                        "dataBecameOpenAt" to dataBecameOpenAt,
                    )
                },
            ) +
            conditionalMetadata(
                earliestReleaseDate != null,
                {
                    mapOf(
                        "earliestReleaseDate" to TextNode(earliestReleaseDate!!.toUtcDateString()),
                    )
                },
            ) +
            conditionalMetadata(
                dataUseTermsUrl != null,
                {
                    mapOf(
                        "dataUseTermsUrl" to TextNode(dataUseTermsUrl!!),
                    )
                },
            ) +
            conditionalMetadata(
                filesFieldNames.isNotEmpty(),
                {
                    val filesWithUrls = buildFileUrls(
                        rawProcessedData.accession,
                        rawProcessedData.version,
                        rawProcessedData.processedData.files ?: emptyMap(),
                    )
                    filesFieldNames.associateWith { NullNode.instance } + filesWithUrls.mapValues { (_, value) ->
                        TextNode(objectMapper.writeValueAsString(value))
                    }
                },
            )

        return ReleasedData(
            metadata = metadata,
            unalignedNucleotideSequences = rawProcessedData.processedData.unalignedNucleotideSequences,
            alignedNucleotideSequences = rawProcessedData.processedData.alignedNucleotideSequences,
            nucleotideInsertions = rawProcessedData.processedData.nucleotideInsertions,
            aminoAcidInsertions = rawProcessedData.processedData.aminoAcidInsertions,
            alignedAminoAcidSequences = rawProcessedData.processedData.alignedAminoAcidSequences,
        )
    }

    private fun buildFileUrls(
        accession: Accession,
        version: Version,
        filesMap: FileCategoryFilesMap,
    ): Map<FileCategory, List<FileIdAndNameAndReadUrl>> = filesMap.mapValues { (category, fileIdandName) ->
        fileIdandName.map { (fileId, name) ->
            val encoded = encodePathSegment(name, StandardCharsets.UTF_8)
            val url = when (backendConfig.fileSharing.outputFileUrlType) {
                FileUrlType.WEBSITE -> "${backendConfig.websiteUrl}/seq/$accession.$version/$category/$encoded"
                FileUrlType.BACKEND -> "${backendConfig.backendUrl}/files/get/$accession/$version/$category/$encoded"
                FileUrlType.S3 -> s3Service.getPublicUrl(fileId)
            }
            FileIdAndNameAndReadUrl(fileId, name, url)
        }
    }

    private fun computeDataUseTerm(rawProcessedData: RawProcessedData): DataUseTerms = if (
        rawProcessedData.dataUseTerms is DataUseTerms.Restricted &&
        rawProcessedData.dataUseTerms.restrictedUntil > dateProvider.getCurrentDate()
    ) {
        DataUseTerms.Restricted(rawProcessedData.dataUseTerms.restrictedUntil)
    } else {
        DataUseTerms.Open
    }

    private fun computeDataBecameOpenAt(
        rawProcessedData: RawProcessedData,
        currentDataUseTerms: DataUseTerms,
    ): JsonNode = when {
        currentDataUseTerms is DataUseTerms.Restricted -> NullNode.getInstance()

        rawProcessedData.dataUseTerms is DataUseTerms.Restricted ->
            TextNode(rawProcessedData.dataUseTerms.restrictedUntil.toString())

        rawProcessedData.dataUseTermsChangeDate != null ->
            TextNode(rawProcessedData.dataUseTermsChangeDate.toUtcDateString())

        else -> NullNode.getInstance()
    }

    // LATEST_VERSION: This is the highest version of the sequence entry
    // REVOKED: This is not the highest version of the sequence entry, and a higher version is a revocation
    // REVISED: This is not the highest version of the sequence entry, and no higher version is a revocation
    // Note: a revocation entry is only REVOKED when there's a higher version that is a revocation
    private fun computeVersionStatus(
        rawProcessedData: RawProcessedData,
        latestVersions: Map<Accession, Version>,
        latestRevocationVersions: Map<Accession, Version>,
    ): VersionStatus {
        val isLatestVersion = (latestVersions[rawProcessedData.accession] == rawProcessedData.version)
        if (isLatestVersion) {
            return VersionStatus.LATEST_VERSION
        }

        latestRevocationVersions[rawProcessedData.accession]?.let {
            if (it > rawProcessedData.version) {
                return VersionStatus.REVOKED
            }
        }

        return VersionStatus.REVISED
    }
}
