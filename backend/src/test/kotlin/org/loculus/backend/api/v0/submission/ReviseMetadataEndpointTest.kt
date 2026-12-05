package org.loculus.backend.api.v0.submission

import org.hamcrest.MatcherAssert.assertThat
import org.hamcrest.Matchers.containsString
import org.hamcrest.Matchers.`is`
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.junit.jupiter.api.Test
import org.loculus.backend.api.v0.groups.GroupManagementControllerClient
import org.loculus.backend.api.v0.groups.andGetGroupId
import org.loculus.backend.service.submission.CompressedSequence
import org.loculus.backend.service.submission.SequenceEntriesTable
import org.loculus.backend.testutil.ALTERNATIVE_DEFAULT_USER_NAME
import org.loculus.backend.testutil.EndpointTest
import org.loculus.backend.testutil.assertStatusIs
import org.loculus.backend.testutil.expectUnauthorizedResponse
import org.loculus.backend.testutil.generateJwtFor
import org.loculus.backend.types.AccessionVersion
import org.loculus.backend.types.Status
import org.loculus.backend.types.SubmittedData
import org.loculus.backend.utils.Accession
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status

@EndpointTest
class ReviseMetadataEndpointTest(
    @Autowired val client: SubmissionControllerClient,
    @Autowired val convenienceClient: SubmissionConvenienceClient,
    @Autowired val groupManagementClient: GroupManagementControllerClient,
) {
    @Test
    fun `GIVEN invalid authorization token THEN returns 401 Unauthorized`() {
        expectUnauthorizedResponse {
            client.reviseMetadata("accession\thost\nA\tB", jwt = it)
        }
    }

    @Test
    fun `WHEN patching released entries THEN only the listed fields change and everything else is copied`() {
        val accessions = convenienceClient.prepareDataTo(Status.APPROVED_FOR_RELEASE).map { it.accession }
        val patch = "accession\thost\tversionComment\n" +
            accessions.joinToString("\n") { "$it\tGallus gallus\tfixed host" }

        client.reviseMetadata(patch)
            .andExpect(status().isOk)
            .andExpect(jsonPath("\$.length()").value(accessions.size))
            .andExpect(jsonPath("\$[0].accession").value(accessions.first()))
            .andExpect(jsonPath("\$[0].version").value(2))
            .andExpect(jsonPath("\$[0].submissionId").value("custom0"))

        for (accession in accessions) {
            val base = submittedData(accession, 1)
            val revised = submittedData(accession, 2)
            assertThat(revised.unalignedNucleotideSequences, `is`(base.unalignedNucleotideSequences))
            assertThat(revised.files, `is`(base.files))
            assertThat(revised.metadata - "host" - "versionComment", `is`(base.metadata - "host" - "versionComment"))
            assertThat(revised.metadata["host"], `is`("Gallus gallus"))
            assertThat(revised.metadata["versionComment"], `is`("fixed host"))
            assertThat(archiveOfSubmittedData(accession, 2), `is`(revised))
            convenienceClient.getSequenceEntry(accession = accession, version = 2).assertStatusIs(Status.RECEIVED)
        }

        val queued = convenienceClient.extractUnprocessedData(100)
        assertThat(queued.map { it.accession }.sorted(), `is`(accessions.sorted()))
        assertThat(queued.map { it.version }.toSet(), `is`(setOf(2L)))
    }

    @Test
    fun `WHEN a cell is empty THEN the field is unchanged, and the clear marker empties it`() {
        val (first, second) = convenienceClient.prepareDataTo(Status.APPROVED_FOR_RELEASE).map { it.accession }
        val patch = "accession\thost\tdivision\n" +
            "$first\tGallus gallus\t\n" +
            "$second\t\t<clear>"

        client.reviseMetadata(patch).andExpect(status().isOk)

        val firstBase = submittedData(first, 1).metadata
        val secondBase = submittedData(second, 1).metadata
        assertThat(submittedData(first, 2).metadata, `is`(firstBase + ("host" to "Gallus gallus")))
        assertThat(submittedData(second, 2).metadata, `is`(secondBase + ("division" to "")))
    }

    @Test
    fun `WHEN the base version is given THEN the revision starts from that version`() {
        val accession = convenienceClient.prepareDataTo(Status.APPROVED_FOR_RELEASE).first().accession
        client.reviseMetadata("accession\tcountry\n$accession\tGermany").andExpect(status().isOk)
        val claimed = convenienceClient.extractUnprocessedData().map { AccessionVersion(it.accession, it.version) }
        assertThat(claimed, `is`(listOf(AccessionVersion(accession, 2))))
        convenienceClient.submitProcessedData(
            listOf(PreparedProcessedData.successfullyProcessed(accession = accession, version = 2)),
        )
        convenienceClient.approveProcessedSequenceEntries(claimed)

        client.reviseMetadata("accession\tversion\thost\n$accession\t1\tGallus gallus")
            .andExpect(status().isOk)
            .andExpect(jsonPath("\$[0].version").value(3))

        val v1 = submittedData(accession, 1).metadata
        assertThat(submittedData(accession, 3).metadata, `is`(v1 + ("host" to "Gallus gallus")))
    }

    @Test
    fun `WHEN the latest version is not released THEN returns 422`() {
        val accession = convenienceClient.prepareDataTo(Status.PROCESSED).first().accession

        client.reviseMetadata("accession\thost\n$accession\tGallus gallus")
            .andExpect(status().isUnprocessableContent)
            .andExpect(jsonPath("\$.detail", containsString("APPROVED_FOR_RELEASE")))
    }

    @Test
    fun `WHEN the latest version is a revocation THEN returns 422`() {
        val accession = convenienceClient.prepareRevokedSequenceEntries().first().accession

        client.reviseMetadata("accession\thost\n$accession\tGallus gallus")
            .andExpect(status().isUnprocessableContent)
            .andExpect(jsonPath("\$.detail", containsString("revocation")))
    }

    @Test
    fun `WHEN the user is not in the group THEN returns 403 and creates nothing`() {
        val groupId = groupManagementClient.createNewGroup().andGetGroupId()
        val accession = convenienceClient.prepareDataTo(Status.APPROVED_FOR_RELEASE, groupId = groupId)
            .first().accession

        client.reviseMetadata(
            "accession\thost\n$accession\tGallus gallus",
            jwt = generateJwtFor(ALTERNATIVE_DEFAULT_USER_NAME),
        ).andExpect(status().isForbidden)

        assertThat(maxVersion(accession), `is`(1L))
    }

    @Test
    fun `WHEN the patch has a column no entry has THEN returns 422`() {
        val accession = convenienceClient.prepareDataTo(Status.APPROVED_FOR_RELEASE).first().accession

        client.reviseMetadata("accession\thots\n$accession\tGallus gallus")
            .andExpect(status().isUnprocessableContent)
            .andExpect(jsonPath("\$.detail", containsString("hots")))
    }

    @Test
    fun `WHEN the patch changes ids, fasta ids or files THEN returns 422`() {
        for (column in listOf("id", "submissionId", "fastaIds", "files.rawReads")) {
            client.reviseMetadata("accession\t$column\nA\tB")
                .andExpect(status().isUnprocessableContent)
                .andExpect(jsonPath("\$.detail", containsString(column)))
        }
    }

    @Test
    fun `WHEN an accession is listed twice or a row changes nothing THEN returns 422`() {
        val accession = convenienceClient.prepareDataTo(Status.APPROVED_FOR_RELEASE).first().accession

        client.reviseMetadata("accession\thost\n$accession\tA\n$accession\tB")
            .andExpect(status().isUnprocessableContent)
            .andExpect(jsonPath("\$.detail", containsString("more than once")))
        client.reviseMetadata("accession\thost\n$accession\t")
            .andExpect(status().isUnprocessableContent)
            .andExpect(jsonPath("\$.detail", containsString("changes nothing")))
        assertThat(maxVersion(accession), `is`(1L))
    }

    @Test
    fun `WHEN one accession fails validation THEN no entry is revised`() {
        val accessions = convenienceClient.prepareDataTo(Status.APPROVED_FOR_RELEASE).map { it.accession }

        client.reviseMetadata("accession\tversion\thost\n${accessions[0]}\t\tA\n${accessions[1]}\t5\tB")
            .andExpect(status().isUnprocessableContent)
            .andExpect(jsonPath("\$.detail", containsString("does not exist")))

        assertThat(maxVersion(accessions[0]), `is`(1L))
    }

    private fun submittedData(accession: Accession, version: Long): SubmittedData<CompressedSequence> = transaction {
        SequenceEntriesTable
            .select(SequenceEntriesTable.submittedDataColumn)
            .where {
                (SequenceEntriesTable.accessionColumn eq accession) and
                    (SequenceEntriesTable.versionColumn eq version)
            }
            .single()[SequenceEntriesTable.submittedDataColumn]!!
    }

    private fun archiveOfSubmittedData(accession: Accession, version: Long) = transaction {
        SequenceEntriesTable
            .select(SequenceEntriesTable.archiveOfSubmittedDataColumn)
            .where {
                (SequenceEntriesTable.accessionColumn eq accession) and
                    (SequenceEntriesTable.versionColumn eq version)
            }
            .single()[SequenceEntriesTable.archiveOfSubmittedDataColumn]
    }

    private fun maxVersion(accession: Accession): Long = transaction {
        SequenceEntriesTable
            .select(SequenceEntriesTable.versionColumn)
            .where { SequenceEntriesTable.accessionColumn eq accession }
            .maxOf { it[SequenceEntriesTable.versionColumn] }
    }
}
