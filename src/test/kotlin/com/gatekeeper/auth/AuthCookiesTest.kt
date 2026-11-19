package com.gatekeeper.auth

import com.gatekeeper.config.AppSettings
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.application.call
import io.ktor.server.response.respondText
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class AuthCookiesTest {
    private val settings = AppSettings.fromEnv(
        mapOf("CORS_ALLOWED_ORIGINS" to "http://localhost:5173,https://gatekeeperd.example.com"),
        loadDotenv = false,
    )

    @Test
    fun `cookie-only refresh rejects disallowed origin`() = testApplication {
        application {
            routing {
                post("/probe") {
                    val allowed = AuthCookies.run {
                        call.cookieRefreshOriginAllowed(settings, usedCookieOnly = true)
                    }
                    call.respondText(
                        if (allowed) "ok" else "denied",
                        status = if (allowed) HttpStatusCode.OK else HttpStatusCode.Forbidden,
                    )
                }
            }
        }
        val denied = client.post("/probe") {
            header(HttpHeaders.Origin, "https://evil.example")
        }
        assertEquals(HttpStatusCode.Forbidden, denied.status)

        val allowed = client.post("/probe") {
            header(HttpHeaders.Origin, "http://localhost:5173")
        }
        assertEquals(HttpStatusCode.OK, allowed.status)
        assertEquals("ok", allowed.bodyAsText())
    }

    @Test
    fun `body-token refresh skips origin check`() = testApplication {
        application {
            routing {
                post("/probe") {
                    val allowed = AuthCookies.run {
                        call.cookieRefreshOriginAllowed(settings, usedCookieOnly = false)
                    }
                    assertTrue(allowed)
                    call.respondText("ok")
                }
            }
        }
        val response = client.post("/probe") {
            header(HttpHeaders.Origin, "https://evil.example")
            contentType(ContentType.Application.Json)
            setBody("""{"refreshToken":"x"}""")
        }
        assertEquals(HttpStatusCode.OK, response.status)
    }
}
