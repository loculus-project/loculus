package org.loculus.backend.service.seqsetcitations

import jakarta.validation.Validator
import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.minus
import kotlinx.datetime.toJavaLocalDateTime
import kotlinx.datetime.toLocalDateTime
import mu.KotlinLogging
import org.jetbrains.exposed.v1.core.Op
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.greaterEq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.core.isNotNull
import org.jetbrains.exposed.v1.core.max
import org.jetbrains.exposed.v1.core.neq
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.andWhere
import org.jetbrains.exposed.v1.jdbc.batchInsert
import org.jetbrains.exposed.v1.jdbc.batchUpsert
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.insertReturning
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.updateReturning
import org.keycloak.representations.idm.UserRepresentation
import org.loculus.backend.auth.AuthenticatedUser
import org.loculus.backend.config.BackendConfig
import org.loculus.backend.errors.ForbiddenException
import org.loculus.backend.errors.NotFoundException
import org.loculus.backend.errors.ServiceUnavailableException
import org.loculus.backend.errors.TooManyRequestsException
import org.loculus.backend.errors.UnprocessableEntityException
import org.loculus.backend.service.KeycloakAdapter
import org.loculus.backend.service.crossref.CrossRefService
import org.loculus.backend.service.crossref.DoiEntry
import org.loculus.backend.service.submission.AccessionPreconditionValidator
import org.loculus.backend.types.AccessionVersion
import org.loculus.backend.types.AccessionWithOptionalVersion
import org.loculus.backend.types.AddSeqSetCitationRequest
import org.loculus.backend.types.AdminSeqSetCitation
import org.loculus.backend.types.AuthorProfile
import org.loculus.backend.types.CitationOrigin
import org.loculus.backend.types.CitationSource
import org.loculus.backend.types.SeqSet
import org.loculus.backend.types.SeqSetCitationSource
import org.loculus.backend.types.SeqSetCitationsConstants
import org.loculus.backend.types.SeqSetCitingSequence
import org.loculus.backend.types.SeqSetRecord
import org.loculus.backend.types.SequenceCitation
import org.loculus.backend.types.Status.APPROVED_FOR_RELEASE
import org.loculus.backend.types.SubmittedSeqSet
import org.loculus.backend.types.SubmittedSeqSetRecord
import org.loculus.backend.utils.DateProvider
import org.loculus.backend.utils.getNextSequenceNumber
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.sql.Timestamp
import java.time.LocalDate
import javax.sql.DataSource

private val log = KotlinLogging.logger { }

data class CitationSourcesUpdateResult(val updatedCitationSourceDOIs: Set<String>)

data class SeqSetToCitationSourceEntry(val citationSourceId: Long, val seqSetId: String, val seqSetVersion: Long)

private fun ResultRow.toSeqSet() = SeqSet(
    seqSetId = this[SeqSetsTable.seqSetId],
    seqSetVersion = this[SeqSetsTable.seqSetVersion],
    name = this[SeqSetsTable.name],
    createdAt = Timestamp.valueOf(this[SeqSetsTable.createdAt].toJavaLocalDateTime()),
    createdBy = this[SeqSetsTable.createdBy],
    description = this[SeqSetsTable.description],
    seqSetDOI = this[SeqSetsTable.seqSetDOI],
)

private fun ResultRow.toCitationSource() = CitationSource(
    sourceDOI = this[SeqSetCitationSourceTable.sourceDOI],
    title = this[SeqSetCitationSourceTable.title],
    year = this[SeqSetCitationSourceTable.year],
    contributors = this[SeqSetCitationSourceTable.contributors],
    journal = this[SeqSetCitationSourceTable.journal],
)

