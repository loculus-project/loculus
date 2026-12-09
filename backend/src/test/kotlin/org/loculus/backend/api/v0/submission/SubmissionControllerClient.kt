package org.loculus.backend.api.v0.submission

import com.fasterxml.jackson.databind.ObjectMapper
import org.loculus.backend.testutil.DEFAULT_EXTERNAL_METADATA_UPDATER
import org.loculus.backend.testutil.DEFAULT_GROUP_NAME
import org.loculus.backend.testutil.DEFAULT_ORGANISM
import org.loculus.backend.testutil.DEFAULT_PIPELINE_VERSION
import org.loculus.backend.testutil.addOrganismToPath
import org.loculus.backend.testutil.jwtForDefaultUser
import org.loculus.backend.testutil.jwtForExternalMetadataUpdatePipeline
import org.loculus.backend.testutil.jwtForProcessingPipeline
import org.loculus.backend.testutil.jwtForSiloImporter
import org.loculus.backend.testutil.paramIfPresent
import org.loculus.backend.testutil.withAuth
import org.loculus.backend.types.AccessionVersion
import org.loculus.backend.types.AccessionVersionInterface
import org.loculus.backend.types.ApproveDataScope
import org.loculus.backend.types.DataUseTerms
import org.loculus.backend.types.DeleteSequenceScope
import org.loculus.backend.types.EditedSequenceEntryData
import org.loculus.backend.types.ExternalSubmittedData
import org.loculus.backend.types.ProcessingResult
import org.loculus.backend.types.Status
import org.loculus.backend.types.SubmittedProcessedData
import org.loculus.backend.types.UnprocessedData
import org.loculus.backend.utils.Accession
import org.springframework.http.MediaType
import org.springframework.mock.web.MockMultipartFile
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.ResultActions
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.head
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

class SubmissionControllerClient(private val mockMvc: MockMvc, private val objectMapper: ObjectMapper) {
    private data class ClaimedEntry(
        val organism: String,
        val pipelineVersion: Long,
        val accession: Accession,
        val version: Long,
    )

    // Claim ids per entry, substituted for the placeholder on submit.
    private val processingAttempts = ConcurrentHashMap<ClaimedEntry, UUID>()

    fun submit(
        metadataFile: MockMultipartFile,
        sequencesFile: MockMultipartFile? = null,
        organism: String = DEFAULT_ORGANISM,
        groupId: Int,
        dataUseTerm: DataUseTerms = DataUseTerms.Open,
        jwt: String? = jwtForDefaultUser,
    ): ResultActions = mockMvc.perform(
        multipart(addOrganismToPath("/submit", organism = organism))
            .apply {
                sequencesFile?.let { file(sequencesFile) }
            }
            .file(metadataFile)
            .param("groupId", groupId.toString())
            .param("dataUseTermsType", dataUseTerm.type.name)
            .paramIfPresent(
                "restrictedUntil",
                when (dataUseTerm) {
                    is DataUseTerms.Restricted -> dataUseTerm.restrictedUntil.toString()
                    else -> null
                },
            )
            .withAuth(jwt),
    )

    fun submitWithoutDataUseTerms(
        metadataFile: MockMultipartFile,
        sequencesFile: MockMultipartFile? = null,
        organism: String = DEFAULT_ORGANISM,
        groupId: Int,
        jwt: String? = jwtForDefaultUser,
    ): ResultActions = mockMvc.perform(
        multipart(addOrganismToPath("/submit", organism = organism))
            .apply {
                sequencesFile?.let { file(sequencesFile) }
            }
            .file(metadataFile)
            .param("groupId", groupId.toString())
            .withAuth(jwt),
    )

    fun extractUnprocessedData(
        numberOfSequenceEntries: Int,
        organism: String = DEFAULT_ORGANISM,
        pipelineVersion: Long = DEFAULT_PIPELINE_VERSION,
        ifNoneMatch: String? = null,
        jwt: String? = jwtForProcessingPipeline,
    ): ResultActions {
        val requestBuilder = post(addOrganismToPath("/extract-unprocessed-data", organism = organism))
            .withAuth(jwt)
            .param("numberOfSequenceEntries", numberOfSequenceEntries.toString())
            .param("pipelineVersion", pipelineVersion.toString())

        if (ifNoneMatch != null) {
            requestBuilder.header("If-None-Match", ifNoneMatch)
        }

        return mockMvc.perform(requestBuilder)
    }

