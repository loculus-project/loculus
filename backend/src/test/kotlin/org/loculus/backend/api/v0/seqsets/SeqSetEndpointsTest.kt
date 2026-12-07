package org.loculus.backend.api.v0.seqsets

import com.jayway.jsonpath.JsonPath
import com.ninjasquad.springmockk.MockkBean
import io.mockk.every
import org.hamcrest.CoreMatchers.containsString
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.MethodSource
import org.loculus.backend.service.crossref.CrossRefService
import org.loculus.backend.service.submission.AccessionPreconditionValidator
import org.loculus.backend.testutil.EndpointTest
import org.loculus.backend.testutil.expectUnauthorizedResponse
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.http.MediaType
import org.springframework.test.web.servlet.ResultActions
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.content
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status

@EndpointTest
class SeqSetEndpointsTest(@Autowired private val client: SeqSetCitationsControllerClient) {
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

    @ParameterizedTest
    @MethodSource("authorizationTestCases")
    fun `GIVEN invalid authorization token WHEN performing action THEN returns 401 Unauthorized`(scenario: Scenario) {
        expectUnauthorizedResponse {
            scenario.testFunction(it, client)
        }
    }

    @Test
    fun `WHEN calling get seqSet of non-existing id and version THEN returns not found`() {
        client.getSeqSet(MOCK_SEQSET_ID, MOCK_SEQSET_VERSION)
            .andExpect(status().isNotFound)
            .andExpect(content().contentType(MediaType.APPLICATION_PROBLEM_JSON))
            .andExpect(
                jsonPath(
                    "\$.detail",
                    containsString("SeqSet $MOCK_SEQSET_ID, version $MOCK_SEQSET_VERSION does not exist"),
                ),
            )
    }

    @Test
    fun `WHEN calling create seqSet THEN returns created`() {
        val result = client.createSeqSet()
            .andExpect(status().isOk)
            .andExpect(content().contentType(MediaType.APPLICATION_JSON_VALUE))
            .andExpect(jsonPath("\$.seqSetId").isString)
            .andExpect(jsonPath("\$.seqSetVersion").value(1))
            .andReturn()

        val seqSetId = JsonPath.read<String>(result.response.contentAsString, "$.seqSetId")

        client.getSeqSet(seqSetId, 1)
            .andExpect(status().isOk)
            .andExpect(content().contentType(MediaType.APPLICATION_JSON_VALUE))
            .andExpect(jsonPath("\$[0].seqSetId").value(seqSetId))
            .andExpect(jsonPath("\$[0].seqSetVersion").value(1))

        client.deleteSeqSet(seqSetId)
            .andExpect(status().isOk)
    }

    @Test
    fun `WHEN calling create seqSet with records THEN returns created`() {
        val result = client.createSeqSet()
            .andExpect(status().isOk)
            .andExpect(content().contentType(MediaType.APPLICATION_JSON_VALUE))
            .andExpect(jsonPath("\$.seqSetId").isString)
            .andExpect(jsonPath("\$.seqSetVersion").value(1))
            .andReturn()

        val seqSetId = JsonPath.read<String>(result.response.contentAsString, "$.seqSetId")

        client.getSeqSetRecords(seqSetId, 1)
            .andExpect(status().isOk)
            .andExpect(content().contentType(MediaType.APPLICATION_JSON_VALUE))
            .andExpect(jsonPath("\$").isArray)
            .andExpect(jsonPath("\$").isNotEmpty)
            .andExpect(jsonPath("\$[0].accession").value("mock-sequence-accession.1"))
            .andExpect(jsonPath("\$[0].isFocal").value(true))

        client.deleteSeqSet(seqSetId)
            .andExpect(status().isOk)
    }

    @Test
    fun `WHEN creating seqSet with versioned and unversioned records THEN returns them as submitted`() {
        val records = """[
            { "accession": "$MOCK_SEQ_ACCESSION", "type": "loculus", "isFocal": true },
            { "accession": "$MOCK_SEQ_ACCESSION-other.2", "type": "loculus", "isFocal": false }
        ]"""
        val result = client.createSeqSet(seqSetRecords = records)
            .andExpect(status().isOk)
            .andReturn()
        val seqSetId = JsonPath.read<String>(result.response.contentAsString, "$.seqSetId")

        client.getSeqSetRecords(seqSetId, 1)
            .andExpect(status().isOk)
            .andExpect(jsonPath("\$.length()").value(2))
            .andExpect(jsonPath("\$[?(@.isFocal == true)].accession").value(MOCK_SEQ_ACCESSION))
            .andExpect(jsonPath("\$[?(@.isFocal == false)].accession").value("$MOCK_SEQ_ACCESSION-other.2"))
    }

