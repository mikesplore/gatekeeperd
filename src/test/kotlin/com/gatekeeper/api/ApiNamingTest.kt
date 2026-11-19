package com.gatekeeper.api

import com.gatekeeper.api.ApiNaming.applyLegacyAliasDeprecationHeaders
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.call
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.serialization.json.Json

class ApiNamingTest {
    private val json = Json {
        encodeDefaults = true
        ignoreUnknownKeys = true
    }

    @Test
    fun `prefer naming=camel omits legacy paywall aliases`() {
        val body = paymentRequiredResponse(
            paywall = null,
            supportContactEmail = "ops@example.test",
            includeLegacyAliases = false,
        )
        val encoded = json.encodeToString(PaymentRequiredResponse.serializer(), body)
        assertTrue(encoded.contains("\"amountDue\""))
        assertTrue(encoded.contains("\"payUrl\""))
        assertFalse(encoded.contains("\"amount_due\""))
        assertFalse(encoded.contains("\"pay_url\""))
        assertFalse(encoded.contains("\"payment_link\""))
        assertNull(body.amount_due)
    }

    @Test
    fun `legacy mode still emits snake_case aliases`() {
        val body = paymentRequiredResponse(
            paywall = null,
            supportContactEmail = "ops@example.test",
            includeLegacyAliases = true,
        )
        val encoded = json.encodeToString(PaymentRequiredResponse.serializer(), body)
        assertTrue(encoded.contains("\"amountDue\""))
        assertTrue(encoded.contains("\"amount_due\""))
    }

    @Test
    fun `prefer naming=camel skips deprecation headers`() = testApplication {
        application {
            routing {
                get("/probe") {
                    assertEquals(ApiNaming.Mode.CAMEL, ApiNaming.modeFor(call))
                    call.applyLegacyAliasDeprecationHeaders()
                    call.respondText("ok")
                }
            }
        }
        val response = client.get("/probe") {
            header(HttpHeaders.Prefer, ApiNaming.PREFER_NAMING_CAMEL)
        }
        assertEquals(HttpStatusCode.OK, response.status)
        assertNull(response.headers["Deprecation"])
        assertNull(response.headers["Sunset"])
    }

    @Test
    fun `default legacy responses advertise sunset`() = testApplication {
        application {
            routing {
                get("/probe") {
                    assertEquals(ApiNaming.Mode.LEGACY, ApiNaming.modeFor(call))
                    call.applyLegacyAliasDeprecationHeaders()
                    call.respondText("ok")
                }
            }
        }
        val response = client.get("/probe")
        assertEquals(HttpStatusCode.OK, response.status)
        assertEquals("true", response.headers["Deprecation"])
        assertEquals(ApiNaming.LEGACY_ALIAS_SUNSET_HTTP_DATE, response.headers["Sunset"])
    }

    @Test
    fun `action response envelope encodes ok and message`() {
        val encoded = json.encodeToString(ActionResponse.serializer(), actionOk("Validated"))
        assertTrue(encoded.contains("\"ok\":true"))
        assertTrue(encoded.contains("\"message\":\"Validated\""))
        assertFalse(encoded.contains("\"data\""))
    }
}