    fun rememberProcessingAttempts(claimedData: List<UnprocessedData>, organism: String, pipelineVersion: Long) {
        claimedData.forEach {
            processingAttempts[
                ClaimedEntry(organism, pipelineVersion, it.accession, it.version),
            ] = it.processingAttemptId
        }
    }

    fun submitProcessedData(
        vararg submittedProcessedData: SubmittedProcessedData,
        organism: String = DEFAULT_ORGANISM,
        pipelineVersion: Long = DEFAULT_PIPELINE_VERSION,
        jwt: String? = jwtForProcessingPipeline,
    ): ResultActions {
        val dataWithProcessingAttempts = submittedProcessedData.map {
            if (it.processingAttemptId != TEST_PROCESSING_ATTEMPT_ID) {
                it
            } else {
                it.copy(
                    processingAttemptId = processingAttempts[
                        ClaimedEntry(organism, pipelineVersion, it.accession, it.version),
                    ] ?: TEST_PROCESSING_ATTEMPT_ID,
                )
            }
        }
        val stringContent = dataWithProcessingAttempts.joinToString("\n") { objectMapper.writeValueAsString(it) }

        return submitProcessedDataRaw(stringContent, organism, pipelineVersion, jwt)
    }

    fun submitExternalMetadata(
        vararg submittedExternalMetadata: ExternalSubmittedData,
        organism: String = DEFAULT_ORGANISM,
        externalMetadataUpdater: String = DEFAULT_EXTERNAL_METADATA_UPDATER,
        jwt: String? = jwtForExternalMetadataUpdatePipeline,
    ): ResultActions {
        val stringContent =
            submittedExternalMetadata.joinToString("\n") { objectMapper.writeValueAsString(it) }

        return submitExternalMetadataRaw(stringContent, organism, externalMetadataUpdater, jwt)
    }

    fun submitProcessedDataRaw(
        submittedProcessedData: String,
        organism: String = DEFAULT_ORGANISM,
        pipelineVersion: Long = DEFAULT_PIPELINE_VERSION,
        jwt: String? = jwtForProcessingPipeline,
    ): ResultActions = mockMvc.perform(
        post(addOrganismToPath("/submit-processed-data", organism = organism))
            .param("pipelineVersion", pipelineVersion.toString())
            .contentType(MediaType.APPLICATION_NDJSON_VALUE)
            .withAuth(jwt)
            .content(submittedProcessedData),
    )

    fun submitExternalMetadataRaw(
        submittedExternalMetadata: String,
        organism: String = DEFAULT_ORGANISM,
        externalMetadataUpdater: String = DEFAULT_EXTERNAL_METADATA_UPDATER,
        jwt: String? = jwtForExternalMetadataUpdatePipeline,
    ): ResultActions = mockMvc.perform(
        post(addOrganismToPath("/submit-external-metadata", organism = organism))
            .param("externalMetadataUpdater", externalMetadataUpdater)
            .contentType(MediaType.APPLICATION_NDJSON_VALUE)
            .withAuth(jwt)
            .content(submittedExternalMetadata),
    )

    fun getSequenceEntries(
        organism: String = DEFAULT_ORGANISM,
        groupIdsFilter: List<Int>? = null,
        statusesFilter: List<Status>? = null,
        processingResultFilter: List<ProcessingResult>? = null,
        jwt: String? = jwtForDefaultUser,
        page: Int? = null,
        size: Int? = null,
        includeReviewData: Boolean? = null,
    ): ResultActions = mockMvc.perform(
        get(addOrganismToPath("/get-sequences", organism = organism))
            .withAuth(jwt)
            .paramIfPresent("groupIdsFilter", groupIdsFilter?.joinToString(",") { it.toString() })
            .paramIfPresent("statusesFilter", statusesFilter?.joinToString(",") { it.name })
            .paramIfPresent("processingResultFilter", processingResultFilter?.joinToString(",") { it.name })
            .paramIfPresent("page", page?.toString())
            .paramIfPresent("size", size?.toString())
            .paramIfPresent("includeReviewData", includeReviewData?.toString()),
    )