    @Test
    fun `WHEN calling get seqSet records THEN returns focal records first, then by accession ascending`() {
        val records = """[
            { "accession": "ACC_D.1", "type": "loculus", "isFocal": false },
            { "accession": "ACC_C.1", "type": "loculus", "isFocal": true },
            { "accession": "ACC_B.1", "type": "loculus", "isFocal": false },
            { "accession": "ACC_A.1", "type": "loculus", "isFocal": true }
        ]"""
        val result = client.createSeqSet(seqSetRecords = records)
            .andExpect(status().isOk)
            .andReturn()
        val seqSetId = JsonPath.read<String>(result.response.contentAsString, "$.seqSetId")

        client.getSeqSetRecords(seqSetId, 1)
            .andExpect(status().isOk)
            .andExpect(jsonPath("\$.length()").value(4))
            .andExpect(jsonPath("\$[0].accession").value("ACC_A.1"))
            .andExpect(jsonPath("\$[0].isFocal").value(true))
            .andExpect(jsonPath("\$[1].accession").value("ACC_C.1"))
            .andExpect(jsonPath("\$[1].isFocal").value(true))
            .andExpect(jsonPath("\$[2].accession").value("ACC_B.1"))
            .andExpect(jsonPath("\$[2].isFocal").value(false))
            .andExpect(jsonPath("\$[3].accession").value("ACC_D.1"))
            .andExpect(jsonPath("\$[3].isFocal").value(false))
    }

    @Test
    fun `WHEN creating seqSet with versioned and unversioned records THEN returns them as submitted`() {
        val records = """[
            { "accession": "$MOCK_SEQ_ACCESSION", "type": "loculus", "isFocal": true },
            { "accession": "$MOCK_SEQ_ACCESSION-other.2", "type": "loculus", "isFocal": false }
        ]"""
        val result = client.createSeqSet(seqSetRecords = records)
            .andExpect(status().isOk)
            .andReturn()
        val seqSetId = JsonPath.read<String>(result.response.contentAsString, "$.seqSetId")

        client.getSeqSetRecords(seqSetId, 1)
            .andExpect(status().isOk)
            .andExpect(jsonPath("\$.length()").value(2))
            .andExpect(jsonPath("\$[?(@.isFocal == true)].accession").value(MOCK_SEQ_ACCESSION))
            .andExpect(jsonPath("\$[?(@.isFocal == false)].accession").value("$MOCK_SEQ_ACCESSION-other.2"))
    }

    @Test
    fun `WHEN calling get seqSet records without version THEN returns records of latest version`() {
        val result = client.createSeqSet()
            .andExpect(status().isOk)
            .andReturn()
        val seqSetId = JsonPath.read<String>(result.response.contentAsString, "$.seqSetId")

        val updatedRecords = """[{ "accession": "$MOCK_SEQ_ACCESSION-other.2", "type": "loculus" }]"""
        client.updateSeqSet(seqSetId, seqSetRecords = updatedRecords)
            .andExpect(status().isOk)
            .andExpect(jsonPath("\$.seqSetVersion").value(2))

        client.getSeqSetRecords(seqSetId, null)
            .andExpect(status().isOk)
            .andExpect(jsonPath("\$.length()").value(1))
            .andExpect(jsonPath("\$[0].accession").value("$MOCK_SEQ_ACCESSION-other.2"))
    }

    @Test
    fun `WHEN calling get seqSet records without version for non-existent seqSet THEN returns not found`() {
        client.getSeqSetRecords("non-existent-id", null)
            .andExpect(status().isNotFound)
    }

