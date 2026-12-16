package org.loculus.backend.api.v0.submission

import com.fasterxml.jackson.databind.JsonNode
import com.ninjasquad.springmockk.MockkBean
import io.mockk.every
import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.LocalTime
import kotlinx.datetime.minus
import kotlinx.datetime.plus
import kotlinx.datetime.toInstant
import org.hamcrest.MatcherAssert.assertThat
import org.hamcrest.Matchers.containsInAnyOrder
import org.hamcrest.Matchers.empty
import org.hamcrest.Matchers.equalTo
import org.hamcrest.Matchers.hasSize
import org.hamcrest.Matchers.not
import org.hamcrest.Matchers.notNullValue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.keycloak.representations.idm.UserRepresentation
import org.loculus.backend.api.v0.datauseterms.DataUseTermsControllerClient
import org.loculus.backend.api.v0.groups.GroupManagementControllerClient
import org.loculus.backend.api.v0.groups.andGetGroupId
import org.loculus.backend.api.v0.submission.GetReleasedDataEndpointWithDataUseTermsUrlTest.GetReleasedDataEndpointWithDataUseTermsUrlTestConfig
import org.loculus.backend.api.v0.submission.SubmitFiles.DefaultFiles.NUMBER_OF_SEQUENCES
import org.loculus.backend.service.KeycloakAdapter
import org.loculus.backend.service.submission.ReleasedDataChangesCursor
import org.loculus.backend.service.submission.ReleasedDataChangesService
import org.loculus.backend.testutil.DEFAULT_GROUP
import org.loculus.backend.testutil.DEFAULT_GROUP_CHANGED
import org.loculus.backend.testutil.EndpointTest
import org.loculus.backend.testutil.OTHER_ORGANISM
import org.loculus.backend.testutil.dateMonthsFromNow
import org.loculus.backend.testutil.expectNdjsonAndGetContent
import org.loculus.backend.testutil.jwtForDefaultUser
import org.loculus.backend.types.DataUseTerms
import org.loculus.backend.types.DataUseTermsChangeRequest
import org.loculus.backend.utils.DateProvider
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.context.annotation.Import
import org.springframework.http.HttpHeaders.ETAG
import org.springframework.test.context.TestPropertySource
import org.springframework.test.web.servlet.ResultActions
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.header
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status

private const val CURSOR_HEADER = "x-changes-cursor"
private val FAR_FUTURE = LocalDateTime(2100, 1, 1, 0, 0)

/**
 * Plays the part of a consumer such as the SILO importer: keeps the released data in memory, keyed by
 * accession version, and keeps it up to date with get-released-data-changes.
 */
class ReleasedDataMirror(private val client: SubmissionControllerClient) {
    val records = mutableMapOf<String, JsonNode>()
    lateinit var cursor: String

    /** Accessions of the last applied changes, including removed ones. */
    var lastChangedAccessions: Set<String> = emptySet()

    fun fullDownload() {
        val response = client.getReleasedData()
        val lines = response.expectNdjsonAndGetContent<JsonNode>()
        cursor = response.cursor()
        records.clear()
        lines.forEach { records[it.accessionVersion()] = it }
    }

    fun applyChanges() {
        val response = client.getReleasedDataChanges(since = cursor)
        val lines = response.expectNdjsonAndGetContent<JsonNode>()
        val totalRecords = response.andReturn().response.getHeader("x-total-records")!!.toInt()

        val (removed, changed) = lines.partition { it.has("removedAccession") }
        val changedAccessions =
            changed.map { it["metadata"]["accession"].textValue() }.toSet() +
                removed.map { it["removedAccession"].textValue() }

        records.values.removeIf { it["metadata"]["accession"].textValue() in changedAccessions }
        changed.forEach { records[it.accessionVersion()] = it }

        assertThat("x-total-records", records.size, equalTo(totalRecords))
        lastChangedAccessions = changedAccessions
        cursor = response.cursor()
    }

    fun assertMatchesFullDownload() {
        val expected = client.getReleasedData().expectNdjsonAndGetContent<JsonNode>()
            .associateBy { it.accessionVersion() }
        assertThat(records.keys, equalTo(expected.keys))
        expected.forEach { (accessionVersion, record) ->
            assertThat(accessionVersion, records[accessionVersion], equalTo(record))
        }
    }

    private fun JsonNode.accessionVersion() = this["metadata"]["accessionVersion"].textValue()

    private fun ResultActions.cursor() = andReturn().response.getHeader(CURSOR_HEADER)!!
}

