package com.gatekeeper.plugins

import io.ktor.http.ContentType
import io.ktor.server.application.Application
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import io.ktor.server.plugins.swagger.swaggerUI

private const val OPENAPI_RESOURCE = "openapi/openapi.yaml"

/**
 * Serves OpenAPI and Swagger UI when [enabled] is true.
 * Production defaults to disabled via `ENABLE_API_DOCS` / AppSettings.apiDocsEnabled.
 */
fun Application.configureApiDocumentation(enabled: Boolean = true) {
    if (!enabled) return

    routing {
        get("/openapi.yaml") {
            val specification = requireNotNull(
                this::class.java.classLoader.getResourceAsStream(OPENAPI_RESOURCE)
            ) { "OpenAPI specification resource '$OPENAPI_RESOURCE' is missing" }
                .bufferedReader()
                .use { it.readText() }
            call.respondText(specification, ContentType.parse("application/yaml"))
        }

        get("/openapi.json") {
            val specification = requireNotNull(
                this::class.java.classLoader.getResourceAsStream("openapi/openapi.json")
            ) { "OpenAPI specification resource 'openapi/openapi.json' is missing" }
                .bufferedReader()
                .use { it.readText() }
            call.respondText(specification, ContentType.Application.Json)
        }

        swaggerUI(path = "/swagger", swaggerFile = OPENAPI_RESOURCE)
    }
}