    @Test
    fun `WHEN calling create seqSet DOI THEN returns seqSet with new DOI`() {
        val seqSetResult = client.createSeqSet()
            .andExpect(status().isOk)
            .andExpect(content().contentType(MediaType.APPLICATION_JSON_VALUE))
            .andExpect(jsonPath("\$.seqSetId").isString)
            .andExpect(jsonPath("\$.seqSetVersion").value(1))
            .andReturn()

        val seqSetId = JsonPath.read<String>(seqSetResult.response.contentAsString, "$.seqSetId")

        client.createSeqSetDOI(seqSetId)
            .andExpect(status().isOk)
            .andExpect(content().contentType(MediaType.APPLICATION_JSON_VALUE))
            .andExpect(jsonPath("\$.seqSetId").isString)
            .andExpect(jsonPath("\$.seqSetVersion").value(1))

        client.getSeqSet(seqSetId, 1)
            .andExpect(status().isOk)
            .andExpect(content().contentType(MediaType.APPLICATION_JSON_VALUE))
            .andExpect(jsonPath("\$[0].seqSetDOI").isString)
    }

    @Test
    fun `WHEN calling create seqSet DOI while write is disabled THEN returns forbidden`() {
        every { crossRefService.isWriteEnabled } returns false

        val seqSetResult = client.createSeqSet()
            .andExpect(status().isOk)
            .andReturn()
        val seqSetId = JsonPath.read<String>(seqSetResult.response.contentAsString, "$.seqSetId")

        client.createSeqSetDOI(seqSetId)
            .andExpect(status().isForbidden)
            .andExpect(content().contentType(MediaType.APPLICATION_PROBLEM_JSON))
            .andExpect(jsonPath("\$.detail", containsString("not write-enabled")))
    }

    @Test
    fun `WHEN calling create seqSet DOI while crossref is inactive THEN returns forbidden`() {
        every { crossRefService.isActive } returns false

        val seqSetResult = client.createSeqSet()
            .andExpect(status().isOk)
            .andReturn()
        val seqSetId = JsonPath.read<String>(seqSetResult.response.contentAsString, "$.seqSetId")

        client.createSeqSetDOI(seqSetId)
            .andExpect(status().isForbidden)
            .andExpect(content().contentType(MediaType.APPLICATION_PROBLEM_JSON))
            .andExpect(jsonPath("\$.detail", containsString("not active")))
    }

    @Test
    fun `WHEN calling update seqSet THEN returns updated seqSet`() {
        val seqSetResult = client.createSeqSet()
            .andExpect(status().isOk)
            .andExpect(content().contentType(MediaType.APPLICATION_JSON_VALUE))
            .andExpect(jsonPath("\$.seqSetId").isString)
            .andExpect(jsonPath("\$.seqSetVersion").value(1))
            .andReturn()

        val seqSetId = JsonPath.read<String>(seqSetResult.response.contentAsString, "$.seqSetId")

        val newSeqSetName = "new seqSet name"
        client.updateSeqSet(seqSetId, newSeqSetName)
            .andExpect(status().isOk)
            .andExpect(content().contentType(MediaType.APPLICATION_JSON_VALUE))
            .andExpect(jsonPath("\$.seqSetId").isString)
            .andExpect(jsonPath("\$.seqSetVersion").value(2))

        client.getSeqSet(seqSetId, 2)
            .andExpect(status().isOk)
            .andExpect(content().contentType(MediaType.APPLICATION_JSON_VALUE))
            .andExpect(jsonPath("\$[0].name").value(newSeqSetName))

        client.deleteSeqSet(seqSetId, 1)
            .andExpect(status().isOk)

        client.deleteSeqSet(seqSetId, 2)
            .andExpect(status().isOk)
    }

