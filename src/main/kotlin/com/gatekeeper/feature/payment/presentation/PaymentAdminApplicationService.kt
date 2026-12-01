package com.gatekeeper.feature.payment.presentation

import com.gatekeeper.feature.payment.domain.usecase.RecordCashPayment
import java.math.BigDecimal
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.format.DateTimeParseException
import java.util.UUID

class PaymentAdminApplicationService(private val recordCashPayment: RecordCashPayment) {
    fun captureCashPayment(
        serviceId: UUID,
        amount: Double,
        currency: String?,
        paidAt: String?,
        receiptNumber: String?,
        notes: String?,
        actor: String
    ) = runCatching {
        require(amount.isFinite() && amount > 0.0) { "Payment amount must be greater than zero" }
        val paidAtValue = paidAt?.takeIf { it.isNotBlank() }?.let(::parseCashPaidAt)
        recordCashPayment(
            RecordCashPayment.Command(
                serviceId, BigDecimal.valueOf(amount), currency, paidAtValue, receiptNumber, notes, actor
            )
        ).getOrThrow()
    }

    companion object {
        private val businessZone: ZoneId = ZoneId.of("Africa/Nairobi")

        /**
         * Accepts a local ISO date-time (stored as-is) or one with an offset (converted to Africa/Nairobi, the
         * zone used for stored payment timestamps). Anything else is rejected instead of silently becoming "now".
         */
        fun parseCashPaidAt(value: String): LocalDateTime {
            val text = value.trim()
            return try {
                LocalDateTime.parse(text)
            } catch (_: DateTimeParseException) {
                try {
                    OffsetDateTime.parse(text).atZoneSameInstant(businessZone).toLocalDateTime()
                } catch (_: DateTimeParseException) {
                    throw InvalidPaidAtException()
                }
            }
        }
    }
}

class InvalidPaidAtException : IllegalArgumentException("paidAt must be an ISO-8601 date-time")
