package org.loculus.backend.config

import io.mockk.every
import io.mockk.mockk
import org.hamcrest.MatcherAssert.assertThat
import org.hamcrest.Matchers.`is`
import org.junit.jupiter.api.Test
import org.springframework.boot.health.contributor.Status
import java.sql.Connection
import java.sql.ResultSet
import java.sql.SQLException
import java.sql.Statement
import javax.sql.DataSource

class EphemeralSchemaHealthIndicatorTest {
    @Test
    fun `GIVEN applied migrations THEN liveness is up`() {
        val indicator = indicator(dataSource(appliedMigrations = 4))

        assertThat(indicator.health().status, `is`(Status.UP))
    }

    @Test
    fun `GIVEN an empty migration history THEN liveness is down`() {
        val indicator = indicator(dataSource(appliedMigrations = 0))

        val health = indicator.health()

        assertThat(health.status, `is`(Status.DOWN))
        assertThat(health.details["reason"], `is`("flyway_schema_history has no successful migration"))
    }

    @Test
    fun `GIVEN the migration table is missing THEN liveness is down`() {
        val indicator = indicator(dataSource(queryError = SQLException("relation does not exist", UNDEFINED_TABLE)))

        val health = indicator.health()

        assertThat(health.status, `is`(Status.DOWN))
        assertThat(health.details["reason"], `is`("flyway_schema_history is missing"))
    }

    @Test
    fun `GIVEN the undefined-table error is chained THEN liveness is down`() {
        val cause = SQLException("relation does not exist", UNDEFINED_TABLE)
        val indicator = indicator(dataSource(queryError = SQLException("query failed").apply { initCause(cause) }))

        assertThat(indicator.health().status, `is`(Status.DOWN))
    }

    @Test
    fun `GIVEN the database is unreachable THEN liveness stays up`() {
        val dataSource = mockk<DataSource>()
        every { dataSource.connection } throws SQLException("connection refused", "08001")
        val indicator = indicator(dataSource)

        val health = indicator.health()

        assertThat(health.status, `is`(Status.UP))
        assertThat(health.details["database"], `is`("unreachable"))
    }

    private fun indicator(dataSource: DataSource) = EphemeralSchemaHealthIndicator(dataSource)

    private fun dataSource(appliedMigrations: Int = 0, queryError: SQLException? = null): DataSource {
        val resultSet = mockk<ResultSet>()
        every { resultSet.next() } returns true
        every { resultSet.getInt(1) } returns appliedMigrations
        every { resultSet.close() } returns Unit

        val statement = mockk<Statement>()
        if (queryError == null) {
            every { statement.executeQuery(APPLIED_MIGRATIONS_SQL) } returns resultSet
        } else {
            every { statement.executeQuery(APPLIED_MIGRATIONS_SQL) } throws queryError
        }
        every { statement.queryTimeout = any() } returns Unit
        every { statement.close() } returns Unit

        val connection = mockk<Connection>()
        every { connection.createStatement() } returns statement
        every { connection.close() } returns Unit

        val dataSource = mockk<DataSource>()
        every { dataSource.connection } returns connection
        return dataSource
    }
}
