package org.loculus.backend.config

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.boot.health.contributor.Health
import org.springframework.boot.health.contributor.HealthIndicator
import org.springframework.stereotype.Component
import java.sql.SQLException
import javax.sql.DataSource

private val logger = mu.KotlinLogging.logger {}

/** PostgreSQL `undefined_table`. Flyway has not created `flyway_schema_history`. */
internal const val UNDEFINED_TABLE = "42P01"

internal const val APPLIED_MIGRATIONS_SQL = "SELECT COUNT(*) FROM flyway_schema_history WHERE success"

/**
 * Liveness check for deployments whose database is the ephemeral dev stand-in.
 *
 * Flyway migrates only when the backend process starts. After that stand-in pod is
 * recreated the schema is gone, but this process keeps running and every request fails.
 * Failing liveness makes Kubernetes start a new process, which migrates again.
 *
 * A database that is merely unreachable does not fail the check. Liveness restarts the
 * pod, so a short outage must not take the backend down with it. The next probe retries
 * once the stand-in is back, and then sees the missing schema.
 *
 * The chart adds this indicator to the liveness group only when
 * [BackendSpringProperty.RESTART_ON_EMPTY_SCHEMA] is true. The contributor name is
 * `ephemeralSchema` (this bean name without the `HealthIndicator` suffix).
 */
@Component
@ConditionalOnProperty(name = [BackendSpringProperty.RESTART_ON_EMPTY_SCHEMA], havingValue = "true")
class EphemeralSchemaHealthIndicator(private val dataSource: DataSource) : HealthIndicator {
    override fun health(): Health = try {
        dataSource.connection.use { connection ->
            connection.createStatement().use { statement ->
                // Stay inside the liveness probe timeout. A timed-out query is reported
                // as unreachable below, which does not restart the backend.
                statement.queryTimeout = 2
                statement.executeQuery(APPLIED_MIGRATIONS_SQL).use { resultSet ->
                    val applied = if (resultSet.next()) resultSet.getInt(1) else 0
                    if (applied > 0) {
                        Health.up().build()
                    } else {
                        down("flyway_schema_history has no successful migration")
                    }
                }
            }
        }
    } catch (exception: SQLException) {
        if (isUndefinedTable(exception)) {
            down("flyway_schema_history is missing")
        } else {
            Health.up().withDetail("database", "unreachable").build()
        }
    }

    private fun down(reason: String): Health {
        logger.warn {
            "Ephemeral database has no schema ($reason); liveness will restart the backend so Flyway can migrate"
        }
        return Health.down().withDetail("reason", reason).build()
    }
}

internal fun isUndefinedTable(exception: SQLException): Boolean {
    var current: SQLException? = exception
    while (current != null) {
        if (current.sqlState == UNDEFINED_TABLE) {
            return true
        }
        current = current.nextException
    }
    var cause: Throwable? = exception.cause
    while (cause != null) {
        if (cause is SQLException && cause.sqlState == UNDEFINED_TABLE) {
            return true
        }
        cause = cause.cause
    }
    return false
}
