package com.gatekeeper.integration

import com.gatekeeper.auth.ExposedAuthUserRepository
import com.gatekeeper.db.tables.Users
import com.gatekeeper.plugins.DatabaseFactory
import com.gatekeeper.plugins.RedisService
import org.jetbrains.exposed.sql.selectAll
import org.jetbrains.exposed.sql.transactions.transaction
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.mindrot.jbcrypt.BCrypt
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Real Postgres + Redis coverage via Testcontainers.
 * Requires a working Docker daemon; skips cleanly when containers cannot start.
 */
class DatabaseMigrationIntegrationTest : DatabaseContainersTestSupport() {
    @Test
    fun `flyway migrates to latest schema and admin seed works against redis`() {
        assumeTrue(containersAvailable) {
            "Docker Testcontainers are unavailable in this environment"
        }

        DatabaseFactory.init(postgres.jdbcUrl, postgres.username, postgres.password, "0")
        try {
            assertTrue(DatabaseFactory.isHealthy())
            assertTrue(DatabaseFactory.migrationsHealthy())

            val latestVersion = DatabaseFactory.dataSource.connection.use { connection ->
                connection.prepareStatement(
                    "SELECT MAX(CAST(version AS INTEGER)) FROM flyway_schema_history WHERE success = true AND version ~ '^[0-9]+$'"
                ).use { statement ->
                    statement.executeQuery().use { rs ->
                        check(rs.next()) { "flyway_schema_history is empty" }
                        rs.getInt(1)
                    }
                }
            }
            assertEquals(33, latestVersion, "Expected Flyway to apply through V33")

            RedisService.init(redis.host, redis.firstMappedPort)
            try {
                assertTrue(RedisService.isHealthy())
                ExposedAuthUserRepository().createAdmin(
                    email = "integration-admin@example.test",
                    passwordHash = BCrypt.hashpw("integration-pass", BCrypt.gensalt(4)),
                    role = "admin",
                )
                val count = transaction { Users.selectAll().count() }
                assertTrue(count >= 1L)
            } finally {
                RedisService.close()
            }
        } finally {
            DatabaseFactory.close()
        }
    }
}
