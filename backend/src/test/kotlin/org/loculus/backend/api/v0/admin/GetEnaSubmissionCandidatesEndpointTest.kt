package org.loculus.backend.api.v0.admin

import com.fasterxml.jackson.databind.node.TextNode
import com.ninjasquad.springmockk.MockkBean
import io.mockk.every
import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.plus
import org.hamcrest.Matchers.containsInAnyOrder
import org.hamcrest.Matchers.equalTo
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.keycloak.representations.idm.UserRepresentation
import org.loculus.backend.api.v0.groups.GroupManagementControllerClient
import org.loculus.backend.api.v0.groups.andGetGroupId
import org.loculus.backend.api.v0.submission.PreparedExternalMetadata
import org.loculus.backend.api.v0.submission.PreparedOtherExternalMetadata
import org.loculus.backend.api.v0.submission.PreparedProcessedData
import org.loculus.backend.api.v0.submission.SubmissionControllerClient
import org.loculus.backend.api.v0.submission.SubmissionConvenienceClient
import org.loculus.backend.api.v0.submission.SubmitFiles.DefaultFiles.NUMBER_OF_SEQUENCES
import org.loculus.backend.service.KeycloakAdapter
import org.loculus.backend.service.submission.EnaSuppressedListService
import org.loculus.backend.service.submission.INSDC_INGEST_GROUP_ID
import org.loculus.backend.testutil.DEFAULT_GROUP
import org.loculus.backend.testutil.DEFAULT_ORGANISM
import org.loculus.backend.testutil.EndpointTest
import org.loculus.backend.testutil.OTHER_ORGANISM
import org.loculus.backend.testutil.expectUnauthorizedResponse
import org.loculus.backend.testutil.jwtForDefaultUser
import org.loculus.backend.testutil.jwtForExternalMetadataUpdatePipeline
import org.loculus.backend.testutil.jwtForSuperUser
import org.loculus.backend.testutil.withAuth
import org.loculus.backend.types.AccessionVersion
import org.loculus.backend.types.AccessionVersionInterface
import org.loculus.backend.types.DataUseTerms
import org.loculus.backend.types.ExternalSubmittedData
import org.loculus.backend.utils.DateProvider
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.ResultActions
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status

