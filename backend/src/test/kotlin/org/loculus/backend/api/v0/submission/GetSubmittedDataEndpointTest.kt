package org.loculus.backend.api.v0.submission

import org.hamcrest.CoreMatchers.containsString
import org.hamcrest.CoreMatchers.`is`
import org.hamcrest.MatcherAssert.assertThat
import org.hamcrest.Matchers.containsInAnyOrder
import org.hamcrest.Matchers.hasSize
import org.hamcrest.Matchers.matchesPattern
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.jetbrains.exposed.v1.jdbc.update
import org.junit.jupiter.api.Test
import org.loculus.backend.api.v0.groups.GroupManagementControllerClient
import org.loculus.backend.api.v0.groups.andGetGroupId
import org.loculus.backend.api.v0.submission.SubmitFiles.DefaultFiles
import org.loculus.backend.service.submission.SequenceEntriesTable
import org.loculus.backend.testutil.DEFAULT_ORGANISM
import org.loculus.backend.testutil.DUMMY_ORGANISM_MAIN_SEQUENCE
import org.loculus.backend.testutil.EndpointTest
import org.loculus.backend.testutil.ORGANISM_WITHOUT_CONSENSUS_SEQUENCES
import org.loculus.backend.testutil.OTHER_ORGANISM
import org.loculus.backend.testutil.expectUnauthorizedResponse
import org.loculus.backend.testutil.generateJwtFor
import org.loculus.backend.testutil.jwtForDefaultUser
import org.loculus.backend.types.AccessionVersion
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.http.HttpHeaders
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.content
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.header
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import org.testcontainers.shaded.org.awaitility.Awaitility.await
import java.io.ByteArrayInputStream
import java.util.zip.ZipInputStream