@EndpointTest
class GetReleasedDataChangesEndpointTest(
    @Autowired private val convenienceClient: SubmissionConvenienceClient,
    @Autowired private val submissionControllerClient: SubmissionControllerClient,
    @Autowired private val groupClient: GroupManagementControllerClient,
    @Autowired private val dataUseTermsClient: DataUseTermsControllerClient,
    @Autowired private val releasedDataChangesService: ReleasedDataChangesService,
) {
    @MockkBean
    lateinit var keycloakAdapter: KeycloakAdapter

    @BeforeEach
    fun setup() {
        every { keycloakAdapter.getUsersWithName(any()) } returns listOf(UserRepresentation())
    }

    @Test
    fun `get-released-data returns a cursor`() {
        submissionControllerClient.getReleasedData()
            .andExpect(status().isOk)
            .andExpect(header().string(CURSOR_HEADER, notNullValue()))
    }

    @Test
    fun `GIVEN no changes since the cursor THEN returns no records`() {
        convenienceClient.prepareDefaultSequenceEntriesToApprovedForRelease()
        val mirror = ReleasedDataMirror(submissionControllerClient)
        mirror.fullDownload()

        mirror.applyChanges()

        assertThat(mirror.lastChangedAccessions, empty())
        assertThat(mirror.records.values, hasSize(NUMBER_OF_SEQUENCES))
    }

    @Test
    fun `GIVEN a sequence of changes THEN applying the changes gives the same data as a full download`() {
        val groupId = groupClient.createNewGroup(group = DEFAULT_GROUP, jwt = jwtForDefaultUser)
            .andExpect(status().isOk)
            .andGetGroupId()
        val released = convenienceClient.prepareDefaultSequenceEntriesToApprovedForRelease(
            groupId = groupId,
            dataUseTerms = DataUseTerms.Restricted(dateMonthsFromNow(6)),
        )
        val accessions = released.map { it.accession }

        val mirror = ReleasedDataMirror(submissionControllerClient)
        mirror.fullDownload()
        mirror.assertMatchesFullDownload()

        // Release of a new version: the new versions and the old ones (now REVISED)
        convenienceClient.reviseAndProcessDefaultSequenceEntries(accessions)
        mirror.applyChanges()
        assertThat(mirror.lastChangedAccessions, containsInAnyOrder(*accessions.toTypedArray()))
        assertThat(mirror.records.values, hasSize(2 * NUMBER_OF_SEQUENCES))
        mirror.assertMatchesFullDownload()

        // Data use terms of one accession
        dataUseTermsClient.changeDataUseTerms(
            DataUseTermsChangeRequest(listOf(accessions[3]), DataUseTerms.Open),
        ).andExpect(status().isNoContent)
        mirror.applyChanges()
        assertThat(mirror.lastChangedAccessions, containsInAnyOrder(accessions[3]))
        mirror.assertMatchesFullDownload()

        // Group renamed: every record of the group
        groupClient.updateGroup(groupId = groupId, group = DEFAULT_GROUP_CHANGED, jwt = jwtForDefaultUser)
            .andExpect(status().isOk)
        mirror.applyChanges()
        assertThat(mirror.lastChangedAccessions, hasSize(NUMBER_OF_SEQUENCES))
        mirror.assertMatchesFullDownload()

        // Nothing changed
        mirror.applyChanges()
        assertThat(mirror.lastChangedAccessions, empty())
        mirror.assertMatchesFullDownload()
    }

    @Test
    fun `GIVEN a revocation THEN applying the changes gives the same data as a full download`() {
        val released = convenienceClient.prepareDefaultSequenceEntriesToApprovedForRelease()
        val mirror = ReleasedDataMirror(submissionControllerClient)
        mirror.fullDownload()

        val revocations = convenienceClient.revokeSequenceEntries(listOf(released[0].accession))
        mirror.applyChanges()
        // Not released yet
        assertThat(mirror.lastChangedAccessions, empty())

        convenienceClient.approveProcessedSequenceEntries(revocations)
        mirror.applyChanges()
        assertThat(mirror.lastChangedAccessions, containsInAnyOrder(released[0].accession))
        mirror.assertMatchesFullDownload()
    }

    @Test
    fun `GIVEN a sequence entry of another organism changes THEN returns no records`() {
        convenienceClient.prepareDefaultSequenceEntriesToApprovedForRelease()
        val mirror = ReleasedDataMirror(submissionControllerClient)
        mirror.fullDownload()

        convenienceClient.prepareDefaultSequenceEntriesToApprovedForRelease(organism = OTHER_ORGANISM)
        mirror.applyChanges()

        assertThat(mirror.lastChangedAccessions, empty())
    }

    @Test
    fun `GIVEN the ETag did not change THEN returns 304`() {
        convenienceClient.prepareDefaultSequenceEntriesToApprovedForRelease()
        val response = submissionControllerClient.getReleasedData()
        val etag = response.andReturn().response.getHeader(ETAG)!!
        val cursor = response.andReturn().response.getHeader(CURSOR_HEADER)!!

        submissionControllerClient.getReleasedDataChanges(since = cursor, ifNoneMatch = etag)
            .andExpect(status().isNotModified)
    }

    @Test
    fun `GIVEN an invalid cursor THEN returns 400`() {
        submissionControllerClient.getReleasedDataChanges(since = "not-a-cursor")
            .andExpect(status().isBadRequest)
    }

    @Test
    fun `GIVEN a cursor of another pipeline version THEN returns 410`() {
        val cursor = currentCursor()
        val otherPipelineVersion = cursor.copy(pipelineVersion = cursor.pipelineVersion + 1).serialize()

        submissionControllerClient.getReleasedDataChanges(since = otherPipelineVersion)
            .andExpect(status().isGone)
    }

    @Test
    fun `GIVEN a cursor of another configuration THEN returns 410`() {
        val otherConfig = currentCursor().copy(configHash = "0000000000000000").serialize()

        submissionControllerClient.getReleasedDataChanges(since = otherConfig)
            .andExpect(status().isGone)
    }

    @Test
    fun `GIVEN changes after the cursor were deleted by the clean-up THEN returns 410`() {
        val released = convenienceClient.prepareDefaultSequenceEntriesToApprovedForRelease()
        val cursor = currentCursor().serialize()

        convenienceClient.reviseAndProcessDefaultSequenceEntries(released.map { it.accession })
        releasedDataChangesService.deleteChangesOlderThan(FAR_FUTURE)

        submissionControllerClient.getReleasedDataChanges(since = cursor)
            .andExpect(status().isGone)
    }

    @Test
    fun `GIVEN only changes before the cursor were deleted by the clean-up THEN the cursor stays valid`() {
        convenienceClient.prepareDefaultSequenceEntriesToApprovedForRelease()
        val cursor = currentCursor().serialize()

        releasedDataChangesService.deleteChangesOlderThan(FAR_FUTURE)

        submissionControllerClient.getReleasedDataChanges(since = cursor)
            .andExpect(status().isOk)
    }

    private fun currentCursor(): ReleasedDataChangesCursor = ReleasedDataChangesCursor.parse(
        submissionControllerClient.getReleasedData().andReturn().response.getHeader(CURSOR_HEADER)!!,
    )!!
}

