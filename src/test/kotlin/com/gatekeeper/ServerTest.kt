package com.gatekeeper

import com.gatekeeper.feature.payment.presentation.configurePaymentRoutes
import com.gatekeeper.plugins.configureApiDocumentation
import com.gatekeeper.plugins.configureSerialization
import com.gatekeeper.plugins.HealthDependencyStatus
import com.gatekeeper.plugins.HealthReadinessResponse
import com.gatekeeper.plugins.respondReadiness
import com.gatekeeper.plugins.configureMonitoring
import io.ktor.server.application.install
import io.ktor.server.auth.Authentication
import io.ktor.server.auth.authenticate
import io.ktor.server.auth.bearer
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.response.respond
import io.ktor.server.plugins.BadRequestException
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ServerTest {

    @Test
    fun `OpenAPI document and Swagger UI are served when enabled`() = testApplication {
        application {
            configureApiDocumentation(enabled = true)
        }

        val specification = client.get("/openapi.yaml")
        assertEquals(HttpStatusCode.OK, specification.status)
        kotlin.test.assertTrue(specification.bodyAsText().contains("openapi: 3.0.3"))
        kotlin.test.assertTrue(specification.bodyAsText().contains("/api/admin/projects"))

        val jsonSpecification = client.get("/openapi.json")
        assertEquals(HttpStatusCode.OK, jsonSpecification.status)
        kotlin.test.assertTrue(jsonSpecification.bodyAsText().contains("\"openapi\": \"3.0.3\""))
        kotlin.test.assertTrue(jsonSpecification.bodyAsText().contains("/api/admin/projects"))

        val swagger = client.get("/swagger")
        assertEquals(HttpStatusCode.OK, swagger.status)
        kotlin.test.assertTrue(swagger.bodyAsText().contains("SwaggerUIBundle"))
    }

    @Test
    fun `OpenAPI and Swagger are not served when disabled`() = testApplication {
        application {
            configureApiDocumentation(enabled = false)
        }

        assertEquals(HttpStatusCode.NotFound, client.get("/openapi.yaml").status)
        assertEquals(HttpStatusCode.NotFound, client.get("/openapi.json").status)
        assertEquals(HttpStatusCode.NotFound, client.get("/swagger").status)
    }

    @Test
    fun `not found response does not echo requested path`() = testApplication {
        application {
            configureSerialization()
            configureMonitoring()
        }

        val response = client.get("/api/private-token-path")
        assertEquals(HttpStatusCode.NotFound, response.status)
        val body = response.bodyAsText()
        assertTrue(body.contains("No route matches this request"))
        assertTrue(!body.contains("private-token-path"))
    }

    @Test
    fun `malformed request response does not expose parser detail`() = testApplication {
        application {
            configureSerialization()
            configureMonitoring()
            routing {
                get("/bad-request") { throw BadRequestException("malformed body includes customer@example.com") }
            }
        }

        val response = client.get("/bad-request")
        assertEquals(HttpStatusCode.BadRequest, response.status)
        val body = response.bodyAsText()
        assertTrue(body.contains("The request could not be parsed"))
        assertTrue(!body.contains("customer@example.com"))
    }

    @Test
    fun `OpenAPI covers every route declaration`() {
        val routeRoot = File("src/main/kotlin/com/gatekeeper")
        assertTrue(routeRoot.isDirectory, "Backend route source directory was not found")

        val routeDeclaration = Regex("\\b(get|post|put|patch|delete|head|options)\\s*\\(\\s*\"(/[^\"]*)\"")
        val sourceOperations = routeRoot.walkTopDown()
            .filter { it.isFile && it.extension == "kt" }
            .flatMap { file ->
                routeDeclaration.findAll(file.readText()).map { match ->
                    match.groupValues[1].lowercase() to match.groupValues[2]
                }
            }
            .toSet()

        val specification = File("src/main/resources/openapi/openapi.yaml").readText()
        val pathSections = Regex(
            "(?m)^  (/[^\\r\\n]*):\\r?\\n(.*?)(?=^  /|^components:|\\z)",
            setOf(RegexOption.MULTILINE, RegexOption.DOT_MATCHES_ALL)
        ).findAll(specification)
        val operationDeclaration = Regex("(?m)^    (get|post|put|patch|delete|head|options):\\s*$")
        val documentedOperations = pathSections.flatMap { section ->
            operationDeclaration.findAll(section.groupValues[2]).map { match ->
                match.groupValues[1] to section.groupValues[1]
            }
        }.toSet()

        assertTrue(
            sourceOperations.all { it in documentedOperations },
            "Undocumented route operations:\n${(sourceOperations - documentedOperations).joinToString("\n")}"
        )
    }

    @Test
    fun `health endpoint returns 200`() = testApplication {
        application {
            configureSerialization()
            install(Authentication) {
                bearer("auth-jwt") {
                    authenticate { null }
                }
            }
            routing {
                get("/api/health") {
                    call.respond(mapOf("status" to "ok"))
                }
            }
        }
        val response = client.get("/api/health")
        assertEquals(HttpStatusCode.OK, response.status)
    }

    @Test
    fun `readiness response serializes dependency health`() = testApplication {
        application {
            configureSerialization()
            routing {
                get("/api/health/ready") {
                    call.respondReadiness(
                        HealthReadinessResponse(
                            status = "not_ready",
                            dependencies = HealthDependencyStatus(database = true, redis = false, migrations = true)
                        )
                    )
                }
            }
        }

        val response = client.get("/api/health/ready")
        assertEquals(HttpStatusCode.ServiceUnavailable, response.status)
        assertTrue(response.bodyAsText().contains("\"dependencies\""))
        assertTrue(response.bodyAsText().contains("\"redis\":false"))
    }

    @Test
    fun `admin projects requires authentication`() = testApplication {
        application {
            configureSerialization()
            install(Authentication) {
                bearer("auth-jwt") {
                    authenticate { null }
                }
            }
            routing {
                authenticate("auth-jwt") {
                    get("/api/admin/projects") {
                        call.respond(emptyList<Any>())
                    }
                }
            }
        }
        val response = client.get("/api/admin/projects")
        assertEquals(HttpStatusCode.Unauthorized, response.status)
    }

    @Test
    fun `admin containers requires authentication`() = testApplication {
        application {
            configureSerialization()
            install(Authentication) {
                bearer("auth-jwt") {
                    authenticate { null }
                }
            }
            routing {
                authenticate("auth-jwt") {
                    get("/api/admin/containers") {
                        call.respond(emptyList<Any>())
                    }
                }
            }
        }
        val response = client.get("/api/admin/containers")
        assertEquals(HttpStatusCode.Unauthorized, response.status)
    }

    @Test
    fun `gate pay rejects invalid slug`() = testApplication {
        application {
            configureSerialization()
            configurePaymentRoutes()
        }
        val response = client.get("/api/gate/pay?project=INVALID SLUG")
        assertEquals(HttpStatusCode.BadRequest, response.status)
    }
}
