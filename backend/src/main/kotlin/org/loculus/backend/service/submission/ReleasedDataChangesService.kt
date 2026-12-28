package org.loculus.backend.service.submission

import com.fasterxml.jackson.databind.ObjectMapper
import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.minus
import kotlinx.datetime.toLocalDateTime
import mu.KotlinLogging
import org.jetbrains.exposed.v1.core.IColumnType
import org.jetbrains.exposed.v1.core.TextColumnType
import org.jetbrains.exposed.v1.core.statements.StatementType
import org.jetbrains.exposed.v1.datetime.KotlinLocalDateTimeColumnType
import org.jetbrains.exposed.v1.jdbc.transactions.TransactionManager
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.loculus.backend.config.BackendConfig
import org.loculus.backend.types.Organism
import org.loculus.backend.utils.Accession
import org.loculus.backend.utils.DateProvider
import org.springframework.stereotype.Service
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap

private val log = KotlinLogging.logger { }

const val RELEASED_DATA_CHANGES_TABLE_NAME = "released_data_changes"

/** Rows of the change log older than this are deleted by [ReleasedDataChangesCleanUpTask]. */
const val RELEASED_DATA_CHANGES_RETENTION_DAYS = 7L

/**
 * Position of a consumer in the released data of one organism, as handed out by get-released-data and
 * get-released-data-changes. Opaque to consumers.
 *
 * [xmin] is `pg_snapshot_xmin` at the time of the read: every transaction with a lower id had finished, so
 * its changes were part of the read. The next read takes changes with `xid >= xmin`.
 * [pipelineVersion] and [configHash] invalidate the cursor when every record may have changed.
 */
data class ReleasedDataChangesCursor(val pipelineVersion: Long, val configHash: String, val xmin: String) {
    fun serialize() = "$VERSION_PREFIX:$pipelineVersion:$configHash:$xmin"

    companion object {
        private const val VERSION_PREFIX = "v2"
        private const val NUMBER_OF_PARTS = 4

        fun parse(value: String): ReleasedDataChangesCursor? {
            val parts = value.split(":")
            if (parts.size != NUMBER_OF_PARTS || parts[0] != VERSION_PREFIX) return null
            val pipelineVersion = parts[1].toLongOrNull() ?: return null
            val configHash = parts[2].takeIf { it.isNotEmpty() } ?: return null
            val xmin = parts[3].takeIf { it.isNotEmpty() && it.all(Char::isDigit) } ?: return null
            return ReleasedDataChangesCursor(pipelineVersion, configHash, xmin)
        }
    }
}

sealed interface CursorValidation {
    data object Valid : CursorValidation

    /** Every record may have changed: the consumer has to download all released data again. */
    data class Expired(val reason: String) : CursorValidation
}