    fun getReviewData(
        organism: String = DEFAULT_ORGANISM,
        groupIdsFilter: List<Int>? = null,
        statusesFilter: List<Status>? = null,
        processingResultFilter: List<ProcessingResult>? = null,
        jwt: String? = jwtForDefaultUser,
        page: Int? = null,
        size: Int? = null,
    ): ResultActions = mockMvc.perform(
        get(addOrganismToPath("/review-data", organism = organism))
            .withAuth(jwt)
            .paramIfPresent("groupIdsFilter", groupIdsFilter?.joinToString(",") { it.toString() })
            .paramIfPresent("statusesFilter", statusesFilter?.joinToString(",") { it.name })
            .paramIfPresent("processingResultFilter", processingResultFilter?.joinToString(",") { it.name })
            .paramIfPresent("page", page?.toString())
            .paramIfPresent("size", size?.toString()),
    )

    fun getSequenceEntryToEdit(
        accession: Accession,
        version: Long,
        organism: String = DEFAULT_ORGANISM,
        groupName: String = DEFAULT_GROUP_NAME,
        jwt: String? = jwtForDefaultUser,
    ): ResultActions = mockMvc.perform(
        get(addOrganismToPath("/get-data-to-edit/$accession/$version", organism = organism))
            .withAuth(jwt)
            .param("groupName", groupName),
    )

    fun submitEditedSequenceEntryVersion(
        editedData: EditedSequenceEntryData,
        organism: String = DEFAULT_ORGANISM,
        jwt: String? = jwtForDefaultUser,
    ): ResultActions = mockMvc.perform(
        post(addOrganismToPath("/submit-edited-data", organism = organism))
            .withAuth(jwt)
            .contentType(MediaType.APPLICATION_JSON)
            .content(objectMapper.writeValueAsString(editedData)),
    )

    fun approveProcessedSequenceEntries(
        scope: ApproveDataScope,
        accessionVersionsFilter: List<AccessionVersionInterface>? = null,
        submitterNamesFilter: List<String>? = null,
        organism: String = DEFAULT_ORGANISM,
        jwt: String? = jwtForDefaultUser,
    ): ResultActions = mockMvc.perform(
        post(addOrganismToPath("/approve-processed-data", organism = organism))
            .contentType(MediaType.APPLICATION_JSON)
            .content(
                """{
                    "accessionVersionsFilter": ${serialize(accessionVersionsFilter)},
                    ${
                    submitterNamesFilter?.let {
                        """"submitterNamesFilter": [${it.joinToString(",") { name -> "\"$name\"" }}],"""
                    } ?: ""
                }
                    "scope": "$scope"
                }""",
            )
            .withAuth(jwt),
    )

    fun revokeSequenceEntries(
        listOfSequenceEntriesToRevoke: List<Accession>,
        organism: String = DEFAULT_ORGANISM,
        jwt: String? = jwtForDefaultUser,
        versionComment: String? = null,
    ): ResultActions = mockMvc.perform(
        post(addOrganismToPath("/revoke", organism = organism))
            .contentType(MediaType.APPLICATION_JSON)
            .content(
                """{"accessions":${
                    objectMapper.writeValueAsString(
                        listOfSequenceEntriesToRevoke,
                    )
                }, "versionComment":${objectMapper.writeValueAsString(versionComment)}}""",
            )
            .withAuth(jwt),
    )

    fun getReleasedData(
        organism: String = DEFAULT_ORGANISM,
        compression: String? = null,
        ifNoneMatch: String? = null,
    ): ResultActions = mockMvc.perform(
        get(addOrganismToPath("/get-released-data", organism = organism))
            .also {
                if (compression != null) it.param("compression", compression)
            }
            .also {
                if (ifNoneMatch != null) it.header("If-None-Match", ifNoneMatch)
            },
    )

