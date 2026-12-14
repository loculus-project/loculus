package org.loculus.backend.query

import com.fasterxml.jackson.module.kotlin.readValue
import com.ninjasquad.springmockk.MockkBean
import io.mockk.every
import org.hamcrest.MatcherAssert.assertThat
import org.hamcrest.Matchers.`is`
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.keycloak.representations.idm.UserRepresentation
import org.loculus.backend.api.v0.groups.GroupManagementControllerClient
import org.loculus.backend.api.v0.groups.NEW_GROUP
import org.loculus.backend.api.v0.submission.SubmissionControllerClient
import org.loculus.backend.api.v0.submission.SubmissionConvenienceClient
import org.loculus.backend.config.BackendConfig
import org.loculus.backend.model.ReleasedDataModel
import org.loculus.backend.service.KeycloakAdapter
import org.loculus.backend.service.submission.CompressionService
import org.loculus.backend.testutil.DEFAULT_ORGANISM
import org.loculus.backend.testutil.EndpointTest
import org.loculus.backend.testutil.expectNdjsonAndGetContent
import org.loculus.backend.testutil.jacksonObjectMapper
import org.loculus.backend.types.ReleasedData
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.http.MediaType
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status

private const val CONFIG = "src/test/resources/query_engine_config.json"

@EndpointTest(
    properties = [
        "loculus.query-engine.enabled=true",
        "loculus.query-engine.config-path=$CONFIG",
        "loculus.query-engine.refresh-interval-ms=3600000",
    ],
)
class QueryEngineEndpointTest(
    @Autowired private val mockMvc: MockMvc,
    @Autowired private val engine: QueryEngineService,
    @Autowired private val convenienceClient: SubmissionConvenienceClient,
    @Autowired private val submissionControllerClient: SubmissionControllerClient,
    @Autowired private val groupClient: GroupManagementControllerClient,
    @Autowired private val releasedDataModel: ReleasedDataModel,
    @Autowired private val compressionService: CompressionService,
    @Autowired private val backendConfig: BackendConfig,
) {
    @MockkBean
    lateinit var keycloakAdapter: KeycloakAdapter

    private val fields =
        listOf("accessionVersion", "versionStatus", "isRevocation", "groupName", "country", "date", "age")

    @BeforeEach
    fun setup() {
        every { keycloakAdapter.getUsersWithName(any()) } returns listOf(UserRepresentation())
        // the tests empty the database with TRUNCATE, which the change triggers do not see
        engine.forceFullReload()
    }

    @Test
    fun `GIVEN releases, revisions, revocations and a group rename THEN the engine follows them`() {
        engine.refresh()
        assertThat(details(), `is`(emptyList()))

        val released = convenienceClient.prepareDefaultSequenceEntriesToApprovedForRelease()
        engine.refresh()
        assertThat(details(), `is`(releasedMetadata()))

        convenienceClient.reviseAndProcessDefaultSequenceEntries(released.map { it.accession })
        convenienceClient.revokeSequenceEntries(listOf(released[4].accession)).let { revocations ->
            convenienceClient.approveProcessedSequenceEntries(revocations)
        }
        engine.refresh()
        assertThat(details(), `is`(releasedMetadata()))

        val groupId = releasedData().first().metadata["groupId"]!!.asInt()
        groupClient.updateGroup(groupId, NEW_GROUP.copy(groupName = "renamed group")).andExpect(status().isOk)
        engine.refresh()
        assertThat(details(), `is`(releasedMetadata()))
        assertThat(details().map { it["groupName"] }.toSet(), `is`(setOf("renamed group")))

        // a second replica gets the same rows from what the first one projected, without projecting anything itself
        val replica =
            QueryEngineService(
                releasedDataModel,
                compressionService,
                backendConfig,
                jacksonObjectMapper,
                CONFIG,
                3_600_000,
            )
        replica.refresh()
        val replicaRows = LapisQueries(replica.data(DEFAULT_ORGANISM)).details(
            LapisRequest(
                mapOf("fields" to fields, "orderBy" to listOf("accessionVersion")),
                replica.data(DEFAULT_ORGANISM),
            ),
        ).rows.toList()
        assertThat(
            jacksonObjectMapper.writeValueAsString(replicaRows),
            `is`(jacksonObjectMapper.writeValueAsString(details().map { it.values.toList() })),
        )
    }

    @Test
    fun `GIVEN released data THEN answers filters, aggregations and sequences like the released data`() {
        convenienceClient.prepareDefaultSequenceEntriesToApprovedForRelease()
        engine.refresh()
        val data = releasedData()
        val country = data.first().metadata["country"]!!.asText()

        val viaGet = mockMvc.perform(get("/$DEFAULT_ORGANISM/lapis/sample/aggregated").param("country", country))
            .andExpect(status().isOk).andReturn().response.contentAsString
        assertThat(
            jacksonObjectMapper.readTree(viaGet)["data"][0]["count"].asInt(),
            `is`(data.count { it.metadata["country"]!!.asText() == country }),
        )

        val accessionVersion = data.first().metadata["accessionVersion"]!!.asText()
        val fasta = mockMvc.perform(
            post("/$DEFAULT_ORGANISM/lapis/sample/unalignedNucleotideSequences/main")
                .contentType(MediaType.APPLICATION_JSON)
                .content("""{"accessionVersion":"$accessionVersion"}"""),
        ).andExpect(status().isOk).andReturn().response.contentAsString
        assertThat(fasta, `is`(">$accessionVersion\n${data.first().unalignedNucleotideSequences["main"]}\n"))

        val invalid = listOf(
            "noSuchField" to "x",
            "minProportion" to "abc",
            "limit" to "-1",
            "offset" to "x",
            "country.regex" to "(",
        )
        for ((name, value) in invalid) {
            mockMvc.perform(get("/$DEFAULT_ORGANISM/lapis/sample/aggregated").param(name, value))
                .andExpect(status().isBadRequest)
        }

        val regexCount = mockMvc.perform(
            get("/$DEFAULT_ORGANISM/lapis/sample/aggregated").param("country.regex", "^${country.take(3)}"),
        ).andExpect(status().isOk).andReturn().response.contentAsString
        assertThat(
            jacksonObjectMapper.readTree(regexCount)["data"][0]["count"].asInt(),
            `is`(data.count { it.metadata["country"]!!.asText().startsWith(country.take(3)) }),
        )

        val disposition = mockMvc.perform(
            get("/$DEFAULT_ORGANISM/lapis/sample/details")
                .param("downloadAsFile", "true")
                .param("downloadFileBasename", "a\"b; c"),
        ).andExpect(status().isOk).andReturn().response.getHeader("Content-Disposition")
        assertThat(disposition, `is`("attachment; filename=\"a_b__c.json\""))
    }

    @Suppress("UNCHECKED_CAST")
    private fun details(): List<Map<String, Any?>> {
        val body = mockMvc.perform(
            post("/$DEFAULT_ORGANISM/lapis/sample/details")
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    jacksonObjectMapper.writeValueAsString(
                        mapOf(
                            "fields" to fields,
                            "orderBy" to listOf("accessionVersion"),
                        ),
                    ),
                ),
        ).andExpect(status().isOk).andReturn().response.contentAsString
        return jacksonObjectMapper.readValue<Map<String, Any?>>(body)["data"] as List<Map<String, Any?>>
    }

    private fun releasedData() = submissionControllerClient.getReleasedData().expectNdjsonAndGetContent<ReleasedData>()

    private fun releasedMetadata() = releasedData()
        .map { released ->
            fields.associateWith { jacksonObjectMapper.treeToValue(released.metadata[it], Any::class.java) }
        }
        .sortedBy { it["accessionVersion"] as String }
}