    @Test
    fun `GIVEN same accession in two seqSets WHEN updating one of them THEN both keep their records`() {
        val sharedRecords = """[{ "accession": "ACC_SHARED.1", "type": "loculus", "isFocal": true }]"""

        val firstResult = client.createSeqSet(seqSetRecords = sharedRecords)
            .andExpect(status().isOk)
            .andReturn()
        val firstSeqSetId = JsonPath.read<String>(firstResult.response.contentAsString, "$.seqSetId")

        val secondResult = client.createSeqSet(seqSetRecords = sharedRecords)
            .andExpect(status().isOk)
            .andReturn()
        val secondSeqSetId = JsonPath.read<String>(secondResult.response.contentAsString, "$.seqSetId")

        val updatedRecords = """[
            { "accession": "ACC_SHARED.1", "type": "loculus", "isFocal": true },
            { "accession": "ACC_OTHER.1", "type": "loculus", "isFocal": false }
        ]"""
        client.updateSeqSet(firstSeqSetId, seqSetRecords = updatedRecords)
            .andExpect(status().isOk)
            .andExpect(jsonPath("\$.seqSetVersion").value(2))

        client.getSeqSetRecords(firstSeqSetId, 2)
            .andExpect(status().isOk)
            .andExpect(jsonPath("\$.length()").value(2))
            .andExpect(jsonPath("\$[0].accession").value("ACC_SHARED.1"))
            .andExpect(jsonPath("\$[0].isFocal").value(true))
            .andExpect(jsonPath("\$[1].accession").value("ACC_OTHER.1"))
            .andExpect(jsonPath("\$[1].isFocal").value(false))

        client.getSeqSetRecords(firstSeqSetId, 1)
            .andExpect(status().isOk)
            .andExpect(jsonPath("\$.length()").value(1))
            .andExpect(jsonPath("\$[0].accession").value("ACC_SHARED.1"))

        client.getSeqSetRecords(secondSeqSetId, 1)
            .andExpect(status().isOk)
            .andExpect(jsonPath("\$.length()").value(1))
            .andExpect(jsonPath("\$[0].accession").value("ACC_SHARED.1"))
            .andExpect(jsonPath("\$[0].isFocal").value(true))
    }

    @Test
    fun `WHEN calling delete seqSet on seqSet version with a DOI THEN returns unprocessable entity`() {
        val seqSetResult = client.createSeqSet()
            .andExpect(status().isOk)
            .andExpect(content().contentType(MediaType.APPLICATION_JSON_VALUE))
            .andExpect(jsonPath("\$.seqSetId").isString)
            .andExpect(jsonPath("\$.seqSetVersion").value(1))
            .andReturn()

        val seqSetId = JsonPath.read<String>(seqSetResult.response.contentAsString, "$.seqSetId")

        client.createSeqSetDOI(seqSetId)
            .andExpect(status().isOk)

        client.deleteSeqSet(seqSetId, 1)
            .andExpect(status().isUnprocessableContent)
            .andExpect(content().contentType(MediaType.APPLICATION_PROBLEM_JSON))
            .andExpect(
                jsonPath(
                    "\$.detail",
                    containsString("SeqSet $seqSetId, version 1 has a DOI and cannot be deleted"),
                ),
            )
    }

    @Test
    fun `WHEN calling delete seqSet on seqSet without a DOI THEN returns deleted`() {
        val seqSetResult = client.createSeqSet()
            .andExpect(status().isOk)
            .andExpect(content().contentType(MediaType.APPLICATION_JSON_VALUE))
            .andExpect(jsonPath("\$.seqSetId").isString)
            .andExpect(jsonPath("\$.seqSetVersion").value(1))
            .andReturn()

        val seqSetId = JsonPath.read<String>(seqSetResult.response.contentAsString, "$.seqSetId")

        client.deleteSeqSet(seqSetId)
            .andExpect(status().isOk)

        client.getSeqSet(seqSetId, 1)
            .andExpect(status().isNotFound)
            .andExpect(content().contentType(MediaType.APPLICATION_PROBLEM_JSON))
            .andExpect(
                jsonPath("\$.detail", containsString("SeqSet $seqSetId, version 1 does not exist")),
            )
    }

    companion object {
        data class Scenario(val testFunction: (String?, SeqSetCitationsControllerClient) -> ResultActions)

        @JvmStatic
        fun authorizationTestCases(): List<Scenario> = listOf(
            Scenario { jwt, client -> client.createSeqSet(MOCK_SEQSET_NAME, jwt = jwt) },
            Scenario { jwt, client -> client.updateSeqSet(MOCK_SEQSET_ID, MOCK_SEQSET_NAME, jwt = jwt) },
            Scenario { jwt, client -> client.getSeqSetsOfUser(jwt = jwt) },
            Scenario { jwt, client -> client.deleteSeqSet(MOCK_SEQSET_ID, jwt = jwt) },
            Scenario { jwt, client -> client.createSeqSetDOI(MOCK_SEQSET_ID, MOCK_SEQSET_VERSION, jwt = jwt) },
        )
    }
}