@EndpointTest
class GetSubmittedDataEndpointTest(
    @Autowired val convenienceClient: SubmissionConvenienceClient,
    @Autowired val submissionControllerClient: SubmissionControllerClient,
    @Autowired val groupManagementClient: GroupManagementControllerClient,
) {
    @Test
    fun `GIVEN invalid authorization token THEN returns 401 Unauthorized`() {
        val groupId = groupManagementClient.createNewGroup().andGetGroupId()
        expectUnauthorizedResponse {
            submissionControllerClient.getSubmittedData(
                groupId = groupId,
                accessionVersionsFilter = listOf(AccessionVersion("SOME_ACCESSION", 1)),
                jwt = it,
            )
        }
    }

    @Test
    fun `GIVEN user not in group THEN returns 403 Forbidden`() {
        val groupId = groupManagementClient.createNewGroup().andGetGroupId()
        val otherUserJwt = generateJwtFor("otherUser")
        groupManagementClient.createNewGroup(jwt = otherUserJwt)

        submissionControllerClient.getSubmittedData(
            groupId = groupId,
            accessionVersionsFilter = listOf(AccessionVersion("SOME_ACCESSION", 1)),
            jwt = otherUserJwt,
        )
            .andExpect(status().isForbidden)
    }

    @Test
    fun `WHEN accessionVersionsFilter is empty THEN returns 400 Bad Request`() {
        val groupId = groupManagementClient.createNewGroup().andGetGroupId()

        submissionControllerClient.getSubmittedData(groupId = groupId, accessionVersionsFilter = emptyList())
            .andExpect(status().isBadRequest)
            .andExpect(jsonPath("\$.detail", containsString("accessionVersionsFilter must not be empty")))
    }

    @Test
    fun `WHEN accessionVersionsFilter is missing THEN returns 400 Bad Request`() {
        val groupId = groupManagementClient.createNewGroup().andGetGroupId()

        submissionControllerClient.getSubmittedDataWithBody(body = """{"groupId": $groupId}""")
            .andExpect(status().isBadRequest)
            .andExpect(
                jsonPath("\$.detail", containsString("`accessionVersionsFilter` is required and must not be null.")),
            )
    }

    @Test
    fun `WHEN only the removed accessionsFilter is sent THEN returns 400 Bad Request instead of all data`() {
        val groupId = groupManagementClient.createNewGroup().andGetGroupId()
        val accessionVersions = convenienceClient.prepareDefaultSequenceEntriesToApprovedForRelease(groupId = groupId)

        submissionControllerClient.getSubmittedDataWithBody(
            body = """{"groupId": $groupId, "accessionsFilter": ["${accessionVersions.first().accession}"]}""",
        )
            .andExpect(status().isBadRequest)
            .andExpect(
                jsonPath("\$.detail", containsString("`accessionVersionsFilter` is required and must not be null.")),
            )
    }

    @Test
    fun `GIVEN requested versions do not exist THEN returns zip with header-only metadata and empty sequences`() {
        val groupId = groupManagementClient.createNewGroup().andGetGroupId()

        val response = submissionControllerClient.getSubmittedData(
            groupId = groupId,
            accessionVersionsFilter = listOf(AccessionVersion("NON_EXISTENT", 1)),
        )
            .andExpect(status().isOk)
            .andExpect(content().contentType("application/zip"))
            .andReturn()
            .response

        await().until { response.isCommitted }

        val zipContent = response.contentAsByteArray
        val fileNames = getZipFileNames(zipContent)
        assertThat(fileNames, containsInAnyOrder("metadata.tsv", "sequences.fasta"))

        val (metadataTsv, sequencesFasta) = extractSubmittedDataZipContents(zipContent)

        assertThat(metadataTsv, containsString("id\taccession"))
        val metadataLines = metadataTsv.lines().filter { it.isNotBlank() }
        assertThat("metadata should only contain header row", metadataLines, hasSize(1))
        assertThat(sequencesFasta, `is`(""))
    }

    @Test
    fun `GIVEN data exists THEN returns zip with metadata TSV and sequences FASTA`() {
        val submissionResult = convenienceClient.submitDefaultFiles()
        val accessionVersions = convenienceClient.prepareDefaultSequenceEntriesToApprovedForRelease(
            groupId = submissionResult.groupId,
        )

        val response = submissionControllerClient.getSubmittedData(
            groupId = submissionResult.groupId,
            accessionVersionsFilter = accessionVersions,
        )
            .andExpect(status().isOk)
            .andExpect(content().contentType("application/zip"))
            .andExpect(
                header().string(
                    HttpHeaders.CONTENT_DISPOSITION,
                    matchesPattern(
                        "attachment; filename=\"$DEFAULT_ORGANISM" +
                            "_submitted_data_[0-9]{8}T[0-9]{6}Z\\.zip\"",
                    ),
                ),
            )
            .andReturn()
            .response

        await().until { response.isCommitted }

        val zipContent = response.contentAsByteArray
        val (metadataTsv, sequencesFasta) = extractSubmittedDataZipContents(zipContent)

        assertThat(metadataTsv, containsString("id\taccession"))
        val metadataLines = metadataTsv.lines().filter { it.isNotBlank() }
        assertThat(metadataLines, hasSize(DefaultFiles.NUMBER_OF_SEQUENCES + 1))
        assertThat(sequencesFasta, containsString(">"))
    }

    @Test
    fun `GIVEN unprocessed data was corrected after submission THEN returns corrected data`() {
        val groupId = groupManagementClient.createNewGroup().andGetGroupId()
        val accessionVersions = convenienceClient.prepareDefaultSequenceEntriesToApprovedForRelease(groupId = groupId)
        val correctedAccession = accessionVersions.first()

        transaction {
            val unprocessedData = SequenceEntriesTable
                .select(SequenceEntriesTable.submittedDataColumn)
                .where {
                    (SequenceEntriesTable.accessionColumn eq correctedAccession.accession) and
                        (SequenceEntriesTable.versionColumn eq correctedAccession.version)
                }
                .single()[SequenceEntriesTable.submittedDataColumn]!!

            SequenceEntriesTable.update(
                where = {
                    (SequenceEntriesTable.accessionColumn eq correctedAccession.accession) and
                        (SequenceEntriesTable.versionColumn eq correctedAccession.version)
                },
            ) {
                it[submittedDataColumn] = unprocessedData.copy(
                    metadata = unprocessedData.metadata + ("authors" to "Corrected Author"),
                )
            }
        }

        val response = submissionControllerClient.getSubmittedData(
            groupId = groupId,
            accessionVersionsFilter = accessionVersions,
        )
            .andExpect(status().isOk)
            .andReturn()
            .response

        await().until { response.isCommitted }

        val zipContent = response.contentAsByteArray
        val (metadataTsv, _) = extractSubmittedDataZipContents(zipContent)

        assertThat(metadataTsv, containsString("authors"))
        assertThat(metadataTsv, containsString("Corrected Author"))
    }

    @Test
    fun `GIVEN data exists THEN metadata TSV contains id and accession columns`() {
        val submissionResult = convenienceClient.submitDefaultFiles()
        val accessionVersions = convenienceClient.prepareDefaultSequenceEntriesToApprovedForRelease(
            groupId = submissionResult.groupId,
        )

        val response = submissionControllerClient.getSubmittedData(
            groupId = submissionResult.groupId,
            accessionVersionsFilter = accessionVersions,
        )
            .andExpect(status().isOk)
            .andReturn()
            .response

        await().until { response.isCommitted }

        val zipContent = response.contentAsByteArray
        val (metadataTsv, _) = extractSubmittedDataZipContents(zipContent)

        val lines = metadataTsv.lines().filter { it.isNotBlank() }
        val header = lines[0].split("\t")

        assertThat(header[0], `is`("id"))
        assertThat(header[1], `is`("accession"))

        val firstDataRow = lines[1].split("\t")
        assertThat(firstDataRow[0], `is`(SubmitFiles.DefaultFiles.submissionIds[0]))
        assertThat(firstDataRow[1], `is`(accessionVersions[0].accession))
    }

    @Test
    fun `GIVEN single-segmented data exists THEN FASTA headers match metadata ids`() {
        val submissionResult = convenienceClient.submitDefaultFiles()
        val accessionVersions = convenienceClient.prepareDefaultSequenceEntriesToApprovedForRelease(
            groupId = submissionResult.groupId,
        )

        val response = submissionControllerClient.getSubmittedData(
            groupId = submissionResult.groupId,
            accessionVersionsFilter = accessionVersions,
        )
            .andExpect(status().isOk)
            .andReturn()
            .response

        await().until { response.isCommitted }

        val zipContent = response.contentAsByteArray
        val (metadataTsv, sequencesFasta) = extractSubmittedDataZipContents(zipContent)

        val metadataIds = metadataTsv.lines()
            .filter { it.isNotBlank() }
            .drop(1)
            .map { it.split("\t")[0] }
            .toSet()

        val fastaIds = sequencesFasta.lines()
            .filter { it.startsWith(">") }
            .map { it.removePrefix(">") }
            .toSet()

        assertThat(fastaIds, `is`(metadataIds))

        val expectedIds = SubmitFiles.DefaultFiles.submissionIds.toSet()
        assertThat(metadataIds, `is`(expectedIds))
    }

    @Test
    fun `GIVEN duplicate original ids THEN downloaded ids are made unique without new clashes`() {
        val groupId = groupManagementClient.createNewGroup().andGetGroupId()
        val accessionVersions = submitAndApproveSingleSegmentSequences(
            listOf("sample", "sample", "sample_1", "sample"),
            groupId,
        )

        val response = submissionControllerClient.getSubmittedData(
            groupId = groupId,
            accessionVersionsFilter = accessionVersions,
        )
            .andExpect(status().isOk)
            .andReturn()
            .response

        await().until { response.isCommitted }

        val zipContent = response.contentAsByteArray
        val (metadataTsv, sequencesFasta) = extractSubmittedDataZipContents(zipContent)

        val metadataIds = metadataTsv.lines()
            .filter { it.isNotBlank() }
            .drop(1)
            .map { it.split("\t")[0] }

        val fastaIds = sequencesFasta.lines()
            .filter { it.startsWith(">") }
            .map { it.removePrefix(">") }

        assertThat(metadataIds, containsInAnyOrder("sample", "sample_1", "sample_2", "sample_3"))
        assertThat(metadataIds.toSet(), hasSize(metadataIds.size))
        assertThat(fastaIds.toSet(), `is`(metadataIds.toSet()))
    }

    @Test
    fun `WHEN filtering by non-existent accession versions THEN returns empty data`() {
        val submissionResult = convenienceClient.submitDefaultFiles()
        val accessionVersions = convenienceClient.prepareDefaultSequenceEntriesToApprovedForRelease(
            groupId = submissionResult.groupId,
        )

        val response = submissionControllerClient.getSubmittedData(
            groupId = submissionResult.groupId,
            accessionVersionsFilter = listOf(
                AccessionVersion("NON_EXISTENT", 1),
                AccessionVersion("ALSO_NOT_THERE", 1),
                AccessionVersion(accessionVersions.first().accession, 99),
            ),
        )
            .andExpect(status().isOk)
            .andReturn()
            .response

        await().until { response.isCommitted }

        val zipContent = response.contentAsByteArray
        val (metadataTsv, sequencesFasta) = extractSubmittedDataZipContents(zipContent)

        val metadataLines = metadataTsv.lines().filter { it.isNotBlank() }
        assertThat(metadataLines, hasSize(1))
        assertThat(sequencesFasta, `is`(""))
    }

    @Test
    fun `WHEN filtering by accession versions THEN returns exactly those versions`() {
        val groupId = groupManagementClient.createNewGroup().andGetGroupId()
        val accessionVersions = convenienceClient.prepareDefaultSequenceEntriesToApprovedForRelease(groupId = groupId)

        val selected = accessionVersions.take(2)

        val response = submissionControllerClient.getSubmittedData(
            groupId = groupId,
            accessionVersionsFilter = selected,
        )
            .andExpect(status().isOk)
            .andReturn()
            .response

        await().until { response.isCommitted }

        val (metadataTsv, _) = extractSubmittedDataZipContents(response.contentAsByteArray)

        val metadataLines = metadataTsv.lines().filter { it.isNotBlank() }
        assertThat(metadataLines, hasSize(3))

        val returnedAccessions = metadataLines.drop(1).map { it.split("\t")[1] }
        assertThat(returnedAccessions, containsInAnyOrder(*selected.map { it.accession }.toTypedArray()))
    }

    @Test
    fun `GIVEN unreleased revision WHEN filtering by released accession version THEN returns released version`() {
        val groupId = groupManagementClient.createNewGroup().andGetGroupId()
        val accessionVersions = convenienceClient.prepareDefaultSequenceEntriesToApprovedForRelease(groupId = groupId)
        val released = accessionVersions.first()

        // Creates version 2 of every entry (the default revision files cover all of them),
        // which is not yet approved for release
        convenienceClient.reviseDefaultProcessedSequenceEntries(accessionVersions.map { it.accession })

        val response = submissionControllerClient.getSubmittedData(
            groupId = groupId,
            accessionVersionsFilter = listOf(released),
        )
            .andExpect(status().isOk)
            .andReturn()
            .response
        await().until { response.isCommitted }
        val (metadataTsv, sequencesFasta) = extractSubmittedDataZipContents(response.contentAsByteArray)

        val metadataLines = metadataTsv.lines().filter { it.isNotBlank() }
        assertThat(metadataLines, hasSize(2))
        assertThat(metadataLines[1].split("\t")[1], `is`(released.accession))
        assertThat(sequencesFasta, containsString(">"))
    }

    @Test
    fun `GIVEN organism without consensus sequences THEN zip contains only metadata TSV`() {
        val groupId = groupManagementClient.createNewGroup().andGetGroupId()
        val accessionVersions = convenienceClient.prepareDefaultSequenceEntriesToApprovedForRelease(
            organism = ORGANISM_WITHOUT_CONSENSUS_SEQUENCES,
            groupId = groupId,
        )

        val response = submissionControllerClient.getSubmittedData(
            organism = ORGANISM_WITHOUT_CONSENSUS_SEQUENCES,
            groupId = groupId,
            accessionVersionsFilter = accessionVersions,
        )
            .andExpect(status().isOk)
            .andReturn()
            .response

        await().until { response.isCommitted }

        val zipContent = response.contentAsByteArray
        val fileNames = getZipFileNames(zipContent)

        assertThat(fileNames, containsInAnyOrder("metadata.tsv"))
    }

    @Test
    fun `GIVEN only non-released sequences THEN returns empty data`() {
        val submissionResult = convenienceClient.submitDefaultFiles()

        val response = submissionControllerClient.getSubmittedData(
            groupId = submissionResult.groupId,
            accessionVersionsFilter = submissionResult.submissionIdMappings,
        )
            .andExpect(status().isOk)
            .andReturn()
            .response

        await().until { response.isCommitted }

        val zipContent = response.contentAsByteArray
        val (metadataTsv, _) = extractSubmittedDataZipContents(zipContent)

        val metadataLines = metadataTsv.lines().filter { it.isNotBlank() }
        assertThat(metadataLines, hasSize(1))
    }

    @Test
    fun `GIVEN multi-segmented organism THEN metadata TSV has fastaIds column`() {
        val groupId = groupManagementClient.createNewGroup().andGetGroupId()
        val accessionVersions = convenienceClient.prepareDefaultSequenceEntriesToApprovedForRelease(
            organism = OTHER_ORGANISM,
            groupId = groupId,
        )

        val response = submissionControllerClient.getSubmittedData(
            organism = OTHER_ORGANISM,
            groupId = groupId,
            accessionVersionsFilter = accessionVersions,
        )
            .andExpect(status().isOk)
            .andReturn()
            .response

        await().until { response.isCommitted }

        val zipContent = response.contentAsByteArray
        val (metadataTsv, _) = extractSubmittedDataZipContents(zipContent)

        val lines = metadataTsv.lines().filter { it.isNotBlank() }
        val header = lines[0].split("\t")

        assertThat(header[0], `is`("id"))
        assertThat(header[1], `is`("accession"))
        assertThat(header[2], `is`("fastaIds"))
    }

    @Test
    fun `GIVEN multi-segmented organism THEN fastaIds contain original fasta ids`() {
        val groupId = groupManagementClient.createNewGroup().andGetGroupId()
        val accessionVersions = convenienceClient.prepareDefaultSequenceEntriesToApprovedForRelease(
            organism = OTHER_ORGANISM,
            groupId = groupId,
        )

        val response = submissionControllerClient.getSubmittedData(
            organism = OTHER_ORGANISM,
            groupId = groupId,
            accessionVersionsFilter = accessionVersions,
        )
            .andExpect(status().isOk)
            .andReturn()
            .response

        await().until { response.isCommitted }

        val zipContent = response.contentAsByteArray
        val (metadataTsv, _) = extractSubmittedDataZipContents(zipContent)

        val lines = metadataTsv.lines().filter { it.isNotBlank() }
        val header = lines[0].split("\t")
        val fastaIdsIndex = header.indexOf("fastaIds")

        val firstDataRow = lines[1].split("\t")
        val fastaIds = firstDataRow[fastaIdsIndex]

        assertThat(fastaIds, containsString("${SubmitFiles.DefaultFiles.submissionIds[0]}_"))
    }

    @Test
    fun `GIVEN multi-segmented organism THEN FASTA headers contain original fasta ids`() {
        val groupId = groupManagementClient.createNewGroup().andGetGroupId()
        val accessionVersions = convenienceClient.prepareDefaultSequenceEntriesToApprovedForRelease(
            organism = OTHER_ORGANISM,
            groupId = groupId,
        )

        val response = submissionControllerClient.getSubmittedData(
            organism = OTHER_ORGANISM,
            groupId = groupId,
            accessionVersionsFilter = accessionVersions,
        )
            .andExpect(status().isOk)
            .andReturn()
            .response

        await().until { response.isCommitted }

        val zipContent = response.contentAsByteArray
        val (_, sequencesFasta) = extractSubmittedDataZipContents(zipContent)

        val fastaHeaders = sequencesFasta.lines().filter { it.startsWith(">") }
        val matchingHeaders = fastaHeaders.filter { it.contains("${SubmitFiles.DefaultFiles.submissionIds[0]}_") }
        assertThat(matchingHeaders.size, org.hamcrest.Matchers.greaterThan(0))
    }

    @Test
    fun `GIVEN multi-segmented organism THEN fastaIds in metadata match FASTA headers`() {
        val groupId = groupManagementClient.createNewGroup().andGetGroupId()
        val accessionVersions = convenienceClient.prepareDefaultSequenceEntriesToApprovedForRelease(
            organism = OTHER_ORGANISM,
            groupId = groupId,
        )

        val response = submissionControllerClient.getSubmittedData(
            organism = OTHER_ORGANISM,
            groupId = groupId,
            accessionVersionsFilter = accessionVersions,
        )
            .andExpect(status().isOk)
            .andReturn()
            .response

        await().until { response.isCommitted }

        val zipContent = response.contentAsByteArray
        val (metadataTsv, sequencesFasta) = extractSubmittedDataZipContents(zipContent)

        val lines = metadataTsv.lines().filter { it.isNotBlank() }
        val header = lines[0].split("\t")
        val fastaIdsIndex = header.indexOf("fastaIds")

        val allFastaIdsFromMetadata = lines.drop(1)
            .flatMap { it.split("\t")[fastaIdsIndex].split(" ") }
            .toSet()

        val fastaHeaderIds = sequencesFasta.lines()
            .filter { it.startsWith(">") }
            .map { it.removePrefix(">") }
            .toSet()

        assertThat(fastaHeaderIds, `is`(allFastaIdsFromMetadata))
    }

    private fun submitAndApproveSingleSegmentSequences(
        submissionIds: List<String>,
        groupId: Int,
    ): List<AccessionVersion> {
        for (submissionId in submissionIds) {
            submissionControllerClient.submit(
                metadataFile = SubmitFiles.metadataFileWith(
                    content = "submissionId\tfirstColumn\n$submissionId\tvalue-$submissionId",
                ),
                sequencesFile = SubmitFiles.sequenceFileWith(
                    content = ">$submissionId\n$DUMMY_ORGANISM_MAIN_SEQUENCE",
                ),
                groupId = groupId,
            ).andExpect(status().isOk)
        }

        val accessionVersions = convenienceClient.extractUnprocessedData(numberOfSequenceEntries = submissionIds.size)
            .map { AccessionVersion(it.accession, it.version) }
        convenienceClient.submitProcessedData(
            accessionVersions.map { PreparedProcessedData.successfullyProcessed(it.accession, it.version) },
        )
        convenienceClient.approveProcessedSequenceEntries(accessionVersions)
        return accessionVersions
    }

    private fun getZipFileNames(zipContent: ByteArray): List<String> {
        val fileNames = mutableListOf<String>()
        ZipInputStream(ByteArrayInputStream(zipContent)).use { zis ->
            var entry = zis.nextEntry
            while (entry != null) {
                fileNames.add(entry.name)
                entry = zis.nextEntry
            }
        }
        return fileNames
    }
}
