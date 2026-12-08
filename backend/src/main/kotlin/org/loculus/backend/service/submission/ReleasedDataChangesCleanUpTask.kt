package org.loculus.backend.service.submission

import mu.KotlinLogging
import org.loculus.backend.service.scheduler.TaskLock
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component
import java.util.concurrent.TimeUnit

private val log = KotlinLogging.logger {}

const val RELEASED_DATA_CHANGES_CLEAN_UP_TASK_NAME = "clean-up-released-data-changes"
const val RECORD_EXPIRED_DATA_USE_TERMS_TASK_NAME = "record-expired-data-use-terms"

@Component
class ReleasedDataChangesCleanUpTask(private val releasedDataChangesService: ReleasedDataChangesService) {
    /** Deletes change log entries older than [RELEASED_DATA_CHANGES_RETENTION_DAYS], once an hour. */
    @Scheduled(initialDelay = 1, fixedRate = 1, timeUnit = TimeUnit.HOURS)
    @TaskLock(name = RELEASED_DATA_CHANGES_CLEAN_UP_TASK_NAME, intervalString = "1", timeUnit = TimeUnit.HOURS)
    fun task() {
        val threshold = releasedDataChangesService.retentionThreshold()
        val deletedCount = releasedDataChangesService.deleteChangesOlderThan(threshold)
        if (deletedCount > 0) {
            log.info { "Deleted $deletedCount released data change log entries older than $threshold" }
        }
    }
}

@Component
class RecordExpiredDataUseTermsTask(private val releasedDataChangesService: ReleasedDataChangesService) {
    /**
     * Writes expired data use terms into the change log. Runs every 5 minutes, so that the changes show an
     * expiry at most a few minutes after midnight (UTC); runs after the first of a day find nothing to do.
     */
    @Scheduled(initialDelay = 1, fixedRate = 5, timeUnit = TimeUnit.MINUTES)
    @TaskLock(name = RECORD_EXPIRED_DATA_USE_TERMS_TASK_NAME, intervalString = "5", timeUnit = TimeUnit.MINUTES)
    fun task() {
        releasedDataChangesService.recordExpiredDataUseTerms()
    }
}
