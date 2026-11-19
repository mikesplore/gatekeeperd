package com.gatekeeper

import com.gatekeeper.config.AppSettings
import com.gatekeeper.plugins.HealthApplicationService
import com.gatekeeper.plugins.Metrics
import com.gatekeeper.plugins.configureRouting
import com.gatekeeper.plugins.configureSerialization
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.install
import io.ktor.server.testing.testApplication
import org.koin.dsl.module
import org.koin.ktor.plugin.Koin
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ServerMetricsRouteTest {
    @Test
    fun `prometheus metrics endpoint serves text exposition when enabled`() = testApplication {
        Metrics.increment("worker.run")
        val settings = AppSettings.fromEnv(
            mapOf("ENABLE_PROMETHEUS_METRICS" to "true"),
            loadDotenv = false,
        )
        application {
            install(Koin) {
                modules(
                    module {
                        single { settings }
                        single { HealthApplicationService() }
                    }
                )
            }
            configureSerialization()
            configureRouting()
        }

        val response = client.get("/metrics")
        assertEquals(HttpStatusCode.OK, response.status)
        assertTrue(response.bodyAsText().contains("gatekeeperd_worker_run"))
    }

    @Test
    fun `prometheus metrics endpoint can be disabled`() = testApplication {
        val settings = AppSettings.fromEnv(
            mapOf("ENABLE_PROMETHEUS_METRICS" to "false"),
            loadDotenv = false,
        )
        application {
            install(Koin) {
                modules(
                    module {
                        single { settings }
                        single { HealthApplicationService() }
                    }
                )
            }
            configureSerialization()
            configureRouting()
        }
        assertEquals(HttpStatusCode.NotFound, client.get("/metrics").status)
    }
}
