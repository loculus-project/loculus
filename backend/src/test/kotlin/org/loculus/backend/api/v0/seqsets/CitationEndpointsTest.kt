package org.loculus.backend.api.v0.seqsets

import com.jayway.jsonpath.JsonPath
import com.ninjasquad.springmockk.MockkBean
import io.mockk.every
import org.hamcrest.CoreMatchers.containsString
import org.hamcrest.Matchers.containsInAnyOrder
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.MethodSource
import org.loculus.backend.service.crossref.CrossRefCitedByResult
import org.loculus.backend.service.crossref.CrossRefService
import org.loculus.backend.service.scheduler.TASK_LOCK_TABLE_NAME
import org.loculus.backend.service.seqsetcitations.SeqSetCrossRefCitationsTask
import org.loculus.backend.service.submission.AccessionPreconditionValidator
import org.loculus.backend.testutil.EndpointTest
import org.loculus.backend.testutil.jwtForDefaultUser
import org.loculus.backend.types.CitationContributor
import org.loculus.backend.types.CitationSource
import org.loculus.backend.types.SeqSetCitationSource
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.http.MediaType
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.content
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status

@EndpointTest
class CitationEndpointsTest(
    @Autowired private val client: SeqSetCitationsControllerClient,
    @Autowired private val seqSetCrossRefCitationsTask: SeqSetCrossRefCitationsTask,
) {
    @MockkBean
    lateinit var accessionPreconditionValidator: AccessionPreconditionValidator

    @MockkBean
    lateinit var crossRefService: CrossRefService

    @BeforeEach
    fun setup() {
        every { accessionPreconditionValidator.validate(any()) } returns Unit
        every { crossRefService.doiPrefix } returns MOCK_DOI_PREFIX
        every { crossRefService.isActive } returns true
        every { crossRefService.isWriteEnabled } returns true
        every { crossRefService.generateCrossRefXML(any()) } returns "<doi_batch/>"
        every { crossRefService.postCrossRefXML(any()) } returns "Crossref API response"
    }

    @Test
    fun `WHEN calling get seqSet citations of non-existing seqSet THEN returns not found`() {
        client.getSeqSetCitations()
            .andExpect(status().isNotFound)
    }

    @Test
    fun `WHEN calling get seqSet citations for seqSet with crossref citations THEN returns citations`() {
        val seqSetResult = client.createSeqSet()
            .andExpect(status().isOk)
            .andExpect(content().contentType(MediaType.APPLICATION_JSON_VALUE))
            .andExpect(jsonPath("\$.seqSetId").isString)
            .andExpect(jsonPath("\$.seqSetVersion").value(1))
            .andReturn()

        val seqSetId = JsonPath.read<String>(seqSetResult.response.contentAsString, "$.seqSetId")
        val seqSetVersion = JsonPath.read<Int>(seqSetResult.response.contentAsString, "$.seqSetVersion").toLong()
        client.createSeqSetDOI(seqSetId = seqSetId, seqSetVersion = seqSetVersion)
            .andExpect(status().isOk)

        // Simulate running the task and adding a citation source
        val seqSetDOI = "${MOCK_DOI_PREFIX}/$seqSetId.$seqSetVersion"
        val seqSetCitationSource = SeqSetCitationSource(
            CitationSource(
                sourceDOI = "10.5678/citing-paper",
                title = "A paper citing the seqSet",
                year = 2024,
                contributors = listOf(CitationContributor(givenName = "Jane", surname = "Doe")),
            ),
            seqSetDOIs = setOf(seqSetDOI),
        )
        every { crossRefService.getCrossRefCitedBy(MOCK_DOI_PREFIX) } returns
            CrossRefCitedByResult(listOf(seqSetCitationSource), emptyList())
        seqSetCrossRefCitationsTask.task()

        client.getSeqSetCitations(seqSetId = seqSetId, seqSetVersion = seqSetVersion)
            .andExpect(status().isOk)
            .andExpect(content().contentType(MediaType.APPLICATION_JSON_VALUE))
            .andExpect(jsonPath("\$").isArray)
            .andExpect(jsonPath("\$[0].source.sourceDOI").value(seqSetCitationSource.source.sourceDOI))
            .andExpect(jsonPath("\$[0].source.title").value(seqSetCitationSource.source.title))
            .andExpect(jsonPath("\$[0].source.year").value(seqSetCitationSource.source.year))
            .andExpect(
                jsonPath(
                    "\$[0].source.contributors[0].givenName",
                ).value(seqSetCitationSource.source.contributors[0].givenName),
            )
            .andExpect(
                jsonPath(
                    "\$[0].source.contributors[0].surname",
                ).value(seqSetCitationSource.source.contributors[0].surname),
            )

        client.deleteSeqSet(seqSetId, seqSetVersion)
            .andExpect(status().isUnprocessableContent)
            .andExpect(content().contentType(MediaType.APPLICATION_PROBLEM_JSON))
            .andExpect(
                jsonPath(
                    "\$.detail",
                    containsString("SeqSet $seqSetId, version $seqSetVersion has a DOI and cannot be deleted"),
                ),
            )
    }

    @Test
    fun `WHEN getting sequence citations THEN returns citations with the citing seqSet and sequence accession`() {
        val seqSetResult = client.createSeqSet().andExpect(status().isOk).andReturn()
        val seqSetId = JsonPath.read<String>(seqSetResult.response.contentAsString, "$.seqSetId")
        val seqSetVersion = JsonPath.read<Int>(seqSetResult.response.contentAsString, "$.seqSetVersion").toLong()
        client.createSeqSetDOI(seqSetId = seqSetId, seqSetVersion = seqSetVersion)
            .andExpect(status().isOk)

        val seqSetCitationSource = SeqSetCitationSource(
            CitationSource(
                sourceDOI = "10.5678/citing-paper",
                title = "A paper citing the seqSet",
                year = 2024,
                contributors = listOf(CitationContributor(givenName = "Jane", surname = "Doe")),
            ),
            seqSetDOIs = setOf("${MOCK_DOI_PREFIX}/$seqSetId.$seqSetVersion"),
        )
        every { crossRefService.getCrossRefCitedBy(MOCK_DOI_PREFIX) } returns
            CrossRefCitedByResult(listOf(seqSetCitationSource), emptyList())
        seqSetCrossRefCitationsTask.task()

        client.getSequenceCitations(accession = MOCK_SEQ_ACCESSION, version = MOCK_SEQ_VERSION)
            .andExpect(status().isOk)
            .andExpect(content().contentType(MediaType.APPLICATION_JSON_VALUE))
            .andExpect(jsonPath("\$.length()").value(1))
            .andExpect(jsonPath("\$[0].source.sourceDOI").value(seqSetCitationSource.source.sourceDOI))
            .andExpect(jsonPath("\$[0].seqSets.length()").value(1))
            .andExpect(jsonPath("\$[0].seqSets[0].seqSetAccessionVersion").value("$seqSetId.$seqSetVersion"))
            .andExpect(jsonPath("\$[0].seqSets[0].sequenceAccession").value(MOCK_ACCESSION_VERSION))
    }

    @Test
    fun `WHEN getting all seqSet citations as non-superuser THEN returns forbidden`() {
        client.getAllSeqSetCitations(jwt = jwtForDefaultUser)
            .andExpect(status().isForbidden)
    }

    @Test
    fun `WHEN getting all seqSet citations without auth THEN returns unauthorized`() {
        client.getAllSeqSetCitations(jwt = null)
            .andExpect(status().isUnauthorized)
    }

    @Test
    fun `WHEN getting all seqSet citations THEN returns every citation with its cited seqSets`() {
        val seqSetResult = client.createSeqSet().andExpect(status().isOk).andReturn()
        val seqSetId = JsonPath.read<String>(seqSetResult.response.contentAsString, "$.seqSetId")
        val seqSetVersion = JsonPath.read<Int>(seqSetResult.response.contentAsString, "$.seqSetVersion").toLong()
        client.createSeqSetDOI(seqSetId = seqSetId, seqSetVersion = seqSetVersion)
            .andExpect(status().isOk)

        val seqSetDOI = "${MOCK_DOI_PREFIX}/$seqSetId.$seqSetVersion"
        val seqSetCitationSource = SeqSetCitationSource(
            CitationSource(
                sourceDOI = "10.5678/citing-paper",
                title = "A paper citing the seqSet",
                year = 2024,
                contributors = listOf(CitationContributor(givenName = "Jane", surname = "Doe")),
            ),
            seqSetDOIs = setOf(seqSetDOI),
        )
        every { crossRefService.getCrossRefCitedBy(MOCK_DOI_PREFIX) } returns
            CrossRefCitedByResult(listOf(seqSetCitationSource), emptyList())
        seqSetCrossRefCitationsTask.task()

        client.getAllSeqSetCitations()
            .andExpect(status().isOk)
            .andExpect(content().contentType(MediaType.APPLICATION_JSON_VALUE))
            .andExpect(jsonPath("\$.length()").value(1))
            .andExpect(jsonPath("\$[0].source.sourceDOI").value(seqSetCitationSource.source.sourceDOI))
            .andExpect(jsonPath("\$[0].source.title").value(seqSetCitationSource.source.title))
            .andExpect(jsonPath("\$[0].source.year").value(seqSetCitationSource.source.year))
            .andExpect(jsonPath("\$[0].seqSets.length()").value(1))
            .andExpect(jsonPath("\$[0].seqSets[0].seqSetId").value(seqSetId))
            .andExpect(jsonPath("\$[0].seqSets[0].seqSetVersion").value(seqSetVersion))
            .andExpect(jsonPath("\$[0].seqSets[0].name").value(MOCK_SEQSET_NAME))
            .andExpect(jsonPath("\$[0].seqSets[0].description").value(MOCK_SEQSET_DESCRIPTION))
            .andExpect(jsonPath("\$[0].seqSets[0].createdAt").isString)
            .andExpect(jsonPath("\$[0].seqSets[0].createdBy").value(MOCK_USERNAME))
            .andExpect(jsonPath("\$[0].seqSets[0].seqSetDOI").value(seqSetDOI))
    }

    @Test
    fun `WHEN adding a seqSet citation as non-superuser THEN returns forbidden`() {
        val seqSetResult = client.createSeqSet().andExpect(status().isOk).andReturn()
        val seqSetId = JsonPath.read<String>(seqSetResult.response.contentAsString, "$.seqSetId")
        val seqSetVersion = JsonPath.read<Int>(seqSetResult.response.contentAsString, "$.seqSetVersion").toLong()

        client.addSeqSetCitation(
            seqSetAccessionVersions = listOf("$seqSetId.$seqSetVersion"),
            jwt = jwtForDefaultUser,
        ).andExpect(status().isForbidden)
    }

    @Test
    fun `WHEN adding a seqSet citation without auth THEN returns unauthorized`() {
        client.addSeqSetCitation(seqSetAccessionVersions = listOf("$MOCK_SEQSET_ID.$MOCK_SEQSET_VERSION"), jwt = null)
            .andExpect(status().isUnauthorized)
    }

    @Test
    fun `WHEN adding a seqSet citation for an existing seqSet THEN it appears with origin CURATED`() {
        val seqSetResult = client.createSeqSet().andExpect(status().isOk).andReturn()
        val seqSetId = JsonPath.read<String>(seqSetResult.response.contentAsString, "$.seqSetId")
        val seqSetVersion = JsonPath.read<Int>(seqSetResult.response.contentAsString, "$.seqSetVersion").toLong()

        client.addSeqSetCitation(seqSetAccessionVersions = listOf("$seqSetId.$seqSetVersion"))
            .andExpect(status().isOk)
            .andExpect(content().contentType(MediaType.APPLICATION_JSON_VALUE))
            .andExpect(jsonPath("\$.source.sourceDOI").value(MOCK_CITATION_DOI))
            .andExpect(jsonPath("\$.origin").value("CURATED"))
            .andExpect(jsonPath("\$.seqSets.length()").value(1))
            .andExpect(jsonPath("\$.seqSets[0].seqSetId").value(seqSetId))
            .andExpect(jsonPath("\$.seqSets[0].seqSetVersion").value(seqSetVersion))

        client.getAllSeqSetCitations()
            .andExpect(status().isOk)
            .andExpect(jsonPath("\$.length()").value(1))
            .andExpect(jsonPath("\$[0].source.sourceDOI").value(MOCK_CITATION_DOI))
            .andExpect(jsonPath("\$[0].origin").value("CURATED"))

        client.getSeqSetCitations(seqSetId = seqSetId, seqSetVersion = seqSetVersion)
            .andExpect(status().isOk)
            .andExpect(jsonPath("\$.length()").value(1))
            .andExpect(jsonPath("\$[0].source.sourceDOI").value(MOCK_CITATION_DOI))
    }

    @Test
    fun `WHEN deleting a seqSet citation as non-superuser THEN returns forbidden`() {
        client.deleteSeqSetCitation(jwt = jwtForDefaultUser)
            .andExpect(status().isForbidden)
    }

    @Test
    fun `WHEN deleting a seqSet citation without auth THEN returns unauthorized`() {
        client.deleteSeqSetCitation(jwt = null)
            .andExpect(status().isUnauthorized)
    }

    @Test
    fun `WHEN deleting a curated seqSet citation THEN it is removed`() {
        val seqSetResult = client.createSeqSet().andExpect(status().isOk).andReturn()
        val seqSetId = JsonPath.read<String>(seqSetResult.response.contentAsString, "$.seqSetId")
        val seqSetVersion = JsonPath.read<Int>(seqSetResult.response.contentAsString, "$.seqSetVersion").toLong()

        client.addSeqSetCitation(seqSetAccessionVersions = listOf("$seqSetId.$seqSetVersion"))
            .andExpect(status().isOk)

        client.deleteSeqSetCitation()
            .andExpect(status().isOk)

        client.getAllSeqSetCitations()
            .andExpect(status().isOk)
            .andExpect(jsonPath("\$").isArray)
            .andExpect(jsonPath("\$").isEmpty)
    }
}