@Service
class ReleasedDataChangesService(
    private val submissionDatabaseService: SubmissionDatabaseService,
    private val backendConfig: BackendConfig,
    private val dateProvider: DateProvider,
    private val objectMapper: ObjectMapper,
) {
    private val configHashes = ConcurrentHashMap<String, String>()

    /**
     * Hash of the parts of the config that shape released records of [organism]. If it changes, every record
     * may have changed. Fields that do not affect released data (e.g. readOnlyMode) are left out.
     */
    fun configHash(organism: Organism): String = configHashes.getOrPut(organism.name) {
        val relevantConfig = listOf(
            backendConfig.websiteUrl,
            backendConfig.backendUrl,
            backendConfig.dataUseTerms,
            backendConfig.fileSharing,
            backendConfig.getInstanceConfig(organism),
        )
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(objectMapper.writeValueAsBytes(relevantConfig))
        @Suppress("MagicNumber")
        digest.joinToString("") { "%02x".format(it) }.take(16)
    }

    /**
     * Cursor for a read of released data that starts after this call. Must be taken before the read, so
     * that changes committed while reading are read again next time rather than skipped.
     */
    fun currentCursor(organism: Organism): ReleasedDataChangesCursor = transaction {
        val xmin = exec(
            "SELECT pg_snapshot_xmin(pg_current_snapshot())::text",
            explicitStatementType = StatementType.SELECT,
        ) { rs ->
            rs.next()
            rs.getString(1)
        } ?: error("Could not read the current transaction snapshot")

        ReleasedDataChangesCursor(
            pipelineVersion = submissionDatabaseService.getCurrentProcessingPipelineVersion(organism),
            configHash = configHash(organism),
            xmin = xmin,
        )
    }

    fun validate(cursor: ReleasedDataChangesCursor, organism: Organism): CursorValidation = transaction {
        val currentPipelineVersion = submissionDatabaseService.getCurrentProcessingPipelineVersion(organism)
        if (cursor.pipelineVersion != currentPipelineVersion) {
            return@transaction CursorValidation.Expired(
                "Pipeline version changed from ${cursor.pipelineVersion} to $currentPipelineVersion",
            )
        }
        if (cursor.configHash != configHash(organism)) {
            return@transaction CursorValidation.Expired("Backend configuration changed")
        }
        val changesStillAvailable = exec(
            "SELECT ?::xid8 > pruned_up_to FROM released_data_changes_state",
            listOf<Pair<IColumnType<*>, Any?>>(TextColumnType() to cursor.xmin),
            explicitStatementType = StatementType.SELECT,
        ) { rs -> rs.next() && rs.getBoolean(1) } ?: false
        if (!changesStillAvailable) {
            return@transaction CursorValidation.Expired("Changes since the cursor were already deleted")
        }
        CursorValidation.Valid
    }

    /**
     * Accessions of [organism] written to the change log since [cursor], sorted. Must run inside a transaction.
     *
     * May contain accessions that did not change, or that have no released version any more.
     */
    fun changedAccessions(organism: Organism, cursor: ReleasedDataChangesCursor): List<Accession> {
        val sql = """
            SELECT DISTINCT accession
            FROM released_data_changes
            WHERE organism = ? AND xid >= ?::xid8
            ORDER BY accession
        """.trimIndent()
        val args = listOf<Pair<IColumnType<*>, Any?>>(
            TextColumnType() to organism.name,
            TextColumnType() to cursor.xmin,
        )
        return TransactionManager.current().exec(sql, args, explicitStatementType = StatementType.SELECT) { rs ->
            buildList {
                while (rs.next()) {
                    add(rs.getString(1))
                }
            }
        } ?: emptyList()
    }

    /**
     * Writes change rows for released accessions whose restricted data use terms expired since the last run,
     * up to and including today. Data use terms are restricted while `restrictedUntil > today`, so they expire
     * on the date `restrictedUntil` itself. Expiry writes nothing else, so without these rows the changes would
     * not show it. Returns the number of change rows written.
     */
    fun recordExpiredDataUseTerms(): Long {
        val today = dateProvider.getCurrentDate()
        val sql = """
            WITH state AS (
                SELECT expiry_processed_until FROM released_data_changes_state FOR UPDATE
            ),
            inserted AS (
                INSERT INTO released_data_changes (organism, accession)
                SELECT DISTINCT se.organism, se.accession
                FROM state, data_use_terms_table dut
                JOIN sequence_entries se ON se.accession = dut.accession
                WHERE se.released_at IS NOT NULL
                  AND dut.restricted_until >= state.expiry_processed_until + 1
                  AND dut.restricted_until < ?::date + 1
                RETURNING 1
            ),
            updated AS (
                UPDATE released_data_changes_state
                SET expiry_processed_until = GREATEST(expiry_processed_until, ?::date)
                RETURNING 1
            )
            SELECT (SELECT count(*) FROM inserted), (SELECT count(*) FROM updated)
        """.trimIndent()
        val args = listOf<Pair<IColumnType<*>, Any?>>(
            TextColumnType() to today.toString(),
            TextColumnType() to today.toString(),
        )
        return transaction {
            exec(sql, args, explicitStatementType = StatementType.SELECT) { rs ->
                rs.next()
                rs.getLong(1)
            } ?: 0L
        }.also {
            if (it > 0) log.info { "Recorded $it released accessions with data use terms expired up to $today" }
        }
    }

    /**
     * Deletes change rows written before [threshold] and remembers the highest deleted xid, so that cursors
     * that would need them are rejected. Returns the number of deleted rows.
     */
    fun deleteChangesOlderThan(threshold: LocalDateTime): Long = transaction {
        exec(
            """
            WITH deleted AS (
                DELETE FROM released_data_changes WHERE changed_at < ? RETURNING xid
            ),
            updated AS (
                UPDATE released_data_changes_state
                SET pruned_up_to = GREATEST(
                    pruned_up_to,
                    (SELECT xid FROM deleted ORDER BY xid DESC LIMIT 1)
                )
                RETURNING 1
            )
            SELECT (SELECT count(*) FROM deleted), (SELECT count(*) FROM updated)
            """.trimIndent(),
            listOf<Pair<IColumnType<*>, Any?>>(KotlinLocalDateTimeColumnType() to threshold),
            explicitStatementType = StatementType.SELECT,
        ) { rs ->
            rs.next()
            rs.getLong(1)
        } ?: 0L
    }.also { log.debug { "Deleted $it change log entries older than $threshold" } }

    fun retentionThreshold(): LocalDateTime = dateProvider.getCurrentInstant()
        .minus(RELEASED_DATA_CHANGES_RETENTION_DAYS.toInt(), DateTimeUnit.DAY, DateProvider.timeZone)
        .toLocalDateTime(DateProvider.timeZone)
}
