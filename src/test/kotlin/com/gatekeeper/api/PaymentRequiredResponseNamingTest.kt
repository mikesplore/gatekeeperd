package com.gatekeeper.api

import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertTrue

class PaymentRequiredResponseNamingTest {
    private val json = Json {
        encodeDefaults = true
        ignoreUnknownKeys = true
    }

    @Test
    fun `paywall json emits camelCase and legacy snake_case fields`() {
        val body = paymentRequiredResponse(paywall = null, supportContactEmail = "ops@example.test")
        val encoded = json.encodeToString(PaymentRequiredResponse.serializer(), body)
        assertTrue(encoded.contains("\"amountDue\""))
        assertTrue(encoded.contains("\"amount_due\""))
        assertTrue(encoded.contains("\"payUrl\""))
        assertTrue(encoded.contains("\"pay_url\""))
        assertTrue(encoded.contains("\"blockReason\""))
        assertTrue(encoded.contains("\"block_reason\""))
        assertTrue(encoded.contains("ops@example.test"))
    }
}
