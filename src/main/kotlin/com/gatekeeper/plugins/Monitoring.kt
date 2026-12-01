package com.gatekeeper.plugins

import com.gatekeeper.api.respondError
import com.gatekeeper.api.HttpApiException
import io.ktor.http.*
import io.ktor.server.application.*
import io.ktor.server.plugins.calllogging.*
import io.ktor.server.plugins.ContentTransformationException
import io.ktor.server.plugins.statuspages.*
import io.ktor.server.request.*
import io.ktor.server.plugins.BadRequestException
import kotlinx.serialization.SerializationException
import org.slf4j.LoggerFactory
import org.slf4j.MDC
import org.slf4j.event.Level
import java.util.UUID

private val logger = LoggerFactory.getLogger("com.gatekeeper.plugins.Monitoring")

internal fun sanitizeLoggedRequestPath(path: String): String =
    Regex("(?i)(/api/mpesa/callback/)[^/]+")
        .replace(path) { "${it.groupValues[1]}[redacted]" }

class NotFoundException(override val message: String) : RuntimeException(message)

fun Application.configureMonitoring() {
    intercept(ApplicationCallPipeline.Setup) {
        val requestId = call.request.headers["X-Request-ID"]
            ?.trim()
            ?.takeIf { it.length in 1..128 && it.all { character -> character.isLetterOrDigit() || character in "-_." } }
            ?: UUID.randomUUID().toString()
        call.response.headers.append("X-Request-ID", requestId)
        MDC.put("requestId", requestId)
        val loggedPath = sanitizeLoggedRequestPath(call.request.path())
        val span = Telemetry.tracer.spanBuilder("${call.request.httpMethod.value} $loggedPath").setAttribute("http.method", call.request.httpMethod.value).setAttribute("http.route", loggedPath).startSpan()
        span.makeCurrent().use {
        try {
            proceed()
        } finally {
            span.end()
            MDC.remove("requestId")
        }
        }
    }

    install(CallLogging) {
        level = Level.INFO
        filter { call -> call.request.path().startsWith("/api") }
        format { call -> "${call.request.httpMethod.value} ${sanitizeLoggedRequestPath(call.request.path())}" }
    }

    install(StatusPages) {
        status(HttpStatusCode.NotFound) { call, _ ->
            call.respondError(
                HttpStatusCode.NotFound,
                "route_not_found",
                "No route matches this request"
            )
        }
        exception<SerializationException> { call, ex ->
            logger.error("JSON serialization failed for {} {}", call.request.httpMethod.value, sanitizeLoggedRequestPath(call.request.path()), ex)
            call.respondError(
                HttpStatusCode.InternalServerError,
                "serialization_error",
                "Failed to encode or decode JSON for this request"
            )
        }
        exception<BadRequestException> { call, ex ->
            logger.info("Rejected malformed request {} {}", call.request.httpMethod.value, sanitizeLoggedRequestPath(call.request.path()))
            call.respondError(
                HttpStatusCode.BadRequest,
                "invalid_request",
                "The request could not be parsed"
            )
        }
        exception<ContentTransformationException> { call, ex ->
            logger.info("Rejected invalid request body {} {}", call.request.httpMethod.value, sanitizeLoggedRequestPath(call.request.path()))
            call.respondError(
                HttpStatusCode.BadRequest,
                "invalid_request",
                "The request body could not be parsed"
            )
        }
        exception<HttpApiException> { call, ex ->
            call.respondError(ex.status, ex.code, ex.message)
        }
        exception<NotFoundException> { call, ex ->
            call.respondError(HttpStatusCode.NotFound, "not_found", ex.message)
        }
        exception<Throwable> { call, ex ->
            logger.error("Unhandled exception", ex)
            call.respondError(HttpStatusCode.InternalServerError, "internal_server_error", "An unexpected error occurred")
        }
    }
}