@EndpointTest
class GetEnaSubmissionCandidatesEndpointTest(
    @Autowired private val mockMvc: MockMvc,
    @Autowired private val convenienceClient: SubmissionConvenienceClient,
    @Autowired private val submissionControllerClient: SubmissionControllerClient,
    @Autowired private val groupClient: GroupManagementControllerClient,
    @Autowired private val dateProvider: DateProvider,
) {
    @MockkBean
    lateinit var keycloakAdapter: KeycloakAdapter

    @MockkBean
    lateinit var enaSuppressedListService: EnaSuppressedListService

    private var ingestGroupId = 0
    private var groupId = 0

    @BeforeEach
    fun setup() {
        every { keycloakAdapter.getUsersWithName(any()) } returns listOf(UserRepresentation())
        every { enaSuppressedListService.getSuppressedAccessionVersions() } returns emptyList()
        ingestGroupId = createGroup()
        check(ingestGroupId == INSDC_INGEST_GROUP_ID)
        groupId = createGroup()
    }

    @Test
    fun `GIVEN no superuser THEN access is denied`() {
        expectUnauthorizedResponse { getCandidates(jwt = it) }
        getCandidates(jwt = jwtForDefaultUser).andExpect(status().isForbidden)
    }

    @Test
    fun `GIVEN external metadata updater THEN access is allowed`() {
        getCandidates(jwt = jwtForExternalMetadataUpdatePipeline).andExpect(status().isOk)
    }

    @Test
    fun `GIVEN invalid parameters THEN returns bad request`() {
        getCandidates(size = 101).andExpect(status().isBadRequest)
        getCandidates(page = -1).andExpect(status().isBadRequest)
    }

    @Test
    fun `GIVEN released entries THEN returns them in the format of the ena-deposition pod`() {
        val entry = release().first()
        val path = "\$.entries['${entry.displayAccessionVersion()}']"

        getCandidates()
            .andExpect(status().isOk)
            .andExpect(jsonPath("\$.totalCount", equalTo(NUMBER_OF_SEQUENCES)))
            .andExpect(jsonPath("$path.organism", equalTo(DEFAULT_ORGANISM)))
            .andExpect(jsonPath("$path.metadata.accessionVersion", equalTo(entry.displayAccessionVersion())))
            .andExpect(jsonPath("$path.metadata.groupId", equalTo(groupId)))
            .andExpect(jsonPath("$path.metadata.versionStatus", equalTo("LATEST_VERSION")))
            .andExpect(jsonPath("$path.unalignedNucleotideSequences.main", equalTo("NNACTGNN")))

        getCandidates(organism = OTHER_ORGANISM).expectCandidates(emptyList())
    }

    @Test
    fun `GIVEN more entries than the page size THEN returns every entry on exactly one page`() {
        val entries = release()
        val lastPageSize = NUMBER_OF_SEQUENCES - 6

        getCandidates(page = 0, size = 6).expectCandidates(entries.take(6), totalCount = NUMBER_OF_SEQUENCES)
        getCandidates(page = 1, size = 6)
            .expectCandidates(entries.takeLast(lastPageSize), totalCount = NUMBER_OF_SEQUENCES)
    }

    @Test
    fun `GIVEN ingested, restricted or unreleased entries THEN does not return them`() {
        release(groupId = ingestGroupId)
        val restrictedUntil = dateProvider.getCurrentDate().plus(1, DateTimeUnit.MONTH)
        release(dataUseTerms = DataUseTerms.Restricted(restrictedUntil))
        convenienceClient.submitDefaultFiles(groupId = groupId)

        getCandidates().expectCandidates(emptyList())
    }

    @Test
    fun `GIVEN a revocation THEN returns the entry until the revocation is released`() {
        val entries = release()
        val revocations = convenienceClient.revokeSequenceEntries(entries.map { it.accession })
        getCandidates().expectCandidates(entries)

        convenienceClient.approveProcessedSequenceEntries(revocations)
        getCandidates().expectCandidates(emptyList())
    }

    @Test
    fun `GIVEN version-scoped ENA metadata THEN returns the entry again once it is revised`() {
        val entries = release()
        val accession = entries.first().accession
        submissionControllerClient
            .submitExternalMetadata(PreparedExternalMetadata.successfullySubmitted(accession, version = 1))
            .andExpect(status().isNoContent)
        getCandidates().expectCandidates(entries.drop(1))

        convenienceClient.reviseAndProcessDefaultSequenceEntries(listOf(accession))
        getCandidates().expectCandidates(entries.drop(1) + AccessionVersion(accession, 2))
    }

    @Test
    fun `GIVEN empty version-scoped ENA metadata THEN does not return the entry`() {
        val entries = release()
        val entry = entries.first()
        submissionControllerClient
            .submitExternalMetadata(ExternalSubmittedData(entry.accession, entry.version, emptyMap()))
            .andExpect(status().isNoContent)

        getCandidates().expectCandidates(entries.drop(1))
    }

    @Test
    fun `GIVEN accession-scoped ENA metadata or metadata of another updater THEN still returns the entry`() {
        val entries = release()
        val accession = entries.first().accession
        submissionControllerClient
            .submitExternalMetadata(PreparedExternalMetadata.successfullySubmitted(accession, version = null))
            .andExpect(status().isNoContent)
        submissionControllerClient
            .submitExternalMetadata(
                PreparedOtherExternalMetadata.successfullySubmitted(accession),
                externalMetadataUpdater = "other_db",
            )
            .andExpect(status().isNoContent)

        getCandidates()
            .expectCandidates(entries)
            .expectFlagged(emptyList())
    }

    @Test
    fun `GIVEN ENA metadata provided by the submitter THEN flags the entry`() {
        convenienceClient.submitDefaultFiles(groupId = groupId)
        val entries = convenienceClient.extractUnprocessedData().map { AccessionVersion(it.accession, it.version) }
        val processedData = entries.map { PreparedProcessedData.successfullyProcessed(it.accession, it.version) }
        val withEnaMetadata = processedData.first().let {
            it.copy(
                data = it.data.copy(metadata = it.data.metadata + ("insdcAccessionFull" to TextNode("GENBANK1.1"))),
            )
        }
        convenienceClient.submitProcessedData(listOf(withEnaMetadata) + processedData.drop(1))
        convenienceClient.approveProcessedSequenceEntries(entries)

        getCandidates()
            .expectCandidates(entries)
            .expectFlagged(entries.take(1))
    }

    @Test
    fun `GIVEN suppressed entries THEN neither returns nor counts them`() {
        val entries = release()
        every { enaSuppressedListService.getSuppressedAccessionVersions() } returns listOf(
            AccessionVersion(entries[0].accession, entries[0].version),
            AccessionVersion(entries[1].accession, entries[1].version + 1),
        )

        getCandidates().expectCandidates(entries.drop(1))
    }

    private fun createGroup() = groupClient.createNewGroup(group = DEFAULT_GROUP, jwt = jwtForDefaultUser)
        .andExpect(status().isOk)
        .andGetGroupId()

    private fun release(groupId: Int = this.groupId, dataUseTerms: DataUseTerms = DataUseTerms.Open) =
        convenienceClient.prepareDefaultSequenceEntriesToApprovedForRelease(
            groupId = groupId,
            dataUseTerms = dataUseTerms,
        ).sortedBy { it.accession }

    private fun getCandidates(
        organism: String = DEFAULT_ORGANISM,
        page: Int = 0,
        size: Int = 100,
        jwt: String? = jwtForSuperUser,
    ): ResultActions = mockMvc.perform(
        get("/admin/get-ena-submission-candidates")
            .param("organism", organism)
            .param("page", page.toString())
            .param("size", size.toString())
            .withAuth(jwt),
    )

    private fun ResultActions.expectCandidates(
        expected: List<AccessionVersionInterface>,
        totalCount: Int = expected.size,
    ) = andExpect(status().isOk)
        .andExpect(jsonPath("\$.totalCount", equalTo(totalCount)))
        .andExpect(
            jsonPath(
                "\$.entries.keys()",
                containsInAnyOrder(*expected.map { it.displayAccessionVersion() }.toTypedArray()),
            ),
        )

    private fun ResultActions.expectFlagged(expected: List<AccessionVersionInterface>) = andExpect(
        jsonPath(
            "\$.entries[*][?(@.hasSubmitterProvidedEnaMetadata == true)].metadata.accessionVersion",
            containsInAnyOrder(*expected.map { it.displayAccessionVersion() }.toTypedArray()),
        ),
    )
}
