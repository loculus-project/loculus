package org.loculus.backend.api.v0.seqsets

import com.jayway.jsonpath.JsonPath
import com.ninjasquad.springmockk.MockkBean
import io.mockk.every
import org.hamcrest.CoreMatchers.containsString
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.loculus.backend.api.v0.submission.PreparedProcessedData
import org.loculus.backend.api.v0.submission.SubmissionConvenienceClient
import org.loculus.backend.service.crossref.CrossRefService
import org.loculus.backend.testutil.EndpointTest
import org.loculus.backend.types.SeqSetCitationsConstants
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.http.MediaType
import org.springframework.test.web.servlet.ResultActions
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.content
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status

@EndpointTest
class SeqSetValidationEndpointsTest(
    @Autowired private val client: SeqSetCitationsControllerClient,
    @Autowired private val submissionConvenienceClient: SubmissionConvenienceClient,
) {

    @MockkBean
    lateinit var crossRefService: CrossRefService

    @BeforeEach
    fun setup() {
        every { crossRefService.doiPrefix } returns MOCK_DOI_PREFIX
        every { crossRefService.isActive } returns true
        every { crossRefService.isWriteEnabled } returns true
        every { crossRefService.generateCrossRefXML(any()) } returns "<doi_batch/>"
        every { crossRefService.postCrossRefXML(any()) } returns "Crossref API response"
    }

    @Test
    fun `WHEN calling validate seqSet records with non-existing accessions THEN returns unprocessable entity`() {
        val accessionJson = """[{"accession": "ABCD"}]"""
        client.validateSeqSetRecords(seqSetRecords = accessionJson)
            .andExpect(status().isUnprocessableContent())
            .andExpect(content().contentType(MediaType.APPLICATION_PROBLEM_JSON))
            .andExpect(
                jsonPath(
                    "\$.detail",
                    containsString("Accession versions ABCD.1 do not exist"),
                ),
            )

        val accessionVersionJson = """[{"accession": "ABCD.1"}]"""
        client.validateSeqSetRecords(seqSetRecords = accessionVersionJson)
            .andExpect(status().isUnprocessableContent())
            .andExpect(content().contentType(MediaType.APPLICATION_PROBLEM_JSON))
            .andExpect(
                jsonPath(
                    "\$.detail",
                    containsString("Accession versions ABCD.1 do not exist"),
                ),
            )
    }

    @Test
    fun `WHEN calling validate seqSet records with different versions of the same accession THEN returns ok`() {
        val accessions = submissionConvenienceClient.prepareDefaultSequenceEntriesToApprovedForRelease()
        submissionConvenienceClient.reviseAndProcessDefaultSequenceEntries(accessions.map { it.accession })
        val accession = accessions.first().accession

        client.validateSeqSetRecords(
            seqSetRecords = """[
                {"accession": "$accession", "isFocal": true},
                {"accession": "$accession.1", "isFocal": false}
            ]""",
        )
            .andExpect(status().isOk)

        client.validateSeqSetRecords(
            seqSetRecords = """[
                {"accession": "$accession.1", "isFocal": true},
                {"accession": "$accession.2", "isFocal": false}
            ]""",
        )
            .andExpect(status().isOk)
    }

    @Test
    fun `WHEN calling validate seqSet records with valid accessions THEN returns ok`() {
        val accessions = submissionConvenienceClient.prepareDefaultSequenceEntriesToApprovedForRelease()
        val validAccession = accessions.first().accession
        val accessionJson = """[{"accession": "$validAccession"}]"""
        client.validateSeqSetRecords(accessionJson)
            .andExpect(status().isOk)
    }

    @Test
    fun `WHEN writing seqSet with missing name THEN returns unprocessable entity`() {
        client.createSeqSet(seqSetName = "")
            .andExpect(status().isUnprocessableContent())
            .andExpect(content().contentType(MediaType.APPLICATION_PROBLEM_JSON))
            .andExpect(
                jsonPath(
                    "\$.detail",
                    containsString("name: must not be blank"),
                ),
            )
        client.updateSeqSet(seqSetId = createSeqSet(), seqSetName = "")
            .andExpect(status().isUnprocessableContent())
            .andExpect(content().contentType(MediaType.APPLICATION_PROBLEM_JSON))
            .andExpect(
                jsonPath(
                    "\$.detail",
                    containsString("name: must not be blank"),
                ),
            )
    }

    @Test
    fun `WHEN writing seqSet with missing records THEN returns unprocessable entity`() {
        client.createSeqSet(seqSetRecords = "[]")
            .andExpect(status().isUnprocessableContent())
            .andExpect(content().contentType(MediaType.APPLICATION_PROBLEM_JSON))
            .andExpect(
                jsonPath(
                    "\$.detail",
                    containsString("records: must not be empty"),
                ),
            )
        client.updateSeqSet(seqSetId = createSeqSet(), seqSetRecords = "[]")
            .andExpect(status().isUnprocessableContent())
            .andExpect(content().contentType(MediaType.APPLICATION_PROBLEM_JSON))
            .andExpect(
                jsonPath(
                    "\$.detail",
                    containsString("records: must not be empty"),
                ),
            )
    }

    @Test
    fun `WHEN calling create seqSet DOI after exceeding rate limit THEN return 429 Too Many Requests`() {
        val accessions = submissionConvenienceClient.prepareDefaultSequenceEntriesToApprovedForRelease()
        val validAccession = accessions.first().accession
        val accessionJson = """[{"accession": "$validAccession"}]"""

        fun createSeqSetWithDOI(accessions: String): ResultActions {
            val seqSetResult = client.createSeqSet(seqSetRecords = accessions)
                .andExpect(status().isOk)
                .andReturn()
            val seqSetId = JsonPath.read<String>(seqSetResult.response.contentAsString, "$.seqSetId")
            return client.createSeqSetDOI(seqSetId)
        }

        for (i in 1..SeqSetCitationsConstants.DOI_WEEKLY_RATE_LIMIT) {
            createSeqSetWithDOI(accessionJson)
        }
        createSeqSetWithDOI(accessionJson)
            .andExpect(status().isTooManyRequests)
            .andExpect(content().contentType(MediaType.APPLICATION_PROBLEM_JSON))
            .andExpect(
                jsonPath(
                    "\$.detail",
                ).value(
                    "User exceeded limit of ${SeqSetCitationsConstants.DOI_WEEKLY_RATE_LIMIT} DOIs created per week.",
                ),
            )
    }

    private fun createSeqSet(): String {
        val accessions = submissionConvenienceClient.prepareDefaultSequenceEntriesToApprovedForRelease()
        val seqSetResult = client.createSeqSet(seqSetRecords = """[{"accession": "${accessions.first().accession}"}]""")
            .andExpect(status().isOk)
            .andReturn()
        return JsonPath.read(seqSetResult.response.contentAsString, "$.seqSetId")
    }
}
