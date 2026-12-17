package org.loculus.backend.api.v1.seqsets

import com.fasterxml.jackson.databind.ObjectMapper
import com.jayway.jsonpath.JsonPath
import com.ninjasquad.springmockk.MockkBean
import io.mockk.every
import org.hamcrest.CoreMatchers.containsString
import org.hamcrest.CoreMatchers.`is`
import org.hamcrest.CoreMatchers.nullValue
import org.hamcrest.Matchers.contains
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.MethodSource
import org.keycloak.representations.idm.UserRepresentation
import org.loculus.backend.config.V1_API_VERSION
import org.loculus.backend.service.KeycloakAdapter
import org.loculus.backend.service.crossref.CrossRefService
import org.loculus.backend.service.submission.AccessionPreconditionValidator
import org.loculus.backend.testutil.ALTERNATIVE_DEFAULT_USER_NAME
import org.loculus.backend.testutil.DEFAULT_USER_NAME
import org.loculus.backend.testutil.EndpointTest
import org.loculus.backend.testutil.expectUnauthorizedResponse
import org.loculus.backend.testutil.jwtForAlternativeUser
import org.loculus.backend.testutil.jwtForDefaultUser
import org.loculus.backend.types.SeqSetCitationsConstants
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.context.annotation.Import
import org.springframework.http.MediaType
import org.springframework.test.web.servlet.ResultActions
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.header
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status

private const val NON_EXISTENT_SEQSET_ID = "LOC_SS_123456789"
private const val DOI_PREFIX = "10.1234"
private val UPDATED_SEQSET = V1_SUBMITTED_SEQSET.copy(
    name = "updatedSeqSet",
    records = listOf(V1SubmittedSeqSetRecord(accession = "LOC_000003")),
)

