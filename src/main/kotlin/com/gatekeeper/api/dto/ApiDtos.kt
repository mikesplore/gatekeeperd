package com.gatekeeper.api.dto

import com.gatekeeper.feature.audit.domain.repository.AuditRepository
import com.gatekeeper.feature.payment.domain.model.Payment
import com.gatekeeper.feature.project.domain.repository.ProjectAdjustmentRepository
import com.gatekeeper.feature.payment.domain.model.ProjectFinancials
import com.gatekeeper.feature.project.domain.model.ProjectRecord
import kotlinx.serialization.Serializable
import java.time.LocalDateTime
import com.gatekeeper.api.ApiTimestamp
import java.time.LocalDate

private fun LocalDateTime.toNairobiTimestamp(): String = ApiTimestamp.format(this)

@Serializable
data class PaginatedResponse<T>(val data: List<T>, val total: Long, val limit: Int, val offset: Int, val hasMore: Boolean)

@Serializable
data class ProjectResponse(
    val id: String,
    val slug: String,
    val name: String,
    val domain: String,
    val status: String,
    val blockReason: String? = null,
    val deploymentMode: String,
    val serviceMode: String,
    val lifecycleStatus: String,
    val customerName: String? = null,
    val customerEmail: String? = null,
    val customerPhone: String? = null,
    val customerId: String? = null,
    val billingName: String? = null,
    val billingEmail: String? = null,
    val billingAddress: String? = null,
    val paystackCustomerCode: String? = null,
    val amountDue: Double? = null,
    val baseAmount: Double? = null,
    val additionalCharges: Double = 0.0,
    val discounts: Double = 0.0,
    val successfulPayments: Double = 0.0,
    val remainingBalance: Double? = null,
    val currency: String,
    val dueDate: String? = null,
    val gracePeriodDays: Int,
    val createdAt: String,
    val updatedAt: String,
)

@Serializable
data class PaymentResponse(
    val id: String,
    val projectId: String,
    val serviceId: String? = null,
    val provider: String,
    val providerReference: String,
    val paystackReference: String,
    val amount: Double,
    val status: String,
    val gatewayStatus: String,
    val verifiedVia: String? = null,
    val paidAt: String? = null,
    val rawWebhookPayload: String? = null,
    val createdAt: String
)

@Serializable
data class ProjectAdjustmentResponse(
    val id: String,
    val projectId: String,
    val type: String,
    val amount: Double,
    val reason: String,
    val actor: String,
    val createdAt: String
)

fun ProjectAdjustmentRepository.Record.toResponse() = ProjectAdjustmentResponse(
    id = id.toString(), projectId = projectId.toString(), type = type.name,
    amount = amount.toDouble(), reason = reason, actor = actor, createdAt = createdAt.toNairobiTimestamp()
)

@Serializable
data class PaymentAdminResponse(
    val id: String,
    val projectId: String,
    val projectName: String,
    val projectSlug: String,
    val provider: String,
    val providerReference: String,
    val paystackReference: String,
    val amount: Double,
    val gatewayStatus: String,
    val verifiedVia: String? = null,
    val paidAt: String? = null,
    val createdAt: String,
    val serviceId: String? = null,
    val currency: String? = null
)

@Serializable
data class PaymentsListResponse(
    val payments: List<PaymentAdminResponse>,
    val total: Long,
    val limit: Int,
    val offset: Int
)

@Serializable
data class ProjectsListResponse(
    val projects: List<ProjectResponse>,
    val total: Int,
    val limit: Int,
    val offset: Int
)

@Serializable
data class OverdueProjectResponse(
    val slug: String,
    val name: String,
    val customerName: String? = null,
    val customerEmail: String? = null,
    val billingName: String? = null,
    val billingEmail: String? = null,
    val billingAddress: String? = null,
    val dueDate: String,
    val daysOverdue: Long,
    val gracePeriodDays: Int,
    val willAutoBlockOn: String,
    val amountDue: Double
)

@Serializable
data class RevenueMonthResponse(
    val month: String,
    val amount: Double
)

@Serializable
data class RevenueReportResponse(
    val totalThisMonth: Double,
    val totalLastMonth: Double,
    val currency: String,
    val byMonth: List<RevenueMonthResponse>,
    val totalPayments: Long,
    val successfulPayments: Long,
    val pendingPayments: Long,
    val failedPayments: Long
)

@Serializable
data class PaymentEventAdminResponse(
    val id: String,
    val dedupeKey: String? = null,
    val eventType: String,
    val provider: String = "paystack",
    val paystackReference: String? = null,
    val processingStatus: String,
    val processingAttempts: Int,
    val processingError: String? = null,
    val receivedAt: String,
    val processedAt: String? = null
)

@Serializable
data class AuditLogResponse(
    val id: String,
    val projectId: String? = null,
    val action: String,
    val actor: String,
    val reason: String? = null,
    val createdAt: String
)

@Serializable
data class AuditLogPageResponse(val entries: List<AuditLogResponse>, val total: Long, val limit: Int, val offset: Int, val hasMore: Boolean)

@Serializable
data class ProjectDetailResponse(
    val project: ProjectResponse,
    val payments: List<PaymentResponse>,
    val auditLog: List<AuditLogResponse>,
    val adjustments: List<ProjectAdjustmentResponse> = emptyList(),
    /** Deprecated snake_case alias of [auditLog]; null when the client sends `Prefer: naming=camel`. */
    val audit_log: List<AuditLogResponse>? = null
)

@Serializable
data class StatusChangeResponse(
    val status: String,
    val slug: String
)

fun ProjectRecord.toResponse(financials: ProjectFinancials): ProjectResponse = ProjectResponse(
    id = id.toString(),
    slug = slug,
    name = name,
    domain = domain,
    status = status,
    blockReason = blockReason,
    deploymentMode = deploymentMode,
    serviceMode = serviceMode,
    lifecycleStatus = lifecycleStatus,
    customerName = customerName,
    customerEmail = customerEmail,
    customerPhone = customerPhone,
    customerId = customerId?.toString(),
    billingName = billingName,
    billingEmail = billingEmail,
    billingAddress = billingAddress,
    paystackCustomerCode = paystackCustomerCode,
    amountDue = amountDue?.toDouble(),
    baseAmount = baseAmount?.toDouble(),
    additionalCharges = financials.additionalCharges.toDouble(),
    discounts = financials.discounts.toDouble(),
    successfulPayments = financials.paid.toDouble(),
    remainingBalance = financials.outstanding.toDouble(),
    currency = currency,
    dueDate = dueDate?.toString(),
    gracePeriodDays = gracePeriodDays,
    createdAt = createdAt.toNairobiTimestamp(),
    updatedAt = updatedAt.toNairobiTimestamp(),
)

fun Payment.toResponse(): PaymentResponse = PaymentResponse(
    id = id.toString(), projectId = projectId.toString(), provider = provider.lowercase(),
    serviceId = serviceId?.toString(),
    providerReference = providerReference, paystackReference = providerReference,
    amount = amount.toDouble(), status = recordStatus, gatewayStatus = status,
    verifiedVia = verifiedVia, paidAt = paidAt?.toNairobiTimestamp(), rawWebhookPayload = rawPayload,
    createdAt = createdAt?.toNairobiTimestamp() ?: ""
)

fun AuditRepository.Record.toResponse(): AuditLogResponse = AuditLogResponse(
    id = id.toString(),
    projectId = projectId?.toString(),
    action = action,
    actor = actor,
    reason = reason,
    createdAt = createdAt.toNairobiTimestamp()
)
