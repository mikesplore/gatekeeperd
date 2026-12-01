package com.gatekeeper.feature.deployment.data.persistence

import com.gatekeeper.db.tables.DeploymentExecutions
import com.gatekeeper.db.tables.DeploymentJobs
import com.gatekeeper.db.tables.Services
import com.gatekeeper.docker.VolumeMount
import com.gatekeeper.feature.deployment.domain.repository.DeploymentJobRecord
import com.gatekeeper.security.SecretValueCipher
import kotlinx.serialization.json.Json
import org.jetbrains.exposed.sql.ResultRow
import org.jetbrains.exposed.sql.SqlExpressionBuilder.eq
import org.jetbrains.exposed.sql.and
import org.jetbrains.exposed.sql.selectAll
import java.time.LocalDateTime
import java.util.UUID

internal data class SecretSetReference(val id: UUID, val version: Int)
internal data class SharedEnvironmentSetReference(val id: UUID, val version: Int)

internal fun <T> preferredDeploymentConfiguration(
    serviceConfigurations: List<T>,
    legacyConfigurations: List<T>,
    updatedAt: (T) -> LocalDateTime,
    createdAt: (T) -> LocalDateTime
): T? = (serviceConfigurations.ifEmpty { legacyConfigurations })
    .maxWithOrNull(compareBy<T>(updatedAt).thenBy(createdAt))

internal fun defaultServiceId(projectId: UUID): UUID = Services.selectAll().where {
    (Services.projectId eq projectId) and (Services.isDefault eq true)
}.singleOrNull()?.get(Services.id) ?: error("Default service not found for project $projectId")

internal fun requireDeploymentEnvironment(value: String): String = value.trim().also {
    require(it.isNotEmpty()) { "Deployment environment must not be blank" }
}

internal val deploymentSupportedReadinessTypes = setOf("docker", "http", "tcp", "process")

internal fun validateDeploymentReadiness(type: String?, target: String?, timeout: Int, interval: Int, probeTimeout: Int) {
    require(type == null || type.trim().lowercase() in deploymentSupportedReadinessTypes) {
        "Readiness type must be docker, http, tcp, or process"
    }
    require(timeout in 1..600) { "Readiness timeout must be between 1 and 600 seconds" }
    require(interval in 1..30) { "Readiness interval must be between 1 and 30 seconds" }
    require(probeTimeout in 100..30000) { "Readiness probe timeout must be between 100 and 30000 milliseconds" }
    require(type == null || type.lowercase() == "process" || !target.isNullOrBlank() || type.lowercase() == "docker") {
        "Readiness target is required for HTTP or TCP probes"
    }
}

internal fun ResultRow.toDeploymentJobRecord(includeSecretEnv: Boolean = true): DeploymentJobRecord {
    val id = this[DeploymentJobs.id]
    val execution = DeploymentExecutions.selectAll().where { DeploymentExecutions.id eq id }.singleOrNull()
    val serviceId = this[DeploymentJobs.serviceId] ?: defaultServiceId(this[DeploymentJobs.projectId])
    val serviceName = Services.selectAll().where { Services.id eq serviceId }.singleOrNull()?.get(Services.name) ?: "default"
    return DeploymentJobRecord(
        this[DeploymentJobs.id],
        this[DeploymentJobs.repository],
        this[DeploymentJobs.gitRef],
        this[DeploymentJobs.registry],
        this[DeploymentJobs.imageName],
        this[DeploymentJobs.imageTag],
        this[DeploymentJobs.hostPort],
        this[DeploymentJobs.containerPort],
        this[DeploymentJobs.network],
        this[DeploymentJobs.restartPolicy],
        this[DeploymentJobs.preset],
        Json.decodeFromString(this[DeploymentJobs.runtimeOptionsJson]),
        runCatching { Json.decodeFromString<Map<String, String>>(this[DeploymentJobs.envJson]) }.getOrDefault(emptyMap()),
        if (includeSecretEnv) {
            this[DeploymentJobs.secretEnvEncrypted]?.let {
                Json.decodeFromString<Map<String, String>>(SecretValueCipher.decrypt(it))
            }.orEmpty()
        } else {
            emptyMap()
        },
        runCatching { Json.decodeFromString<List<VolumeMount>>(this[DeploymentJobs.volumesJson]) }.getOrDefault(emptyList()),
        this[DeploymentJobs.createNetworkIfMissing],
        this[DeploymentJobs.status],
        this[DeploymentJobs.currentStep],
        this[DeploymentJobs.logs],
        this[DeploymentJobs.commitSha],
        this[DeploymentJobs.imageDigest],
        this[DeploymentJobs.errorMessage],
        this[DeploymentJobs.createdAt],
        this[DeploymentJobs.startedAt],
        this[DeploymentJobs.completedAt],
        this[DeploymentJobs.updatedAt],
        this[DeploymentJobs.projectId],
        this[DeploymentJobs.triggerSource],
        this[DeploymentJobs.environment],
        this[DeploymentJobs.readinessType],
        this[DeploymentJobs.readinessTarget],
        this[DeploymentJobs.readinessTimeoutSeconds],
        this[DeploymentJobs.readinessIntervalSeconds],
        this[DeploymentJobs.readinessProbeTimeoutMillis],
        execution?.get(DeploymentExecutions.secretSetId),
        execution?.get(DeploymentExecutions.secretSetVersion),
        serviceId,
        serviceName,
        this[DeploymentJobs.claimToken]
    )
}