    fun headReleasedDataChanges(organism: String = DEFAULT_ORGANISM, ifNoneMatch: String? = null): ResultActions =
        mockMvc.perform(
            head(addOrganismToPath("/get-released-data-changes", organism = organism))
                .also {
                    if (ifNoneMatch != null) it.header("If-None-Match", ifNoneMatch)
                },
        )

    fun getReleasedDataChanges(
        knownHashes: Map<String, String> = emptyMap(),
        organism: String = DEFAULT_ORGANISM,
        jwt: String? = jwtForSiloImporter,
    ): ResultActions = mockMvc.perform(
        post(addOrganismToPath("/get-released-data-changes", organism = organism))
            .withAuth(jwt)
            .contentType(MediaType.APPLICATION_JSON)
            .content(objectMapper.writeValueAsString(knownHashes)),
    )

    fun deleteSequenceEntries(
        scope: DeleteSequenceScope,
        accessionVersionsFilter: List<AccessionVersionInterface>? = null,
        organism: String = DEFAULT_ORGANISM,
        jwt: String? = jwtForDefaultUser,
    ): ResultActions = mockMvc.perform(
        delete(addOrganismToPath("/delete-sequence-entry-versions", organism = organism))
            .withAuth(jwt)
            .contentType(MediaType.APPLICATION_JSON)
            .content(
                """
                    {
                        "accessionVersionsFilter": ${serialize(accessionVersionsFilter)},
                        "scope": "$scope"
                    }
                """.trimMargin(),
            ),
    )

    fun reviseSequenceEntries(
        metadataFile: MockMultipartFile,
        sequencesFile: MockMultipartFile?,
        organism: String = DEFAULT_ORGANISM,
        jwt: String? = jwtForDefaultUser,
    ): ResultActions = mockMvc.perform(
        multipart(addOrganismToPath("/revise", organism = organism))
            .apply {
                sequencesFile?.let { file(sequencesFile) }
            }
            .file(metadataFile)
            .withAuth(jwt),
    )

    fun getSubmittedMetadata(
        organism: String = DEFAULT_ORGANISM,
        jwt: String? = jwtForDefaultUser,
        groupIdsFilter: List<Int>? = null,
        statusesFilter: List<Status>? = null,
        accessionVersionsFilter: List<String>? = null,
        fields: List<String>? = null,
        compression: String? = null,
    ): ResultActions = mockMvc.perform(
        get(addOrganismToPath("/get-submitted-metadata", organism = organism))
            .withAuth(jwt)
            .also {
                if (compression != null) it.param("compression", compression)
            }
            .paramIfPresent("groupIdsFilter", groupIdsFilter?.joinToString(",") { it.toString() })
            .paramIfPresent("statusesFilter", statusesFilter?.joinToString(",") { it.name })
            .paramIfPresent("accessionVersionsFilter", accessionVersionsFilter?.joinToString(","))
            .paramIfPresent("fields", fields?.joinToString(",")),
    )

    fun getSubmittedData(
        organism: String = DEFAULT_ORGANISM,
        jwt: String? = jwtForDefaultUser,
        groupId: Int,
        accessionVersionsFilter: List<AccessionVersionInterface>,
    ): ResultActions = getSubmittedDataWithBody(
        organism = organism,
        jwt = jwt,
        body = objectMapper.writeValueAsString(
            mapOf(
                "groupId" to groupId,
                "accessionVersionsFilter" to accessionVersionsFilter.map {
                    mapOf("accession" to it.accession, "version" to it.version)
                },
            ),
        ),
    )

    fun getSubmittedDataWithBody(
        organism: String = DEFAULT_ORGANISM,
        jwt: String? = jwtForDefaultUser,
        body: String,
    ): ResultActions = mockMvc.perform(
        post(addOrganismToPath("/get-submitted-data", organism = organism))
            .withAuth(jwt)
            .contentType(MediaType.APPLICATION_JSON)
            .content(body),
    )

    private fun serialize(listOfSequencesToApprove: List<AccessionVersionInterface>? = null): String =
        if (listOfSequencesToApprove != null) {
            objectMapper.writeValueAsString(
                listOfSequencesToApprove.map { AccessionVersion(it.accession, it.version) },
            )
        } else {
            "null"
        }
}
