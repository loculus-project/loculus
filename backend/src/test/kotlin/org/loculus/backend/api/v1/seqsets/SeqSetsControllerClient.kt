package org.loculus.backend.api.v1.seqsets

import com.fasterxml.jackson.databind.ObjectMapper
import org.loculus.backend.config.V1_API_VERSION
import org.loculus.backend.testutil.jwtForDefaultUser
import org.loculus.backend.testutil.jwtForSuperUser
import org.loculus.backend.testutil.paramIfPresent
import org.loculus.backend.testutil.withAuth
import org.springframework.http.MediaType
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.ResultActions
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put

val V1_SUBMITTED_SEQSET = V1SubmittedSeqSet(
    name = "v1SeqSet",
    description = "v1Description",
    records = listOf(
        V1SubmittedSeqSetRecord(accession = "LOC_000001.1", isFocal = true),
        V1SubmittedSeqSetRecord(accession = "LOC_000002", isFocal = false),
    ),
)

val V1_CITATION_SOURCE = V1CitationSource(
    doi = "10.5678/v1CitationSource",
    title = "v1CitationTitle",
    year = 2026,
    contributors = listOf(V1CitationContributor(givenName = "Jane", surname = "Doe")),
    journal = "v1Journal",
)

class SeqSetsControllerClient(private val mockMvc: MockMvc, private val objectMapper: ObjectMapper) {
    fun getSeqSet(seqSetId: String, jwt: String? = jwtForDefaultUser): ResultActions =
        mockMvc.perform(get("/$V1_API_VERSION/seqsets/$seqSetId").withAuth(jwt))

    fun getSeqSetRecords(seqSetId: String, jwt: String? = jwtForDefaultUser): ResultActions =
        mockMvc.perform(get("/$V1_API_VERSION/seqsets/$seqSetId/records").withAuth(jwt))

    fun getSeqSetCitations(seqSetId: String, jwt: String? = jwtForDefaultUser): ResultActions =
        mockMvc.perform(get("/$V1_API_VERSION/seqsets/$seqSetId/citations").withAuth(jwt))

    fun getSeqSetVersions(seqSetId: String, jwt: String? = jwtForDefaultUser): ResultActions =
        mockMvc.perform(get("/$V1_API_VERSION/seqsets/$seqSetId/versions").withAuth(jwt))

    fun getSeqSetAuthor(seqSetId: String, jwt: String? = jwtForDefaultUser): ResultActions =
        mockMvc.perform(get("/$V1_API_VERSION/seqsets/$seqSetId/author").withAuth(jwt))

    fun getUserSeqSets(includePreviousVersions: Boolean? = null, jwt: String? = jwtForDefaultUser): ResultActions =
        mockMvc.perform(
            get("/$V1_API_VERSION/me/seqsets")
                .paramIfPresent("includePreviousVersions", includePreviousVersions?.toString())
                .withAuth(jwt),
        )

    fun createSeqSet(
        seqSet: V1SubmittedSeqSet = V1_SUBMITTED_SEQSET,
        jwt: String? = jwtForDefaultUser,
        body: String = objectMapper.writeValueAsString(seqSet),
        contentType: String = MediaType.APPLICATION_JSON_VALUE,
    ): ResultActions = mockMvc.perform(
        post("/$V1_API_VERSION/seqsets")
            .contentType(contentType)
            .content(body)
            .withAuth(jwt),
    )

    fun updateSeqSet(
        seqSetId: String,
        seqSet: V1SubmittedSeqSet = V1_SUBMITTED_SEQSET,
        jwt: String? = jwtForDefaultUser,
        body: String = objectMapper.writeValueAsString(seqSet),
        contentType: String = MediaType.APPLICATION_JSON_VALUE,
    ): ResultActions = mockMvc.perform(
        put("/$V1_API_VERSION/seqsets/$seqSetId")
            .contentType(contentType)
            .content(body)
            .withAuth(jwt),
    )

    fun createSeqSetDOI(seqSetId: String, jwt: String? = jwtForDefaultUser): ResultActions =
        mockMvc.perform(post("/$V1_API_VERSION/seqsets/$seqSetId/doi").withAuth(jwt))

    fun deleteSeqSet(seqSetId: String, jwt: String? = jwtForDefaultUser): ResultActions =
        mockMvc.perform(delete("/$V1_API_VERSION/seqsets/$seqSetId").withAuth(jwt))

    fun validateSeqSetRecords(
        records: List<V1SubmittedSeqSetRecord> = V1_SUBMITTED_SEQSET.records,
        jwt: String? = jwtForDefaultUser,
        body: String = objectMapper.writeValueAsString(records),
        contentType: String = MediaType.APPLICATION_JSON_VALUE,
    ): ResultActions = mockMvc.perform(
        post("/$V1_API_VERSION/seqsets/records/validate")
            .contentType(contentType)
            .content(body)
            .withAuth(jwt),
    )

    fun getAllSeqSetCitations(jwt: String? = jwtForSuperUser): ResultActions =
        mockMvc.perform(get("/$V1_API_VERSION/admin/seqsets/citations").withAuth(jwt))

    fun addSeqSetCitation(
        seqSetIds: List<String>,
        source: V1CitationSource = V1_CITATION_SOURCE,
        jwt: String? = jwtForSuperUser,
        body: String = objectMapper.writeValueAsString(V1AddSeqSetCitationRequest(source, seqSetIds)),
        contentType: String = MediaType.APPLICATION_JSON_VALUE,
    ): ResultActions = mockMvc.perform(
        post("/$V1_API_VERSION/admin/seqsets/citations")
            .contentType(contentType)
            .content(body)
            .withAuth(jwt),
    )

    fun deleteSeqSetCitation(
        sourceDOI: String? = V1_CITATION_SOURCE.doi,
        jwt: String? = jwtForSuperUser,
    ): ResultActions = mockMvc.perform(
        delete("/$V1_API_VERSION/admin/seqsets/citations")
            .paramIfPresent("sourceDOI", sourceDOI)
            .withAuth(jwt),
    )

    fun getSequenceCitations(accession: String, jwt: String? = jwtForDefaultUser): ResultActions =
        mockMvc.perform(get("/$V1_API_VERSION/seq/$accession/citations").withAuth(jwt))
}