@EndpointTest
@Import(GetReleasedDataEndpointWithDataUseTermsUrlTestConfig::class)
@TestPropertySource(properties = ["spring.main.allow-bean-definition-overriding=true"])
class GetReleasedDataChangesExpiringDataUseTermsTest(
    @Autowired private val convenienceClient: SubmissionConvenienceClient,
    @Autowired private val submissionControllerClient: SubmissionControllerClient,
    @Autowired private val dateProvider: DateProvider,
    @Autowired private val releasedDataChangesService: ReleasedDataChangesService,
) {
    @Test
    fun `GIVEN restricted data use terms expire THEN the expiry job writes them to the changes`() {
        every { dateProvider.getCurrentInstant() } answers { callOriginal() }
        val restrictedUntil = dateMonthsFromNow(3)
        val accessions = convenienceClient.prepareDefaultSequenceEntriesToApprovedForRelease(
            dataUseTerms = DataUseTerms.Restricted(restrictedUntil),
        ).map { it.accession }

        every { dateProvider.getCurrentInstant() } answers { startOf(restrictedUntil.minus(1, DateTimeUnit.DAY)) }
        assertThat(releasedDataChangesService.recordExpiredDataUseTerms(), equalTo(0L))
        val mirror = ReleasedDataMirror(submissionControllerClient)
        mirror.fullDownload()
        assertThat(mirror.dataUseTerms(), equalTo(setOf("RESTRICTED")))

        // The terms expire on restrictedUntil itself. Until the job runs, the changes do not show it yet.
        every { dateProvider.getCurrentInstant() } answers { startOf(restrictedUntil) }
        mirror.applyChanges()
        assertThat(mirror.lastChangedAccessions, empty())
        val etagBeforeJob = submissionControllerClient.getReleasedData().andReturn().response.getHeader(ETAG)!!

        assertThat(releasedDataChangesService.recordExpiredDataUseTerms(), equalTo(accessions.size.toLong()))

        val etagAfterJob = submissionControllerClient.getReleasedData().andReturn().response.getHeader(ETAG)!!
        assertThat(etagAfterJob, not(equalTo(etagBeforeJob)))
        mirror.applyChanges()
        assertThat(mirror.lastChangedAccessions, containsInAnyOrder(*accessions.toTypedArray()))
        assertThat(mirror.dataUseTerms(), equalTo(setOf("OPEN")))
        mirror.assertMatchesFullDownload()

        // Each expiry is written once
        assertThat(releasedDataChangesService.recordExpiredDataUseTerms(), equalTo(0L))
        every { dateProvider.getCurrentInstant() } answers { startOf(restrictedUntil.plus(1, DateTimeUnit.DAY)) }
        assertThat(releasedDataChangesService.recordExpiredDataUseTerms(), equalTo(0L))
    }

    private fun ReleasedDataMirror.dataUseTerms() =
        records.values.map { it["metadata"]["dataUseTerms"].textValue() }.toSet()

    private fun startOf(date: LocalDate) =
        LocalDateTime(date = date, time = LocalTime.fromSecondOfDay(0)).toInstant(DateProvider.timeZone)
}