@EndpointTest
@Import(SeqSetsControllerClient::class)
class SeqSetsControllerTest(
    @Autowired private val client: SeqSetsControllerClient,
    @Autowired private val objectMapper: ObjectMapper,
) {
    @MockkBean
    lateinit var accessionPreconditionValidator: AccessionPreconditionValidator

    @MockkBean
    lateinit var crossRefService: CrossRefService

    @MockkBean
    lateinit var keycloakAdapter: KeycloakAdapter

    @BeforeEach
    fun setup() {
        every { accessionPreconditionValidator.validate(any()) } returns Unit
        every { crossRefService.doiPrefix } returns DOI_PREFIX
        every { crossRefService.isActive } returns true
        every { crossRefService.isWriteEnabled } returns true
        every { crossRefService.generateCrossRefXML(any()) } returns "<doi_batch/>"
        every { crossRefService.postCrossRefXML(any()) } returns "Crossref API response"
        every { keycloakAdapter.getUsersWithName(any()) } answers {
            listOf(
                UserRepresentation().apply {
                    username = firstArg()
                    email = "${firstArg<String>()}@example.org"
                    firstName = "Jane"
                    lastName = "Doe"
                    attributes = mapOf("university" to listOf("University of Example"))
                },
            )
        }
    }

    @ParameterizedTest
    @MethodSource("endpointsRequiringAuthentication")
    fun `WHEN no token or an invalid token is sent THEN returns 401`(scenario: Scenario) {
        expectUnauthorizedResponse { jwt -> scenario.call(client, scenario.pathId(NON_EXISTENT_SEQSET_ID), jwt) }
    }

    @ParameterizedTest
    @MethodSource("publicEndpoints")
    fun `GIVEN a SeqSet WHEN calling a public endpoint without a token THEN returns 200`(scenario: Scenario) {
        val seqSetId = client.createSeqSet().andGetSeqSetId()

        scenario.call(client, seqSetId, null)
            .andExpect(status().isOk)
    }

    @ParameterizedTest
    @MethodSource("publicEndpoints")
    fun `GIVEN a SeqSet WHEN calling a public endpoint with an invalid token THEN returns 401`(scenario: Scenario) {
        val seqSetId = client.createSeqSet().andGetSeqSetId()

        scenario.call(client, seqSetId, "invalidToken")
            .andExpect(status().isUnauthorized)
    }

    @ParameterizedTest
    @MethodSource("endpointsWithSeqSetId")
    fun `WHEN the version in the SeqSet ID is not an integer THEN returns 400`(scenario: Scenario) {
        scenario.call(client, "$NON_EXISTENT_SEQSET_ID.notAnInteger", jwtForDefaultUser)
            .andExpect(status().isBadRequest)
    }

    @Test
    fun `GIVEN a SeqSet WHEN the version in the SeqSet ID is not a valid version number THEN returns 400`() {
        val seqSetId = client.createSeqSet().andGetSeqSetId()

        listOf("+1", "01", "0", "-1").forEach { version ->
            client.getSeqSet("$seqSetId.$version")
                .andExpect(status().isBadRequest)
                .andExpect(jsonPath("\$.detail", containsString("'$seqSetId.$version'")))
        }
    }

    @ParameterizedTest
    @MethodSource("endpointsRequiringUnversionedSeqSetId")
    fun `WHEN the SeqSet ID includes a version that is not allowed THEN returns 400`(scenario: Scenario) {
        scenario.call(client, "$NON_EXISTENT_SEQSET_ID.1", jwtForDefaultUser)
            .andExpect(status().isBadRequest)
            .andExpect(
                jsonPath("\$.detail").value(
                    "Invalid accession '$NON_EXISTENT_SEQSET_ID.1', must not include a version",
                ),
            )
    }

    @ParameterizedTest
    @MethodSource("endpointsRequiringVersionedSeqSetId")
    fun `WHEN the SeqSet ID does not include a required version THEN returns 400`(scenario: Scenario) {
        scenario.call(client, NON_EXISTENT_SEQSET_ID, jwtForDefaultUser)
            .andExpect(status().isBadRequest)
            .andExpect(
                jsonPath("\$.detail").value(
                    "Invalid accession version format '$NON_EXISTENT_SEQSET_ID', expected 'accession.version'",
                ),
            )
    }

    @ParameterizedTest
    @MethodSource("endpointsRequiringCreator")
    fun `GIVEN a SeqSet WHEN another user calls an endpoint requiring the creator THEN returns 403`(
        scenario: Scenario,
    ) {
        val seqSetId = client.createSeqSet().andGetSeqSetId()

        scenario.call(client, scenario.pathId(seqSetId), jwtForAlternativeUser)
            .andExpect(status().isForbidden)
            .andExpect(
                jsonPath("\$.detail").value(
                    "User $ALTERNATIVE_DEFAULT_USER_NAME is not the creator of SeqSet $seqSetId. Action not allowed.",
                ),
            )
    }

    @ParameterizedTest
    @MethodSource("endpointsRequiringSuperuser")
    fun `WHEN a user that is not a superuser calls an endpoint requiring a superuser THEN returns 403`(
        scenario: Scenario,
    ) {
        scenario.call(client, NON_EXISTENT_SEQSET_ID, jwtForDefaultUser)
            .andExpect(status().isForbidden)
    }

    @ParameterizedTest
    @MethodSource("endpointsWithSeqSetId")
    fun `WHEN the SeqSet does not exist THEN returns 404`(scenario: Scenario) {
        scenario.call(client, scenario.pathId(NON_EXISTENT_SEQSET_ID), jwtForDefaultUser)
            .andExpect(status().isNotFound)
            .andExpect(jsonPath("\$.detail", containsString("SeqSet $NON_EXISTENT_SEQSET_ID")))
    }

    @ParameterizedTest
    @MethodSource("endpointsAcceptingVersionedSeqSetId")
    fun `GIVEN a SeqSet WHEN the version does not exist THEN returns 404`(scenario: Scenario) {
        val seqSetId = client.createSeqSet().andGetSeqSetId()

        scenario.call(client, "$seqSetId.2", jwtForDefaultUser)
            .andExpect(status().isNotFound)
            .andExpect(jsonPath("\$.detail").value("SeqSet $seqSetId, version 2 does not exist"))
    }

    @ParameterizedTest
    @MethodSource("endpointsWithRequestBody")
    fun `WHEN the request body does not match the expected format THEN returns 400`(scenario: BodyScenario) {
        val seqSetId = client.createSeqSet().andGetSeqSetId()

        scenario.call(client, seqSetId, """{"name": "missingFields"}""", MediaType.APPLICATION_JSON_VALUE)
            .andExpect(status().isBadRequest)
    }

    @ParameterizedTest
    @MethodSource("endpointsWithRequestBody")
    fun `WHEN the request body is missing or is not valid JSON THEN returns 400`(scenario: BodyScenario) {
        val seqSetId = client.createSeqSet().andGetSeqSetId()

        listOf("", "not json").forEach { body ->
            scenario.call(client, seqSetId, body, MediaType.APPLICATION_JSON_VALUE)
                .andExpect(status().isBadRequest)
        }
    }

    @Test
    fun `WHEN a list in the request body contains null THEN returns 400`() {
        val seqSetId = client.createSeqSet().andGetSeqSetId()
        val seqSetWithNullRecord = """{"name": "v1SeqSet", "records": [null]}"""
        val source = """{"doi": "10.5678/v1", "title": "v1", "year": 2026, "contributors": []}"""
        val sourceWithNullContributor = """{"doi": "10.5678/v1", "title": "v1", "year": 2026, "contributors": [null]}"""

        client.createSeqSet(body = seqSetWithNullRecord)
            .andExpect(status().isBadRequest)
        client.updateSeqSet(seqSetId, body = seqSetWithNullRecord)
            .andExpect(status().isBadRequest)
        client.validateSeqSetRecords(body = "[null]")
            .andExpect(status().isBadRequest)
        client.addSeqSetCitation(emptyList(), body = """{"source": $source, "seqSetIds": [null]}""")
            .andExpect(status().isBadRequest)
        client.addSeqSetCitation(emptyList(), body = """{"source": $sourceWithNullContributor, "seqSetIds": []}""")
            .andExpect(status().isBadRequest)
    }

    @ParameterizedTest
    @MethodSource("endpointsWithRequestBody")
    fun `WHEN the request body is not JSON THEN returns 415`(scenario: BodyScenario) {
        val seqSetId = client.createSeqSet().andGetSeqSetId()

        scenario.call(client, seqSetId, "not json", MediaType.TEXT_PLAIN_VALUE)
            .andExpect(status().isUnsupportedMediaType)
    }

    @ParameterizedTest
    @MethodSource("endpointsWithSeqSetRequestBody")
    fun `WHEN a request body field is too long THEN returns 422`(scenario: BodyScenario) {
        val seqSetId = client.createSeqSet().andGetSeqSetId()
        val tooLongSeqSet = UPDATED_SEQSET.copy(name = "a".repeat(SeqSetCitationsConstants.MAX_FIELD_LENGTH + 1))

        scenario.call(
            client,
            seqSetId,
            objectMapper.writeValueAsString(tooLongSeqSet),
            MediaType.APPLICATION_JSON_VALUE,
        )
            .andExpect(status().isUnprocessableContent)
    }

    @Test
    fun `WHEN creating a SeqSet THEN returns 201 with the created SeqSet and its location`() {
        val result = client.createSeqSet()
            .andExpect(status().isCreated)
            .andExpect(jsonPath("\$.version").value(1))
            .andExpect(jsonPath("\$.name").value(V1_SUBMITTED_SEQSET.name))
            .andExpect(jsonPath("\$.description").value(V1_SUBMITTED_SEQSET.description))
            .andExpect(jsonPath("\$.createdAt").isString)
            .andExpect(jsonPath("\$.createdBy").value(DEFAULT_USER_NAME))
            .andExpect(jsonPath("\$.doi", `is`(nullValue())))
        val seqSetId = result.andGetSeqSetId()

        result.andExpect(header().string("Location", "/$V1_API_VERSION/seqsets/$seqSetId"))
    }

    @Test
    fun `WHEN creating a SeqSet without the optional fields THEN returns 201 and its records are focal`() {
        val seqSetId = client.createSeqSet(body = """{"name": "v1SeqSet", "records": [{"accession": "LOC_000001"}]}""")
            .andExpect(status().isCreated)
            .andGetSeqSetId()

        client.getSeqSetRecords(seqSetId)
            .andExpect(status().isOk)
            .andExpect(jsonPath("\$[0].isFocal").value(true))
    }

    @Test
    fun `GIVEN a SeqSet WHEN updating it THEN returns the new version`() {
        val seqSetId = client.createSeqSet().andGetSeqSetId()

        client.updateSeqSet(seqSetId, UPDATED_SEQSET)
            .andExpect(status().isOk)
            .andExpect(jsonPath("\$.seqSetId").value(seqSetId))
            .andExpect(jsonPath("\$.version").value(2))
            .andExpect(jsonPath("\$.name").value(UPDATED_SEQSET.name))
    }

    @Test
    fun `GIVEN a SeqSet WHEN updating it without changes THEN returns 422`() {
        val seqSetId = client.createSeqSet().andGetSeqSetId()

        client.updateSeqSet(seqSetId)
            .andExpect(status().isUnprocessableContent)
    }

    @Test
    fun `GIVEN a SeqSet with two versions WHEN getting it THEN returns the requested or the latest version`() {
        val seqSetId = createSeqSetWithTwoVersions()

        client.getSeqSet(seqSetId)
            .andExpect(status().isOk)
            .andExpect(jsonPath("\$.seqSetId").value(seqSetId))
            .andExpect(jsonPath("\$.version").value(2))
            .andExpect(jsonPath("\$.name").value(UPDATED_SEQSET.name))
        client.getSeqSet("$seqSetId.1")
            .andExpect(status().isOk)
            .andExpect(jsonPath("\$.seqSetId").value(seqSetId))
            .andExpect(jsonPath("\$.version").value(1))
            .andExpect(jsonPath("\$.name").value(V1_SUBMITTED_SEQSET.name))
    }

    @Test
    fun `GIVEN a SeqSet with two versions WHEN getting its records THEN returns the requested or the latest ones`() {
        val seqSetId = createSeqSetWithTwoVersions()

        client.getSeqSetRecords(seqSetId)
            .andExpect(status().isOk)
            .andExpect(jsonPath("\$.size()", `is`(1)))
            .andExpect(jsonPath("\$[0].accession").value("LOC_000003"))
        client.getSeqSetRecords("$seqSetId.1")
            .andExpect(status().isOk)
            .andExpect(jsonPath("\$.size()", `is`(2)))
            .andExpect(jsonPath("\$[0].accession").value("LOC_000001.1"))
            .andExpect(jsonPath("\$[0].isFocal").value(true))
            .andExpect(jsonPath("\$[1].accession").value("LOC_000002"))
            .andExpect(jsonPath("\$[1].isFocal").value(false))
    }

    @Test
    fun `GIVEN a SeqSet with two versions WHEN getting its versions THEN returns both`() {
        val seqSetId = createSeqSetWithTwoVersions()

        client.getSeqSetVersions(seqSetId)
            .andExpect(status().isOk)
            .andExpect(jsonPath("\$[*].seqSetId", contains(seqSetId, seqSetId)))
            .andExpect(jsonPath("\$[*].version", contains(1, 2)))
            .andExpect(jsonPath("\$[*].name", contains(V1_SUBMITTED_SEQSET.name, UPDATED_SEQSET.name)))
    }

    @Test
    fun `GIVEN a SeqSet WHEN getting its author THEN returns the profile of its creator`() {
        val seqSetId = client.createSeqSet().andGetSeqSetId()

        client.getSeqSetAuthor(seqSetId)
            .andExpect(status().isOk)
            .andExpect(jsonPath("\$.username").value(DEFAULT_USER_NAME))
            .andExpect(jsonPath("\$.firstName").value("Jane"))
            .andExpect(jsonPath("\$.lastName").value("Doe"))
            .andExpect(jsonPath("\$.emailDomain").value("example.org"))
            .andExpect(jsonPath("\$.university").value("University of Example"))
    }

    @Test
    fun `GIVEN a SeqSet whose creator no longer exists WHEN getting its author THEN returns 404`() {
        val seqSetId = client.createSeqSet().andGetSeqSetId()
        every { keycloakAdapter.getUsersWithName(DEFAULT_USER_NAME) } returns emptyList()

        client.getSeqSetAuthor(seqSetId)
            .andExpect(status().isNotFound)
    }

    @Test
    fun `GIVEN SeqSets of two users WHEN getting my SeqSets THEN returns the latest version of my own`() {
        val seqSetId = createSeqSetWithTwoVersions()
        client.createSeqSet(jwt = jwtForAlternativeUser)

        client.getUserSeqSets()
            .andExpect(status().isOk)
            .andExpect(jsonPath("\$.size()", `is`(1)))
            .andExpect(jsonPath("\$[0].seqSetId").value(seqSetId))
            .andExpect(jsonPath("\$[0].version").value(2))
    }

    @Test
    fun `GIVEN a SeqSet with two versions WHEN getting my SeqSets with previous versions THEN returns both`() {
        val seqSetId = createSeqSetWithTwoVersions()

        client.getUserSeqSets(includePreviousVersions = true)
            .andExpect(status().isOk)
            .andExpect(jsonPath("\$[*].seqSetId", contains(seqSetId, seqSetId)))
            .andExpect(jsonPath("\$[*].version", contains(1, 2)))
    }

    @Test
    fun `GIVEN a SeqSet WHEN creating a DOI for a version THEN returns the version with its DOI`() {
        val seqSetId = client.createSeqSet().andGetSeqSetId()

        client.createSeqSetDOI("$seqSetId.1")
            .andExpect(status().isOk)
            .andExpect(jsonPath("\$.seqSetId").value(seqSetId))
            .andExpect(jsonPath("\$.version").value(1))
            .andExpect(jsonPath("\$.doi").value("$DOI_PREFIX/$seqSetId.1"))
    }

    @Test
    fun `GIVEN a SeqSet version with a DOI WHEN creating a DOI again THEN returns 422`() {
        val seqSetId = client.createSeqSet().andGetSeqSetId()
        client.createSeqSetDOI("$seqSetId.1")
            .andExpect(status().isOk)

        client.createSeqSetDOI("$seqSetId.1")
            .andExpect(status().isUnprocessableContent)
    }

    @Test
    fun `GIVEN the weekly DOI limit is reached WHEN creating a DOI THEN returns 429`() {
        repeat(SeqSetCitationsConstants.DOI_WEEKLY_RATE_LIMIT) {
            client.createSeqSetDOI("${client.createSeqSet().andGetSeqSetId()}.1")
                .andExpect(status().isOk)
        }
        val seqSetId = client.createSeqSet().andGetSeqSetId()

        client.createSeqSetDOI("$seqSetId.1")
            .andExpect(status().isTooManyRequests)
    }

    @Test
    fun `GIVEN creating DOIs is not enabled WHEN creating a DOI THEN returns 503`() {
        every { crossRefService.isActive } returns false
        val seqSetId = client.createSeqSet().andGetSeqSetId()

        client.createSeqSetDOI("$seqSetId.1")
            .andExpect(status().isServiceUnavailable)
    }

    @Test
    fun `GIVEN a SeqSet WHEN deleting a version THEN returns 204 and the version is gone`() {
        val seqSetId = client.createSeqSet().andGetSeqSetId()

        client.deleteSeqSet("$seqSetId.1")
            .andExpect(status().isNoContent)
        client.getSeqSet("$seqSetId.1")
            .andExpect(status().isNotFound)
    }

    @Test
    fun `GIVEN a SeqSet version with a DOI WHEN deleting it THEN returns 422`() {
        val seqSetId = client.createSeqSet().andGetSeqSetId()
        client.createSeqSetDOI("$seqSetId.1")
            .andExpect(status().isOk)

        client.deleteSeqSet("$seqSetId.1")
            .andExpect(status().isUnprocessableContent)
    }

    @Test
    fun `WHEN validating records THEN returns 204`() {
        client.validateSeqSetRecords()
            .andExpect(status().isNoContent)
    }

    @Test
    fun `WHEN validating no records THEN returns 422`() {
        client.validateSeqSetRecords(records = emptyList())
            .andExpect(status().isUnprocessableContent)
    }

    @Test
    fun `GIVEN a SeqSet WHEN adding a citation source THEN returns it with the cited SeqSet`() {
        val seqSetId = client.createSeqSet().andGetSeqSetId()

        client.addSeqSetCitation(listOf("$seqSetId.1"))
            .andExpect(status().isOk)
            .andExpect(jsonPath("\$.source.doi").value(V1_CITATION_SOURCE.doi))
            .andExpect(jsonPath("\$.source.title").value(V1_CITATION_SOURCE.title))
            .andExpect(jsonPath("\$.source.year").value(V1_CITATION_SOURCE.year))
            .andExpect(jsonPath("\$.source.contributors[0].givenName").value("Jane"))
            .andExpect(jsonPath("\$.source.contributors[0].surname").value("Doe"))
            .andExpect(jsonPath("\$.source.journal").value(V1_CITATION_SOURCE.journal))
            .andExpect(jsonPath("\$.seqSets.size()", `is`(1)))
            .andExpect(jsonPath("\$.seqSets[0].seqSetId").value(seqSetId))
            .andExpect(jsonPath("\$.seqSets[0].version").value(1))
            .andExpect(jsonPath("\$.seqSets[0].doi", `is`(nullValue())))
            .andExpect(jsonPath("\$.origin").value("CURATED"))
    }

    @Test
    fun `WHEN adding a citation source for a SeqSet that does not exist THEN returns 404`() {
        client.addSeqSetCitation(listOf("$NON_EXISTENT_SEQSET_ID.1"))
            .andExpect(status().isNotFound)
    }

    @Test
    fun `GIVEN a SeqSet WHEN adding a citation source with an unversioned SeqSet ID THEN returns 422`() {
        val seqSetId = client.createSeqSet().andGetSeqSetId()

        client.addSeqSetCitation(listOf(seqSetId))
            .andExpect(status().isUnprocessableContent)
    }

    @Test
    fun `GIVEN a citation source WHEN listing all citation sources THEN returns it with the cited SeqSet`() {
        val seqSetId = createSeqSetWithTwoVersions()
        client.addSeqSetCitation(listOf("$seqSetId.1"))

        client.getAllSeqSetCitations()
            .andExpect(status().isOk)
            .andExpect(jsonPath("\$.size()", `is`(1)))
            .andExpect(jsonPath("\$[0].source.doi").value(V1_CITATION_SOURCE.doi))
            .andExpect(jsonPath("\$[0].seqSets.size()", `is`(1)))
            .andExpect(jsonPath("\$[0].seqSets[0].seqSetId").value(seqSetId))
            .andExpect(jsonPath("\$[0].seqSets[0].version").value(1))
            .andExpect(jsonPath("\$[0].origin").value("CURATED"))
    }

    @Test
    fun `GIVEN a cited SeqSet version WHEN getting citations THEN returns those of the requested or latest version`() {
        val seqSetId = createSeqSetWithTwoVersions()
        val latestSource = V1_CITATION_SOURCE.copy(doi = "10.5678/v1LatestCitationSource")
        client.addSeqSetCitation(listOf("$seqSetId.1"))
            .andExpect(status().isOk)
        client.addSeqSetCitation(listOf("$seqSetId.2"), source = latestSource)
            .andExpect(status().isOk)

        client.getSeqSetCitations("$seqSetId.1")
            .andExpect(status().isOk)
            .andExpect(jsonPath("\$.size()", `is`(1)))
            .andExpect(jsonPath("\$[0].doi").value(V1_CITATION_SOURCE.doi))
            .andExpect(jsonPath("\$[0].title").value(V1_CITATION_SOURCE.title))
            .andExpect(jsonPath("\$[0].year").value(V1_CITATION_SOURCE.year))
            .andExpect(jsonPath("\$[0].contributors[0].givenName").value("Jane"))
            .andExpect(jsonPath("\$[0].contributors[0].surname").value("Doe"))
            .andExpect(jsonPath("\$[0].journal").value(V1_CITATION_SOURCE.journal))
        client.getSeqSetCitations(seqSetId)
            .andExpect(status().isOk)
            .andExpect(jsonPath("\$.size()", `is`(1)))
            .andExpect(jsonPath("\$[0].doi").value(latestSource.doi))
    }

    @Test
    fun `GIVEN a citation source WHEN deleting it THEN returns 204 and it is gone`() {
        val seqSetId = client.createSeqSet().andGetSeqSetId()
        client.addSeqSetCitation(listOf("$seqSetId.1"))

        client.deleteSeqSetCitation()
            .andExpect(status().isNoContent)
        client.getAllSeqSetCitations()
            .andExpect(status().isOk)
            .andExpect(jsonPath("\$.size()", `is`(0)))
    }

    @Test
    fun `WHEN deleting a citation source without giving its DOI THEN returns 400`() {
        client.deleteSeqSetCitation(sourceDOI = null)
            .andExpect(status().isBadRequest)
    }

    @Test
    fun `WHEN deleting a citation source that does not exist THEN returns 404`() {
        client.deleteSeqSetCitation()
            .andExpect(status().isNotFound)
    }

    @Test
    fun `GIVEN a cited SeqSet WHEN getting the citations of one of its sequence entries THEN returns the source`() {
        val seqSetId = client.createSeqSet().andGetSeqSetId()
        client.addSeqSetCitation(listOf("$seqSetId.1"))

        client.getSequenceCitations("LOC_000001")
            .andExpect(status().isOk)
            .andExpect(jsonPath("\$.size()", `is`(1)))
            .andExpect(jsonPath("\$[0].source.doi").value(V1_CITATION_SOURCE.doi))
            .andExpect(jsonPath("\$[0].seqSets.size()", `is`(1)))
            .andExpect(jsonPath("\$[0].seqSets[0].seqSetId").value(seqSetId))
            .andExpect(jsonPath("\$[0].seqSets[0].version").value(1))
            .andExpect(jsonPath("\$[0].seqSets[0].accession").value("LOC_000001.1"))
    }

    @Test
    fun `WHEN getting the citations of a sequence entry with a versioned accession THEN returns 400`() {
        client.getSequenceCitations("LOC_000001.1")
            .andExpect(status().isBadRequest)
            .andExpect(jsonPath("\$.detail").value("Invalid accession 'LOC_000001.1', must not include a version"))
    }

    private fun createSeqSetWithTwoVersions(): String {
        val seqSetId = client.createSeqSet().andGetSeqSetId()
        client.updateSeqSet(seqSetId, UPDATED_SEQSET)
            .andExpect(status().isOk)
        return seqSetId
    }

    private fun ResultActions.andGetSeqSetId(): String =
        JsonPath.read(andReturn().response.contentAsString, "\$.seqSetId")

    companion object {
        data class Scenario(
            val name: String,
            val requiresVersion: Boolean = false,
            val call: (client: SeqSetsControllerClient, seqSetId: String, jwt: String?) -> ResultActions,
        ) {
            fun pathId(seqSetId: String) = if (requiresVersion) "$seqSetId.1" else seqSetId

            override fun toString() = name
        }

        data class BodyScenario(
            val name: String,
            val call: (
                client: SeqSetsControllerClient,
                seqSetId: String,
                body: String,
                contentType: String,
            ) -> ResultActions,
        ) {
            override fun toString() = name
        }

        private val getSeqSet = Scenario("getSeqSet") { client, seqSetId, jwt ->
            client.getSeqSet(seqSetId, jwt = jwt)
        }
        private val getSeqSetRecords = Scenario("getSeqSetRecords") { client, seqSetId, jwt ->
            client.getSeqSetRecords(seqSetId, jwt = jwt)
        }
        private val getSeqSetCitations = Scenario("getSeqSetCitations") { client, seqSetId, jwt ->
            client.getSeqSetCitations(seqSetId, jwt = jwt)
        }
        private val getSeqSetVersions = Scenario("getSeqSetVersions") { client, seqSetId, jwt ->
            client.getSeqSetVersions(seqSetId, jwt = jwt)
        }
        private val getSeqSetAuthor = Scenario("getSeqSetAuthor") { client, seqSetId, jwt ->
            client.getSeqSetAuthor(seqSetId, jwt = jwt)
        }
        private val getUserSeqSets = Scenario("getUserSeqSets") { client, _, jwt -> client.getUserSeqSets(jwt = jwt) }
        private val createSeqSet = Scenario("createSeqSet") { client, _, jwt -> client.createSeqSet(jwt = jwt) }
        private val updateSeqSet = Scenario("updateSeqSet") { client, seqSetId, jwt ->
            client.updateSeqSet(seqSetId, UPDATED_SEQSET, jwt = jwt)
        }
        private val createSeqSetDOI = Scenario("createSeqSetDOI", requiresVersion = true) { client, seqSetId, jwt ->
            client.createSeqSetDOI(seqSetId, jwt = jwt)
        }
        private val deleteSeqSet = Scenario("deleteSeqSet", requiresVersion = true) { client, seqSetId, jwt ->
            client.deleteSeqSet(seqSetId, jwt = jwt)
        }
        private val validateSeqSetRecords = Scenario("validateSeqSetRecords") { client, _, jwt ->
            client.validateSeqSetRecords(jwt = jwt)
        }
        private val getAllSeqSetCitations = Scenario("getAllSeqSetCitations") { client, _, jwt ->
            client.getAllSeqSetCitations(jwt = jwt)
        }
        private val addSeqSetCitation = Scenario("addSeqSetCitation") { client, seqSetId, jwt ->
            client.addSeqSetCitation(listOf("$seqSetId.1"), jwt = jwt)
        }
        private val deleteSeqSetCitation = Scenario("deleteSeqSetCitation") { client, _, jwt ->
            client.deleteSeqSetCitation(jwt = jwt)
        }
        private val getSequenceCitations = Scenario("getSequenceCitations") { client, _, jwt ->
            client.getSequenceCitations("LOC_000001", jwt = jwt)
        }

        @JvmStatic
        fun endpointsRequiringAuthentication(): List<Scenario> = listOf(
            getUserSeqSets,
            createSeqSet,
            updateSeqSet,
            createSeqSetDOI,
            deleteSeqSet,
            validateSeqSetRecords,
            getAllSeqSetCitations,
            addSeqSetCitation,
            deleteSeqSetCitation,
        )

        @JvmStatic
        fun publicEndpoints(): List<Scenario> = listOf(
            getSeqSet,
            getSeqSetRecords,
            getSeqSetCitations,
            getSeqSetVersions,
            getSeqSetAuthor,
            getSequenceCitations,
        )

        @JvmStatic
        fun endpointsWithSeqSetId(): List<Scenario> = listOf(
            getSeqSet,
            getSeqSetRecords,
            getSeqSetCitations,
            getSeqSetVersions,
            getSeqSetAuthor,
            updateSeqSet,
            createSeqSetDOI,
            deleteSeqSet,
        )

        @JvmStatic
        fun endpointsRequiringUnversionedSeqSetId(): List<Scenario> = listOf(getSeqSetVersions, updateSeqSet)

        @JvmStatic
        fun endpointsRequiringVersionedSeqSetId(): List<Scenario> = listOf(createSeqSetDOI, deleteSeqSet)

        @JvmStatic
        fun endpointsAcceptingVersionedSeqSetId(): List<Scenario> =
            listOf(getSeqSet, getSeqSetRecords, getSeqSetCitations, getSeqSetAuthor, createSeqSetDOI, deleteSeqSet)

        @JvmStatic
        fun endpointsRequiringCreator(): List<Scenario> = listOf(updateSeqSet, createSeqSetDOI, deleteSeqSet)

        @JvmStatic
        fun endpointsRequiringSuperuser(): List<Scenario> =
            listOf(getAllSeqSetCitations, addSeqSetCitation, deleteSeqSetCitation)

        private val createSeqSetWithBody = BodyScenario("createSeqSet") { client, _, body, contentType ->
            client.createSeqSet(body = body, contentType = contentType)
        }
        private val updateSeqSetWithBody = BodyScenario("updateSeqSet") { client, seqSetId, body, contentType ->
            client.updateSeqSet(seqSetId, body = body, contentType = contentType)
        }
        private val validateSeqSetRecordsWithBody =
            BodyScenario("validateSeqSetRecords") { client, _, body, contentType ->
                client.validateSeqSetRecords(body = body, contentType = contentType)
            }

        private val addSeqSetCitationWithBody = BodyScenario("addSeqSetCitation") { client, _, body, contentType ->
            client.addSeqSetCitation(emptyList(), body = body, contentType = contentType)
        }

        @JvmStatic
        fun endpointsWithRequestBody(): List<BodyScenario> = listOf(
            createSeqSetWithBody,
            updateSeqSetWithBody,
            validateSeqSetRecordsWithBody,
            addSeqSetCitationWithBody,
        )

        @JvmStatic
        fun endpointsWithSeqSetRequestBody(): List<BodyScenario> = listOf(createSeqSetWithBody, updateSeqSetWithBody)
    }
}
