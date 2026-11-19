package com.gatekeeper.integration

import com.redis.testcontainers.RedisContainer
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.testcontainers.containers.PostgreSQLContainer
import org.testcontainers.DockerClientFactory

/** Shared opt-in Testcontainers fixture for repository and migration integration tests. */
abstract class DatabaseContainersTestSupport {
    companion object {
        @JvmStatic
        protected lateinit var postgres: PostgreSQLContainer<*>
        @JvmStatic
        protected lateinit var redis: RedisContainer

        @JvmStatic
        @Volatile
        protected var containersAvailable: Boolean = false

        @JvmStatic
        @BeforeAll
        fun startContainers() {
            containersAvailable = false
            if (!DockerClientFactory.instance().isDockerAvailable) return
            runCatching {
                postgres = PostgreSQLContainer("postgres:16-alpine").withDatabaseName("gatekeeper_test")
                    .withUsername("gatekeeper").withPassword("gatekeeper")
                redis = RedisContainer("redis:7-alpine")
                postgres.start()
                redis.start()
                containersAvailable = postgres.isRunning && redis.isRunning
            }
        }

        @JvmStatic
        @AfterAll
        fun stopContainers() {
            if (::redis.isInitialized) runCatching { redis.stop() }
            if (::postgres.isInitialized) runCatching { postgres.stop() }
        }
    }
}
