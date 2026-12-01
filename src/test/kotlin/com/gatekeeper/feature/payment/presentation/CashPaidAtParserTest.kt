package com.gatekeeper.feature.payment.presentation

import java.time.LocalDateTime
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class CashPaidAtParserTest {
    @Test
    fun `local date time is kept as written`() {
        assertEquals(
            LocalDateTime.of(2026, 9, 20, 10, 30),
            PaymentAdminApplicationService.parseCashPaidAt("2026-09-20T10:30:00")
        )
    }

    @Test
    fun `offset date time is converted to Nairobi local time`() {
        assertEquals(
            LocalDateTime.of(2026, 9, 20, 10, 30),
            PaymentAdminApplicationService.parseCashPaidAt("2026-09-20T07:30:00Z")
        )
        assertEquals(
            LocalDateTime.of(2026, 9, 20, 10, 30),
            PaymentAdminApplicationService.parseCashPaidAt("2026-09-20T10:30:00+03:00")
        )
    }

    @Test
    fun `garbage is rejected instead of becoming now`() {
        assertFailsWith<InvalidPaidAtException> { PaymentAdminApplicationService.parseCashPaidAt("yesterday") }
    }
}
