package org.loculus.backend.log

import org.loculus.backend.types.AccessionVersionInterface
import org.loculus.backend.types.PreprocessingAnnotation
import org.slf4j.LoggerFactory
import org.springframework.transaction.support.TransactionSynchronization
import org.springframework.transaction.support.TransactionSynchronizationManager

private const val EVENT_KEY = "submitter_event"
private const val GROUP_ID_KEY = "group_id"
private const val MAX_VALUE_LENGTH = 1000

object SubmitterEvents {
    private val log = LoggerFactory.getLogger(SubmitterEvents::class.java)

    fun processingError(
        accessionVersion: AccessionVersionInterface,
        groupId: Int,
        pipelineVersion: Long,
        error: PreprocessingAnnotation,
    ) = processingAnnotation("processing_error", accessionVersion, groupId, pipelineVersion, error)

    fun processingWarning(
        accessionVersion: AccessionVersionInterface,
        groupId: Int,
        pipelineVersion: Long,
        warning: PreprocessingAnnotation,
    ) = processingAnnotation("processing_warning", accessionVersion, groupId, pipelineVersion, warning)

    fun entriesDeleted(groupId: Int, entries: Int, withErrors: Int, withWarningsOnly: Int) = afterCommit {
        log.atInfo()
            .addKeyValue(EVENT_KEY, "entries_deleted")
            .addKeyValue(GROUP_ID_KEY, groupId)
            .addKeyValue("entries", entries)
            .addKeyValue("with_errors", withErrors)
            .addKeyValue("with_warnings_only", withWarningsOnly)
            .log("entries deleted")
    }

    private fun processingAnnotation(
        event: String,
        accessionVersion: AccessionVersionInterface,
        groupId: Int,
        pipelineVersion: Long,
        annotation: PreprocessingAnnotation,
    ) = afterCommit {
        log.atInfo()
            .addKeyValue(EVENT_KEY, event)
            .addKeyValue(GROUP_ID_KEY, groupId)
            .addKeyValue("accession_version", accessionVersion.displayAccessionVersion())
            .addKeyValue("pipeline_version", pipelineVersion)
            .addKeyValue("fields", annotation.unprocessedFields.joinToString(",") { it.name }.take(MAX_VALUE_LENGTH))
            .log(annotation.message.take(MAX_VALUE_LENGTH))
    }

    private fun afterCommit(logEvent: () -> Unit) {
        if (!TransactionSynchronizationManager.isSynchronizationActive()) {
            logEvent()
            return
        }
        TransactionSynchronizationManager.registerSynchronization(
            object : TransactionSynchronization {
                override fun afterCommit() = logEvent()
            },
        )
    }
}
