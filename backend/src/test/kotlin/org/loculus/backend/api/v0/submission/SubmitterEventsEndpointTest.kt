package org.loculus.backend.api.v0.submission

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import org.hamcrest.MatcherAssert.assertThat
import org.hamcrest.Matchers.empty
import org.hamcrest.Matchers.hasItem
import org.hamcrest.Matchers.hasSize
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.loculus.backend.api.v0.submission.SubmitFiles.DefaultFiles.NUMBER_OF_SEQUENCES
import org.loculus.backend.config.BackendSpringProperty
import org.loculus.backend.testutil.DEFAULT_ORGANISM
import org.loculus.backend.testutil.DEFAULT_PIPELINE_VERSION
import org.loculus.backend.testutil.EndpointTest
import org.loculus.backend.types.DeleteSequenceScope
import org.loculus.backend.types.Status
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.system.CapturedOutput
import org.springframework.boot.test.system.OutputCaptureExtension
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status

private val LOGSTASH_KEYS =
    setOf("@timestamp", "@version", "level", "level_value", "logger_name", "thread_name", "RequestId")

@EndpointTest(
    properties = [
        "${BackendSpringProperty.STREAM_BATCH_SIZE}=2",
        "logging.config=classpath:logback-spring.xml",
    ],
)
@ExtendWith(OutputCaptureExtension::class)
class SubmitterEventsEndpointTest(
    @Autowired val client: SubmissionControllerClient,
    @Autowired val convenienceClient: SubmissionConvenienceClient,
) {
    @Test
    fun `GIVEN entries with errors WHEN they are deleted THEN errors and deletion are logged as JSON lines`(
        output: CapturedOutput,
    ) {
        val accessionVersions = convenienceClient.prepareDefaultSequenceEntriesToHasErrors()
        val groupId = convenienceClient.getSequenceEntriesOfUserInState(status = Status.PROCESSED).first().groupId

        client.deleteSequenceEntries(scope = DeleteSequenceScope.PROCESSED_WITH_ERRORS)
            .andExpect(status().isOk)

        val events = events(output)
        // each entry has two errors
        assertThat(events.filter { it["submitter_event"] == "processing_error" }, hasSize(2 * NUMBER_OF_SEQUENCES))
        assertThat(
            events,
            hasItem(
                mapOf(
                    "submitter_event" to "processing_error",
                    "group_id" to groupId,
                    "accession_version" to accessionVersions.first().displayAccessionVersion(),
                    "pipeline_version" to DEFAULT_PIPELINE_VERSION.toInt(),
                    "fields" to "host",
                    "organism" to DEFAULT_ORGANISM,
                    "message" to "Not this kind of host",
                ),
            ),
        )
        assertThat(
            events.filter { it["submitter_event"] == "entries_deleted" },
            hasItem(
                mapOf(
                    "submitter_event" to "entries_deleted",
                    "group_id" to groupId,
                    "entries" to NUMBER_OF_SEQUENCES,
                    "with_errors" to NUMBER_OF_SEQUENCES,
                    "with_warnings_only" to 0,
                    "organism" to DEFAULT_ORGANISM,
                    "message" to "entries deleted",
                ),
            ),
        )
    }

    @Test
    fun `WHEN an entry is processed with warnings THEN the warnings are logged`(output: CapturedOutput) {
        val accessionVersion = convenienceClient.prepareDefaultSequenceEntriesToInProcessing().first()
        convenienceClient.submitProcessedData(PreparedProcessedData.withWarnings(accessionVersion.accession))
        val groupId = convenienceClient.getSequenceEntriesOfUserInState(status = Status.PROCESSED).first().groupId

        val events = events(output)
        assertThat(events, hasSize(2))
        assertThat(
            events,
            hasItem(
                mapOf(
                    "submitter_event" to "processing_warning",
                    "group_id" to groupId,
                    "accession_version" to accessionVersion.displayAccessionVersion(),
                    "pipeline_version" to DEFAULT_PIPELINE_VERSION.toInt(),
                    "fields" to "host",
                    "organism" to DEFAULT_ORGANISM,
                    "message" to "Not this kind of host",
                ),
            ),
        )
    }

    @Test
    fun `WHEN a request is rejected in a later batch THEN nothing is logged`(output: CapturedOutput) {
        val accessions = convenienceClient.prepareDefaultSequenceEntriesToInProcessing().map { it.accession }

        // the first accession is repeated in the second batch, so the request is rejected there
        client.submitProcessedData(
            PreparedProcessedData.withWarnings(accessions[0]),
            PreparedProcessedData.withWarnings(accessions[1]),
            PreparedProcessedData.withWarnings(accessions[0]),
        )
            .andExpect(status().isUnprocessableEntity)

        assertThat(events(output), empty())
    }

    @Test
    fun `WHEN a released entry is processed again THEN nothing is logged`(output: CapturedOutput) {
        val accession = convenienceClient.prepareDefaultSequenceEntriesToApprovedForRelease().first().accession

        convenienceClient.extractUnprocessedData(pipelineVersion = 2)
        convenienceClient.submitProcessedData(PreparedProcessedData.withWarnings(accession), pipelineVersion = 2)

        assertThat(events(output), empty())
    }

    private fun events(output: CapturedOutput) = output.out.lines()
        .filter { it.contains("\"submitter_event\"") }
        .map { jacksonObjectMapper().readValue<Map<String, Any?>>(it) - LOGSTASH_KEYS }
}
