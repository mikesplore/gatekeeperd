package com.gatekeeper.api

import io.ktor.http.HttpHeaders
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.header
import io.ktor.server.response.header

/**
 * Field-naming policy for JSON responses.
 *
 * Canonical wire format is camelCase. Legacy snake_case aliases remain available for
 * compatibility until [LEGACY_ALIAS_SUNSET_HTTP_DATE], and are omitted when the client
 * sends `Prefer: naming=camel`.
 */
object ApiNaming {
    const val PREFER_NAMING_CAMEL = "naming=camel"
    const val PREFER_NAMING_LEGACY = "naming=legacy"

    /** HTTP-date Sunset for snake_case aliases (RFC 8594). */
    const val LEGACY_ALIAS_SUNSET_HTTP_DATE = "Fri, 19 Nov 2027 00:00:00 GMT"

    const val DEPRECATION_DOCS_PATH = "/docs/API.md#field-naming-and-deprecation"

    enum class Mode {
        /** camelCase only (preferred). */
        CAMEL,

        /** camelCase plus deprecated snake_case aliases (default for compatibility). */
        LEGACY,
    }

    fun modeFor(call: ApplicationCall): Mode {
        val prefer = call.request.header(HttpHeaders.Prefer).orEmpty()
        val tokens = prefer.split(',').map { it.trim().lowercase() }.filter { it.isNotEmpty() }
        return when {
            tokens.any { it == PREFER_NAMING_CAMEL } -> Mode.CAMEL
            tokens.any { it == PREFER_NAMING_LEGACY } -> Mode.LEGACY
            else -> Mode.LEGACY
        }
    }

    fun includeLegacyAliases(call: ApplicationCall): Boolean = modeFor(call) == Mode.LEGACY

    /**
     * Advertise deprecation when a response still includes snake_case aliases.
     * No-op for camel-only responses.
     */
    fun ApplicationCall.applyLegacyAliasDeprecationHeaders() {
        if (!includeLegacyAliases(this)) return
        response.header("Deprecation", "true")
        response.header("Sunset", LEGACY_ALIAS_SUNSET_HTTP_DATE)
        response.header(
            HttpHeaders.Link,
            "<$DEPRECATION_DOCS_PATH>; rel=\"deprecation\"; type=\"text/markdown\""
        )
    }
}
