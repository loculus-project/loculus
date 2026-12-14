package org.loculus.backend.service.seqsetcitations

import io.mockk.every
import io.mockk.mockk
import org.hamcrest.CoreMatchers.containsString
import org.hamcrest.MatcherAssert.assertThat
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertDoesNotThrow
import org.junit.jupiter.api.assertThrows
import org.loculus.backend.api.v0.submission.PreparedProcessedData
import org.loculus.backend.api.v0.submission.SubmissionConvenienceClient
import org.loculus.backend.auth.AuthenticatedUser
import org.loculus.backend.errors.UnprocessableEntityException
import org.loculus.backend.testutil.DEFAULT_USER_NAME
import org.loculus.backend.testutil.EndpointTest
import org.loculus.backend.types.SubmittedSeqSet
import org.loculus.backend.types.SubmittedSeqSetRecord
import org.springframework.beans.factory.annotation.Autowired

@EndpointTest
class SeqSetRecordValidationTest(
    @Autowired private val service: SeqSetCitationsDatabaseService,
    @Autowired private val submissionConvenienceClient: SubmissionConvenienceClient,
) {
    @Test
    fun `WHEN validating records with accessions that do not exist THEN they are rejected`() {
        listOf("ABCD", "ABCD.1").forEach { accession ->
            val exception = assertThrows<UnprocessableEntityException> {
                service.validateSeqSetRecords(listOf(SubmittedSeqSetRecord(accession)))
            }
            assertThat(exception.message, containsString("Accession versions ABCD.1 do not exist"))
        }
    }

    @Test
    fun `WHEN validating records with an invalid accession version THEN they are rejected`() {
        val exception = assertThrows<UnprocessableEntityException> {
            service.validateSeqSetRecords(listOf(SubmittedSeqSetRecord("ABCD.EF")))
        }

        assertThat(
            exception.message,
            containsString("Invalid version in accession version 'ABCD.EF', expected a number"),
        )
    }

    @Test
    fun `GIVEN sequence entries that are not released WHEN validating records with them THEN they are rejected`() {
        val accession = submissionConvenienceClient.prepareDefaultSequenceEntriesToInProcessing().first().accession

        val exception = assertThrows<UnprocessableEntityException> {
            service.validateSeqSetRecords(listOf(SubmittedSeqSetRecord(accession)))
        }

        assertThat(
            exception.message,
            containsString("Accession versions are not in one of the states [APPROVED_FOR_RELEASE]"),
        )
    }

    @Test
    fun `GIVEN released sequence entries WHEN validating records with them THEN they are accepted`() {
        val accession =
            submissionConvenienceClient.prepareDefaultSequenceEntriesToApprovedForRelease().first().accession

        assertDoesNotThrow { service.validateSeqSetRecords(listOf(SubmittedSeqSetRecord(accession))) }
    }

    @Test
    fun `GIVEN two released versions of an accession WHEN validating records with both THEN they are accepted`() {
        val accessions = submissionConvenienceClient.prepareDefaultSequenceEntriesToApprovedForRelease()
            .map { it.accession }
        submissionConvenienceClient.reviseAndProcessDefaultSequenceEntries(accessions)
        val accession = accessions.first()

        assertDoesNotThrow {
            service.validateSeqSetRecords(
                listOf(SubmittedSeqSetRecord(accession), SubmittedSeqSetRecord("$accession.1", isFocal = false)),
            )
        }
        assertDoesNotThrow {
            service.validateSeqSetRecords(
                listOf(SubmittedSeqSetRecord("$accession.1"), SubmittedSeqSetRecord("$accession.2", isFocal = false)),
            )
        }
    }

    @Test
    fun `GIVEN an accession with an unreleased second version WHEN creating a seqSet without version THEN succeeds`() {
        // A record without a version only needs version 1 to be released (issue #5113)
        val accessions = submissionConvenienceClient.prepareDefaultSequenceEntriesToApprovedForRelease()
            .map { it.accession }
        submissionConvenienceClient.reviseDefaultProcessedSequenceEntries(accessions)
        submissionConvenienceClient.submitProcessedData(
            submissionConvenienceClient.extractUnprocessedData()
                .map { PreparedProcessedData.successfullyProcessed(accession = it.accession, version = it.version) },
        )

        val seqSet = service.createSeqSet(
            user,
            SubmittedSeqSet("seqSet name", null, listOf(SubmittedSeqSetRecord(accessions.first()))),
        )

        assertEquals(1, seqSet.seqSetVersion)
    }

    companion object {
        private val user = mockk<AuthenticatedUser>().also {
            every { it.username } returns DEFAULT_USER_NAME
        }
    }
}
