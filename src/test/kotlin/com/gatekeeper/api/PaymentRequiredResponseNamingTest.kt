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

    @Test
    fun `initialize payment response prefers paymentLink`() {
        val dual = InitializePaymentResponseFixture.encode(includeLegacy = true)
        assertTrue(dual.contains("\"paymentLink\""))
        assertTrue(dual.contains("\"payment_link\""))
        val camel = InitializePaymentResponseFixture.encode(includeLegacy = false)
        assertTrue(camel.contains("\"paymentLink\""))
        assertTrue(!camel.contains("\"payment_link\""))
    }
}

private object InitializePaymentResponseFixture {
    private val json = Json { encodeDefaults = true; ignoreUnknownKeys = true }

    fun encode(includeLegacy: Boolean): String {
        val body = com.gatekeeper.feature.payment.presentation.InitializePaymentResponse(
            paymentLink = "https://pay.example/test",
            payment_link = "https://pay.example/test".takeIf { includeLegacy },
        )
        return json.encodeToString(
            com.gatekeeper.feature.payment.presentation.InitializePaymentResponse.serializer(),
            body,
        )
    }
}
