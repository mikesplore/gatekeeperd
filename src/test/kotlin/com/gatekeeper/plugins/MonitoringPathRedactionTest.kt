package com.gatekeeper.plugins

import kotlin.test.Test
import kotlin.test.assertEquals

class MonitoringPathRedactionTest {
    @Test
    fun `redacts mpesa callback token from telemetry and access log path`() {
        assertEquals(
            "/api/mpesa/callback/[redacted]",
            sanitizeLoggedRequestPath("/api/mpesa/callback/sensitive-callback-token")
        )
    }

    @Test
    fun `preserves paths without a callback token`() {
        assertEquals("/api/mpesa/pay", sanitizeLoggedRequestPath("/api/mpesa/pay"))
    }
}