@Service
@Transactional
class SeqSetCitationsDatabaseService(
    private val accessionPreconditionValidator: AccessionPreconditionValidator,
    private val backendConfig: BackendConfig,
    private val crossRefService: CrossRefService,
    private val dateProvider: DateProvider,
    private val keycloakAdapter: KeycloakAdapter,
    private val validator: Validator,
    pool: DataSource,
) {
    init {
        Database.connect(pool)
    }

    fun constructSeqsetId(seqsetIdNumber: Long): String = "${backendConfig.accessionPrefix}SS_$seqsetIdNumber"

    fun createSeqSet(authenticatedUser: AuthenticatedUser, seqSet: SubmittedSeqSet): SeqSet {
        val username = authenticatedUser.username
        log.info { "Create seqSet ${seqSet.name}, user $username" }

        validateSeqSetFields(seqSet)
        validateSeqSetRecords(seqSet.records)

        val seqSetId = constructSeqsetId(getNextSequenceNumber("seqset_id_sequence"))

        return insertSeqSetVersion(seqSetId, 1, seqSet, username)
    }

    fun updateSeqSet(authenticatedUser: AuthenticatedUser, seqSetId: String, seqSet: SubmittedSeqSet): SeqSet {
        val username = authenticatedUser.username
        log.info { "Update seqSet $seqSetId, user $username" }

        validateUserIsCreator(username, seqSetId)
        validateSeqSetFields(seqSet)
        validateSeqSetRecords(seqSet.records)

        val latestSeqSet = getSeqSet(seqSetId)

        validateUpdateSeqSetHasChanges(
            oldSeqSet = latestSeqSet,
            oldSeqSetRecords = getSeqSetRecords(seqSetId, latestSeqSet.seqSetVersion),
            newSeqSet = seqSet,
        )

        return insertSeqSetVersion(seqSetId, latestSeqSet.seqSetVersion + 1, seqSet, username)
    }

    private fun insertSeqSetVersion(
        seqSetId: String,
        version: Long,
        seqSet: SubmittedSeqSet,
        username: String,
    ): SeqSet {
        val insertedSeqSet = SeqSetsTable
            .insertReturning {
                it[SeqSetsTable.seqSetId] = seqSetId
                it[SeqSetsTable.seqSetVersion] = version
                it[SeqSetsTable.name] = seqSet.name
                it[SeqSetsTable.description] = seqSet.description ?: ""
                it[SeqSetsTable.createdAt] = dateProvider.getCurrentDateTime()
                it[SeqSetsTable.createdBy] = username
            }
            .single()
            .toSeqSet()

        insertSeqSetRecords(seqSetId, version, seqSet.records)

        return insertedSeqSet
    }

    private fun insertSeqSetRecords(seqSetId: String, seqSetVersion: Long, seqSetRecords: List<SubmittedSeqSetRecord>) {
        SeqSetRecordsTable.batchInsert(seqSetRecords, shouldReturnGeneratedValues = false) { record ->
            val recordAccession = AccessionWithOptionalVersion.parse(record.accession)
            this[SeqSetRecordsTable.seqSetId] = seqSetId
            this[SeqSetRecordsTable.seqSetVersion] = seqSetVersion
            this[SeqSetRecordsTable.accession] = recordAccession.accession
            this[SeqSetRecordsTable.version] = recordAccession.version
            this[SeqSetRecordsTable.isFocal] = record.isFocal
        }
    }

    fun getSeqSet(seqSetId: String, version: Long? = null): SeqSet {
        log.info { "Get seqSet $seqSetId, version $version" }

        val query = SeqSetsTable
            .selectAll()
            .where { SeqSetsTable.seqSetId eq seqSetId }

        if (version != null) {
            query.andWhere { SeqSetsTable.seqSetVersion eq version }
        }

        return query
            .orderBy(SeqSetsTable.seqSetVersion to SortOrder.DESC)
            .limit(1)
            .singleOrNull()
            ?.toSeqSet()
            ?: throw seqSetNotFound(seqSetId, version)
    }

    fun getSeqSetVersions(seqSetId: String): List<SeqSet> {
        log.info { "Get versions of seqSet $seqSetId" }

        val versions = SeqSetsTable
            .selectAll()
            .where { SeqSetsTable.seqSetId eq seqSetId }
            .orderBy(SeqSetsTable.seqSetVersion to SortOrder.ASC)
            .map { it.toSeqSet() }

        if (versions.isEmpty()) {
            throw seqSetNotFound(seqSetId)
        }

        return versions
    }

    fun getSeqSetRecords(seqSetId: String, version: Long? = null): List<SeqSetRecord> {
        log.info { "Get seqSet records for seqSet $seqSetId, version $version" }

        val seqSet = getSeqSet(seqSetId, version)

        return SeqSetRecordsTable
            .selectAll()
            .where {
                (SeqSetRecordsTable.seqSetId eq seqSet.seqSetId) and
                    (SeqSetRecordsTable.seqSetVersion eq seqSet.seqSetVersion)
            }
            // Focal first, then by accession, then by version (with unversioned accessions first).
            // A fixed order lets LAPIS cache queries built from this list.
            .orderBy(
                SeqSetRecordsTable.isFocal to SortOrder.DESC,
                SeqSetRecordsTable.accession to SortOrder.ASC,
                SeqSetRecordsTable.version to SortOrder.ASC_NULLS_FIRST,
            )
            .map {
                SeqSetRecord(
                    // The API returns "accession" or "accession.version", in the same format as submitted
                    accession = AccessionWithOptionalVersion(
                        it[SeqSetRecordsTable.accession],
                        it[SeqSetRecordsTable.version],
                    ).display(),
                    isFocal = it[SeqSetRecordsTable.isFocal],
                )
            }
    }

    fun getSeqSetsOfUser(authenticatedUser: AuthenticatedUser): List<SeqSet> =
        getSeqSetVersionsOfUser(authenticatedUser)
            .groupBy { it.seqSetId }
            .map { (_, versions) -> versions.maxBy { it.seqSetVersion } }

    fun getSeqSetVersionsOfUser(authenticatedUser: AuthenticatedUser): List<SeqSet> {
        val username = authenticatedUser.username
        log.info { "Get seqSets for user $username" }

        return SeqSetsTable
            .selectAll()
            .where { SeqSetsTable.createdBy eq username }
            .orderBy(
                SeqSetsTable.createdAt to SortOrder.ASC,
                SeqSetsTable.seqSetId to SortOrder.ASC,
                SeqSetsTable.seqSetVersion to SortOrder.ASC,
            )
            .map { it.toSeqSet() }
    }

    fun deleteSeqSet(authenticatedUser: AuthenticatedUser, seqSetId: String, version: Long) {
        val username = authenticatedUser.username
        log.info { "Delete seqSet $seqSetId, version $version, user $username" }

        validateUserIsCreator(username, seqSetId, version)

        if (getSeqSet(seqSetId, version).seqSetDOI != null) {
            throw UnprocessableEntityException("SeqSet $seqSetId, version $version has a DOI and cannot be deleted")
        }

        SeqSetsTable.deleteWhere {
            (SeqSetsTable.seqSetId eq seqSetId) and (SeqSetsTable.seqSetVersion eq version)
        }
    }

    fun validateCreateSeqSetDOI(username: String, seqSetId: String, version: Long) {
        log.info { "Validate create DOI for seqSet $seqSetId, version $version, user $username" }

        validateUserIsCreator(username, seqSetId, version)

        if (getSeqSet(seqSetId, version).seqSetDOI != null) {
            throw UnprocessableEntityException("SeqSet $seqSetId, version $version already has a DOI")
        }

        val now = dateProvider.getCurrentInstant()
        val sevenDaysAgo = now.minus(7, DateTimeUnit.DAY, DateProvider.timeZone).toLocalDateTime(DateProvider.timeZone)
        val count = SeqSetsTable
            .selectAll()
            .where {
                (SeqSetsTable.createdBy eq username) and (SeqSetsTable.createdAt greaterEq sevenDaysAgo) and
                    (SeqSetsTable.seqSetDOI neq "")
            }
            .count()
        if (count >= SeqSetCitationsConstants.DOI_WEEKLY_RATE_LIMIT) {
            throw TooManyRequestsException(
                "User exceeded limit of ${SeqSetCitationsConstants.DOI_WEEKLY_RATE_LIMIT} DOIs created per week.",
            )
        }
    }

    @Transactional(rollbackFor = [Exception::class])
    fun createSeqSetDOI(authenticatedUser: AuthenticatedUser, seqSetId: String, version: Long): SeqSet {
        val username = authenticatedUser.username
        log.info { "Create DOI for seqSet $seqSetId, version $version, user $username" }

        if (!crossRefService.isActive) {
            throw ServiceUnavailableException("The crossref service is not active, so DOIs cannot be created.")
        }

        if (!crossRefService.isWriteEnabled) {
            throw ServiceUnavailableException("The crossref service is not write-enabled, so DOIs cannot be created.")
        }

        validateCreateSeqSetDOI(username, seqSetId, version)

        val doiPrefix = crossRefService.doiPrefix ?: "no-prefix-configured"
        val seqSetDOI = "$doiPrefix/$seqSetId.$version"

        val seqSet = SeqSetsTable
            .updateReturning(
                where = { (SeqSetsTable.seqSetId eq seqSetId) and (SeqSetsTable.seqSetVersion eq version) },
            ) {
                it[SeqSetsTable.seqSetDOI] = seqSetDOI
            }
            .single()
            .toSeqSet()

        val crossRefXml = crossRefService.generateCrossRefXML(
            DoiEntry(
                LocalDate.now(),
                "SeqSet: ${seqSet.name}",
                seqSetDOI,
                "/seqsets/$seqSetId.$version",
                null,
            ),
        )
        crossRefService.postCrossRefXML(crossRefXml)
        log.info { "Successfully created DOI $seqSetDOI for seqSet $seqSetId, version $version, user $username" }

        return seqSet
    }

    fun updateCitationSourcesFromCrossRef(citationSources: Set<SeqSetCitationSource>): CitationSourcesUpdateResult {
        // Map of database seqSet DOIs to their ID and version
        val doiToSeqSet = SeqSetsTable
            .select(SeqSetsTable.seqSetId, SeqSetsTable.seqSetVersion, SeqSetsTable.seqSetDOI)
            .where { SeqSetsTable.seqSetDOI.isNotNull() }
            .associate { it[SeqSetsTable.seqSetDOI]!! to (it[SeqSetsTable.seqSetId] to it[SeqSetsTable.seqSetVersion]) }

        // Citation sources matched with at least one seqSet present in the database
        val matchedSources = citationSources.filter { source ->
            source.seqSetDOIs.any { it in doiToSeqSet }
        }

        // Map of matched sources to their seqSet DOIs
        val matchedSourceToSeqSetDOIs = matchedSources.associate { it.source.sourceDOI to it.seqSetDOIs }

        // Upsert matched citation sources based on their DOI
        // Build entries for the join table from the returned source DOIs + primary keys
        val joinEntries = SeqSetCitationSourceTable
            .batchUpsert(matchedSources, SeqSetCitationSourceTable.sourceDOI) {
                this[SeqSetCitationSourceTable.sourceDOI] = it.source.sourceDOI
                this[SeqSetCitationSourceTable.origin] = CitationOrigin.CROSSREF
                this[SeqSetCitationSourceTable.title] = it.source.title
                this[SeqSetCitationSourceTable.year] = it.source.year
                this[SeqSetCitationSourceTable.contributors] = it.source.contributors
                this[SeqSetCitationSourceTable.journal] = it.source.journal
            }
            .flatMap { result ->
                val citationSourceId = result[SeqSetCitationSourceTable.citationSourceId]
                val seqSetDOIs = matchedSourceToSeqSetDOIs.getValue(result[SeqSetCitationSourceTable.sourceDOI])
                seqSetDOIs.mapNotNull { doi ->
                    doiToSeqSet[doi]?.let { (seqSetId, version) ->
                        SeqSetToCitationSourceEntry(citationSourceId, seqSetId, version)
                    }
                }
            }

        // Insert entries in the join table
        SeqSetToCitationSourceTable.batchInsert(
            joinEntries,
            ignore = true,
            shouldReturnGeneratedValues = false,
        ) { (citationSourceId, seqSetId, seqSetVersion) ->
            this[SeqSetToCitationSourceTable.citationSourceId] = citationSourceId
            this[SeqSetToCitationSourceTable.seqSetId] = seqSetId
            this[SeqSetToCitationSourceTable.seqSetVersion] = seqSetVersion
        }

        // Return upserted citation sources
        return CitationSourcesUpdateResult(matchedSources.mapTo(mutableSetOf()) { it.source.sourceDOI })
    }

    fun getSeqSetCitations(seqSetId: String, version: Long? = null): List<CitationSource> {
        log.info { "Get seqSet citations for seqSetId $seqSetId, version $version" }

        val seqSet = getSeqSet(seqSetId, version)

        return SeqSetToCitationSourceTable.innerJoin(
            SeqSetCitationSourceTable,
        ).selectAll()
            .where {
                (SeqSetToCitationSourceTable.seqSetId eq seqSet.seqSetId) and
                    (SeqSetToCitationSourceTable.seqSetVersion eq seqSet.seqSetVersion)
            }.orderBy(SeqSetCitationSourceTable.year to SortOrder.DESC).map { it.toCitationSource() }
    }

    fun getSequenceCitations(accession: String, version: Long? = null): List<SequenceCitation> {
        log.info { "Get sequence citations for accession ${accession}${version?.let { ", version $it" } ?: ""}" }

        // If a version is provided, return citations pinned to that exact accession and version
        // Otherwise, return all citations for the accession, regardless of version, including unversioned
        val accessionQuery: Op<Boolean> = if (version != null) {
            (SeqSetRecordsTable.accession eq accession) and (SeqSetRecordsTable.version eq version)
        } else {
            SeqSetRecordsTable.accession eq accession
        }

        return SeqSetCitationSourceTable.innerJoin(
            SeqSetToCitationSourceTable,
        ).innerJoin(
            SeqSetsTable,
        ).innerJoin(SeqSetRecordsTable).selectAll()
            .where { accessionQuery }
            .orderBy(
                SeqSetCitationSourceTable.year to SortOrder.DESC,
                SeqSetCitationSourceTable.citationSourceId to SortOrder.DESC,
            )
            .groupBy { it[SeqSetCitationSourceTable.citationSourceId] }
            .map { (_, rows) ->
                val first = rows.first()
                SequenceCitation(
                    source = first.toCitationSource(),
                    seqSets = rows.map {
                        SeqSetCitingSequence(
                            seqSetId = it[SeqSetsTable.seqSetId],
                            seqSetVersion = it[SeqSetsTable.seqSetVersion],
                            accession = AccessionWithOptionalVersion(
                                it[SeqSetRecordsTable.accession],
                                it[SeqSetRecordsTable.version],
                            ).display(),
                        )
                    },
                )
            }
    }

    fun getAllSeqSetCitations(): List<AdminSeqSetCitation> {
        log.info { "Get all seqSet citations" }

        return SeqSetCitationSourceTable.innerJoin(
            SeqSetToCitationSourceTable,
        ).innerJoin(
            SeqSetsTable,
        ).selectAll()
            .orderBy(
                SeqSetCitationSourceTable.year to SortOrder.DESC,
                SeqSetCitationSourceTable.citationSourceId to SortOrder.DESC,
            )
            .groupBy { it[SeqSetCitationSourceTable.citationSourceId] }
            .map { (_, rows) ->
                val first = rows.first()
                AdminSeqSetCitation(
                    source = first.toCitationSource(),
                    seqSets = rows.map { it.toSeqSet() },
                    origin = first[SeqSetCitationSourceTable.origin],
                )
            }
    }

    fun addCuratedCitation(request: AddSeqSetCitationRequest): AdminSeqSetCitation {
        log.info { "Add curated seqSet citation ${request.source.sourceDOI}" }

        if (request.source.sourceDOI.isBlank()) {
            throw UnprocessableEntityException("Citation source DOI must not be empty")
        }
        if (request.source.title.isBlank()) {
            throw UnprocessableEntityException("Citation source title must not be empty")
        }
        if (request.seqSetAccessionVersions.isEmpty()) {
            throw UnprocessableEntityException("At least one cited SeqSet must be provided")
        }

        val existingOrigin = SeqSetCitationSourceTable
            .select(SeqSetCitationSourceTable.origin)
            .where { SeqSetCitationSourceTable.sourceDOI eq request.source.sourceDOI }
            .singleOrNull()
            ?.get(SeqSetCitationSourceTable.origin)
        if (existingOrigin == CitationOrigin.CROSSREF) {
            throw UnprocessableEntityException(
                "Citation source ${request.source.sourceDOI} was discovered via CrossRef and cannot be modified manually",
            )
        }

        val accessionVersions = request.seqSetAccessionVersions.map { AccessionVersion.fromString(it) }

        val existingSeqSets = SeqSetsTable
            .select(SeqSetsTable.seqSetId, SeqSetsTable.seqSetVersion, SeqSetsTable.name, SeqSetsTable.seqSetDOI)
            .where {
                Pair(SeqSetsTable.seqSetId, SeqSetsTable.seqSetVersion) inList
                    accessionVersions.map { it.accession to it.version }
            }
            .associateBy { AccessionVersion(it[SeqSetsTable.seqSetId], it[SeqSetsTable.seqSetVersion]) }

        val missing = accessionVersions.filterNot { it in existingSeqSets }
        if (missing.isNotEmpty()) {
            throw NotFoundException(
                "The following SeqSets do not exist: ${missing.joinToString(", ") { it.displayAccessionVersion() }}",
            )
        }

        val citationSourceId = SeqSetCitationSourceTable
            .batchUpsert(listOf(request.source), SeqSetCitationSourceTable.sourceDOI) {
                this[SeqSetCitationSourceTable.sourceDOI] = it.sourceDOI
                this[SeqSetCitationSourceTable.origin] = CitationOrigin.CURATED
                this[SeqSetCitationSourceTable.title] = it.title
                this[SeqSetCitationSourceTable.year] = it.year
                this[SeqSetCitationSourceTable.contributors] = it.contributors
                this[SeqSetCitationSourceTable.journal] = it.journal
            }
            .single()[SeqSetCitationSourceTable.citationSourceId]

        SeqSetToCitationSourceTable.batchInsert(
            accessionVersions,
            ignore = true,
            shouldReturnGeneratedValues = false,
        ) { accessionVersion ->
            this[SeqSetToCitationSourceTable.citationSourceId] = citationSourceId
            this[SeqSetToCitationSourceTable.seqSetId] = accessionVersion.accession
            this[SeqSetToCitationSourceTable.seqSetVersion] = accessionVersion.version
        }

        val linkedSeqSets = SeqSetToCitationSourceTable
            .innerJoin(SeqSetsTable)
            .selectAll()
            .where { SeqSetToCitationSourceTable.citationSourceId eq citationSourceId }
            .map { it.toSeqSet() }

        return AdminSeqSetCitation(
            source = request.source,
            seqSets = linkedSeqSets,
            origin = CitationOrigin.CURATED,
        )
    }

    fun deleteCuratedCitation(sourceDOI: String) {
        log.info { "Delete curated seqSet citation $sourceDOI" }

        val citationSource = SeqSetCitationSourceTable
            .selectAll()
            .where { SeqSetCitationSourceTable.sourceDOI eq sourceDOI }
            .singleOrNull()
            ?: throw NotFoundException("Citation source $sourceDOI does not exist")

        if (citationSource[SeqSetCitationSourceTable.origin] != CitationOrigin.CURATED) {
            throw UnprocessableEntityException(
                "Citation source $sourceDOI was not manually curated and cannot be deleted",
            )
        }

        SeqSetCitationSourceTable.deleteWhere { SeqSetCitationSourceTable.sourceDOI eq sourceDOI }
    }

    fun validateSeqSetRecords(seqSetRecords: List<SubmittedSeqSetRecord>) {
        if (seqSetRecords.isEmpty()) {
            throw UnprocessableEntityException(
                "No accessions provided. In order to create a SeqSet you must provide at least one accession.",
            )
        }

        val uniqueAccessions = seqSetRecords.map { it.accession }.toSet()
        if (uniqueAccessions.size != seqSetRecords.size) {
            val duplicateAccessions = seqSetRecords
                .groupingBy { it.accession }
                .eachCount()
                .filter { it.value > 1 }
                .keys
            throw UnprocessableEntityException(
                "SeqSet must not contain duplicate accessions. " +
                    "The following accessions appear at least twice: ${duplicateAccessions.joinToString(", ")}",
            )
        }

        // If users don't provide version, we require that at least version 1 is released
        // If we check the latest version instead, that accessionVersion might exist (unknown to user) but not be released yet
        val accessionVersionsToCheck = seqSetRecords
            .map { AccessionWithOptionalVersion.parse(it.accession) }
            .map { AccessionVersion(it.accession, it.version ?: 1) }
            .distinct()

        for (chunk in accessionVersionsToCheck.chunked(1000)) {
            accessionPreconditionValidator.validate {
                thatAccessionVersionsExist(chunk)
                    .andThatSequenceEntriesAreInStates(listOf(APPROVED_FOR_RELEASE))
            }
        }
    }

    private fun validateUserIsCreator(username: String, seqSetId: String, version: Long? = null) {
        val query = SeqSetsTable
            .select(SeqSetsTable.createdBy)
            .where { SeqSetsTable.seqSetId eq seqSetId }

        if (version != null) {
            query.andWhere { SeqSetsTable.seqSetVersion eq version }
        }

        val creators = query.map { it[SeqSetsTable.createdBy] }

        if (creators.isEmpty()) {
            throw seqSetNotFound(seqSetId, version)
        }
        if (creators.any { it != username }) {
            throw ForbiddenException("User $username is not the creator of SeqSet $seqSetId. Action not allowed.")
        }
    }

    private fun seqSetNotFound(seqSetId: String, version: Long? = null) =
        NotFoundException("SeqSet $seqSetId${version?.let { ", version $it" } ?: ""} does not exist")

    private fun validateSeqSetFields(seqSet: SubmittedSeqSet) {
        val violations = validator.validate(seqSet)
        if (violations.isNotEmpty()) {
            throw UnprocessableEntityException(
                violations.map { "${it.propertyPath}: ${it.message}" }.sorted().joinToString("; "),
            )
        }
    }

    fun validateUpdateSeqSetHasChanges(
        oldSeqSet: SeqSet,
        oldSeqSetRecords: List<SeqSetRecord>,
        newSeqSet: SubmittedSeqSet,
    ) {
        val newRecords = newSeqSet.records.map { SeqSetRecord(it.accession, it.isFocal) }

        if (oldSeqSet.name == newSeqSet.name &&
            oldSeqSet.description.orEmpty() == newSeqSet.description.orEmpty() &&
            oldSeqSetRecords.toSet() == newRecords.toSet()
        ) {
            throw UnprocessableEntityException("SeqSet update must contain at least one change")
        }
    }

    fun getSeqSetAuthor(seqSetId: String, version: Long? = null): AuthorProfile =
        getAuthorProfile(getSeqSet(seqSetId, version).createdBy)

    fun getAuthorProfile(username: String): AuthorProfile {
        val keycloakUser = keycloakAdapter.getUsersWithName(username).firstOrNull()
            ?: throw NotFoundException("Author profile $username does not exist")

        return transformKeycloakUserToAuthorProfile(keycloakUser)
    }

    fun transformKeycloakUserToAuthorProfile(keycloakUser: UserRepresentation): AuthorProfile {
        val emailDomain = keycloakUser.email?.substringAfterLast("@") ?: ""
        return AuthorProfile(
            keycloakUser.username,
            keycloakUser.firstName,
            keycloakUser.lastName,
            emailDomain,
            keycloakUser.attributes["university"]?.firstOrNull(),
        )
    }
}
