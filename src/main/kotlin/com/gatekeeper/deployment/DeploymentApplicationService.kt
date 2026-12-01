package com.gatekeeper.deployment

import com.gatekeeper.db.tables.AuditLog
import com.gatekeeper.db.tables.Deployments
import java.time.LocalDateTime
import java.util.UUID
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.jetbrains.exposed.sql.SqlExpressionBuilder.eq
import org.jetbrains.exposed.sql.SqlExpressionBuilder.neq
import org.jetbrains.exposed.sql.and
import org.jetbrains.exposed.sql.deleteWhere
import org.jetbrains.exposed.sql.insert
import org.jetbrains.exposed.sql.selectAll
import org.jetbrains.exposed.sql.transactions.transaction
import org.jetbrains.exposed.sql.update

/** The only writer of canonical deployment lifecycle state. */
object DeploymentApplicationService {
    enum class DeleteDeploymentResult {
        DELETED,
        NOT_FOUND,
        ACTIVE,
        NOT_TERMINAL,
        RUNTIME_ATTACHED,
        RUNTIME_IN_USE
    }

    data class CutoverRecoveryRecord(
        val state: String,
        val previousNginxConfig: String?,
        val previousDeploymentId: UUID?,
        val serviceId: UUID? = null,
        val environment: String = "production",
        val files: DurableCutoverFiles? = null
    )

    data class CandidateRuntime(
        val projectId: UUID,
        val projectSlug: String?,
        val name: String?,
        val hostPort: Int?,
        val ports: Map<Int, Int>,
        val status: DeploymentStatus
    )

    data class ActiveRuntime(
        val id: UUID,
        val executionId: UUID,
        val name: String?,
        val hostPort: Int?,
        val image: String?,
        val hostConfigPort: Int?,
        val containerPort: Int?,
        val network: String,
        val restartPolicy: String,
        val env: Map<String, String>,
        val secretEnv: Map<String, String>,
        val volumes: List<com.gatekeeper.docker.VolumeMount>,
        val ports: Map<Int, Int>,
        val portHostIps: Map<Int, String>,
        val networks: List<String>,
        val runtimeOptions: com.gatekeeper.docker.ContainerRuntimeOptions,
        val triggerSource: String
    )

    data class ActiveDeploymentRuntime(
        val id: UUID,
        val projectId: UUID,
        val environment: String,
        val status: DeploymentStatus,
        val containerName: String?,
        val containerPort: Int?,
        val publishedPorts: Map<Int, Int>,
        val serviceId: UUID = UUID(0, 0)
    )

    data class ActiveDeploymentSummary(
        val id: UUID,
        val projectId: UUID,
        val environment: String,
        val status: String,
        val triggerSource: String,
        val createdAt: LocalDateTime,
        val activeAt: LocalDateTime?,
        val containerName: String?,
        val runtimeHostPort: Int?,
        val runtimePorts: Map<Int, Int>,
        val imageName: String,
        val imageTag: String,
        val imageDigest: String?,
        val commitSha: String?,
        val credentialSetId: UUID?,
        val credentialSetVersion: Int?,
        val secretSetId: UUID?,
        val secretSetVersion: Int?
    )

    data class DeploymentHistoryEntry(
        val id: UUID,
        val projectId: UUID,
        val environment: String,
        val status: String,
        val sourceCommit: String?,
        val imageName: String,
        val imageTag: String,
        val imageDigest: String?,
        val triggerSource: String,
        val actor: String?,
        val createdAt: LocalDateTime,
        val activeAt: LocalDateTime?,
        val failureReason: String?,
        val healthCheckResult: String,
        val credentialSetId: UUID?,
        val credentialSetVersion: Int?,
        val secretSetId: UUID?,
        val secretSetVersion: Int?,
        val canRollback: Boolean,
        val canRedeploy: Boolean,
        val canCancel: Boolean,
        val configurationId: UUID,
        val cutoverState: String,
        val cutoverError: String?,
        val runtimeContainerName: String?,
        val runtimeHostPort: Int?,
        val runtimePorts: Map<Int, Int>
    )

    data class RollbackArtifact(val image: String, val commitSha: String?)

    /** Runtime container names exclusively associated with this service across all environments. */
    fun runtimeContainersForService(serviceId: UUID): List<String> =
        DeploymentRuntimeQueries.runtimeContainersForService(serviceId)

    fun runtimeUsedByAnotherActiveDeployment(id: UUID, containerName: String): Boolean =
        DeploymentRuntimeQueries.runtimeUsedByAnotherActiveDeployment(id, containerName)

    fun deploymentHasReferences(id: UUID): Boolean = DeploymentRuntimeQueries.deploymentHasReferences(id)

    fun cutoverRecovery(id: UUID): CutoverRecoveryRecord? = DeploymentRuntimeQueries.cutoverRecovery(id)

    fun pendingCutovers(): List<Pair<UUID, CutoverRecoveryRecord>> = DeploymentRuntimeQueries.pendingCutovers()

    fun candidateContainerName(id: UUID): String? = DeploymentRuntimeQueries.candidateContainerName(id)

    fun candidateRuntime(id: UUID): CandidateRuntime? = DeploymentRuntimeQueries.candidateRuntime(id)

    fun activeRuntime(serviceId: UUID, environment: String): ActiveRuntime? =
        DeploymentRuntimeQueries.activeRuntime(serviceId, environment)

    fun deploymentHistory(projectId: UUID, environment: String, serviceId: UUID? = null): List<DeploymentHistoryEntry> =
        DeploymentRuntimeQueries.deploymentHistory(projectId, environment, serviceId)

    fun deploymentHistoryPage(limit: Int, offset: Int): Pair<List<Pair<String, DeploymentHistoryEntry>>, Long> =
        DeploymentRuntimeQueries.deploymentHistoryPage(limit, offset)

    fun activeDeploymentSummary(projectId: UUID, environment: String): ActiveDeploymentSummary? =
        DeploymentRuntimeQueries.activeDeploymentSummary(projectId, environment)

    fun activeDeploymentSummaryForService(serviceId: UUID, environment: String): ActiveDeploymentSummary? =
        DeploymentRuntimeQueries.activeDeploymentSummaryForService(serviceId, environment)

    fun latestDeploymentState(projectId: UUID, environment: String): Pair<UUID, String>? =
        DeploymentRuntimeQueries.latestDeploymentState(projectId, environment)

    fun latestDeploymentStateForService(serviceId: UUID, environment: String): Pair<UUID, String>? =
        DeploymentRuntimeQueries.latestDeploymentStateForService(serviceId, environment)

    fun activeDeploymentRuntime(serviceId: UUID, environment: String): ActiveDeploymentRuntime? =
        DeploymentRuntimeQueries.activeDeploymentRuntime(serviceId, environment)

    fun gatewayDeploymentRuntime(serviceId: UUID, environment: String): ActiveDeploymentRuntime? =
        DeploymentRuntimeQueries.gatewayDeploymentRuntime(serviceId, environment)

    fun rollbackTargetId(id: UUID): UUID? = DeploymentRuntimeQueries.rollbackTargetId(id)

    fun rollbackArtifact(id: UUID): RollbackArtifact? = DeploymentRuntimeQueries.rollbackArtifact(id)

    /**
     * Permanently removes a terminal deployment and its private execution/job
     * snapshots. Other history links to this deployment are cleared first.
     * The API must clear a terminal runtime pointer only after confirming or
     * removing its Docker container.
     */
    fun deleteDeployment(id: UUID): DeleteDeploymentResult = transaction {
        val deployment = Deployments.selectAll().where { Deployments.id eq id }.singleOrNull()
            ?: return@transaction DeleteDeploymentResult.NOT_FOUND
        val status = deployment[Deployments.status]
        if (status == DeploymentStatus.ACTIVE) return@transaction DeleteDeploymentResult.ACTIVE
        if (status !in setOf(DeploymentStatus.FAILED, DeploymentStatus.CANCELLED, DeploymentStatus.SUPERSEDED, DeploymentStatus.ROLLED_BACK)) {
            return@transaction DeleteDeploymentResult.NOT_TERMINAL
        }
        val runtimeName = deployment[Deployments.runtimeContainerName]
        if (runtimeName != null && Deployments.selectAll().where {
                (Deployments.id neq id) and (Deployments.runtimeContainerName eq runtimeName) and
                    (Deployments.status eq DeploymentStatus.ACTIVE)
            }.count() > 0
        ) return@transaction DeleteDeploymentResult.RUNTIME_IN_USE
        if (runtimeName != null) {
            return@transaction DeleteDeploymentResult.RUNTIME_ATTACHED
        }
        val executionId = deployment[Deployments.executionId]
        Deployments.update({ Deployments.replacesDeploymentId eq id }) {
            it[replacesDeploymentId] = null
            it[updatedAt] = LocalDateTime.now()
        }
        Deployments.update({ Deployments.rolledBackToDeploymentId eq id }) {
            it[rolledBackToDeploymentId] = null
            it[updatedAt] = LocalDateTime.now()
        }
        Deployments.deleteWhere { Deployments.id eq id }
        com.gatekeeper.db.tables.DeploymentExecutions.deleteWhere {
            com.gatekeeper.db.tables.DeploymentExecutions.id eq executionId
        }
        com.gatekeeper.db.tables.DeploymentJobs.deleteWhere {
            com.gatekeeper.db.tables.DeploymentJobs.id eq id
        }
        DeleteDeploymentResult.DELETED
    }

    /** Marks an active record failed only after Docker inventory confirmed the runtime is not running. */
    fun markActiveRuntimeUnavailable(id: UUID, observedContainerName: String?, reason: String): Boolean = transaction {
        val row = Deployments.selectAll().where { Deployments.id eq id }.singleOrNull()
            ?: return@transaction false
        if (row[Deployments.status] != DeploymentStatus.ACTIVE ||
            row[Deployments.runtimeContainerName] != observedContainerName
        ) return@transaction false
        val now = LocalDateTime.now()
        val updated = Deployments.update({
            (Deployments.id eq id) and (Deployments.status eq DeploymentStatus.ACTIVE)
        }) {
            it[status] = DeploymentStatus.FAILED
            it[failedAt] = now
            it[failureReason] = reason
            it[updatedAt] = now
        }
        if (updated != 1) return@transaction false
        com.gatekeeper.db.tables.DeploymentExecutions.update({
            com.gatekeeper.db.tables.DeploymentExecutions.id eq row[Deployments.executionId]
        }) {
            it[com.gatekeeper.db.tables.DeploymentExecutions.status] = "failed"
            it[com.gatekeeper.db.tables.DeploymentExecutions.currentStep] = "failed"
            it[com.gatekeeper.db.tables.DeploymentExecutions.errorMessage] = reason
            it[com.gatekeeper.db.tables.DeploymentExecutions.completedAt] = now
            it[com.gatekeeper.db.tables.DeploymentExecutions.updatedAt] = now
        }
        AuditLog.insert {
            it[AuditLog.projectId] = row[Deployments.projectId]
            it[AuditLog.action] = "deployment_runtime_missing"
            it[AuditLog.actor] = "deployment-reconciler"
            it[AuditLog.reason] = "deployment=$id container=${observedContainerName ?: "missing"} reason=$reason"
        }
        true
    }

    /** Clears a terminal record's runtime pointer after the worker/API has removed or confirmed absence of its container. */
    fun clearTerminalRuntimeForDeletion(id: UUID, expectedContainerName: String): Boolean = transaction {
        val row = Deployments.selectAll().where { Deployments.id eq id }.singleOrNull()
            ?: return@transaction false
        val status = row[Deployments.status]
        if (status !in setOf(DeploymentStatus.FAILED, DeploymentStatus.CANCELLED, DeploymentStatus.SUPERSEDED, DeploymentStatus.ROLLED_BACK) ||
            row[Deployments.runtimeContainerName] != expectedContainerName || row[Deployments.cutoverState] == "repair_required"
        ) return@transaction false
        val activeUse = Deployments.selectAll().where {
            (Deployments.id neq id) and
                (Deployments.runtimeContainerName eq expectedContainerName) and
                (Deployments.status eq DeploymentStatus.ACTIVE)
        }.count() > 0
        if (activeUse) return@transaction false
        Deployments.update({
            (Deployments.id eq id) and (Deployments.status eq status) and
                (Deployments.runtimeContainerName eq expectedContainerName)
        }) {
            it[Deployments.runtimeContainerName] = null
            it[Deployments.runtimeHostPort] = null
            it[Deployments.runtimePortsJson] = "{}"
            it[Deployments.runtimePortHostIpsJson] = "{}"
            it[Deployments.runtimeNetworksJson] = "[]"
            it[updatedAt] = LocalDateTime.now()
        } == 1
    }

    fun createQueued(
        id: UUID,
        projectId: UUID,
        serviceId: UUID,
        configurationId: UUID,
        executionId: UUID,
        triggerSource: String,
        environment: String = "production",
        rolledBackToDeploymentId: UUID? = null,
        credentialSetId: UUID? = null,
        credentialSetVersion: Int? = null,
        secretSetId: UUID? = null,
        secretSetVersion: Int? = null
    ) = transaction {
        deploymentBlockReason(serviceId, environment)?.let { error(it) }
        val now = LocalDateTime.now()
        Deployments.insert {
            it[Deployments.id] = id
            it[Deployments.projectId] = projectId
            it[Deployments.serviceId] = serviceId
            it[Deployments.environment] = environment
            it[Deployments.configurationId] = configurationId
            it[Deployments.executionId] = executionId
            it[Deployments.credentialSetId] = credentialSetId
            it[Deployments.credentialSetVersion] = credentialSetVersion
            it[Deployments.secretSetId] = secretSetId
            it[Deployments.secretSetVersion] = secretSetVersion
            it[status] = DeploymentStatus.QUEUED
            it[Deployments.triggerSource] = triggerSource
            it[Deployments.rolledBackToDeploymentId] = rolledBackToDeploymentId
            it[queuedAt] = now
            it[createdAt] = now
            it[updatedAt] = now
        }
    }

    fun deploymentBlockReason(serviceId: UUID, environment: String = "production"): String? = transaction {
        if (Deployments.selectAll().where {
                (Deployments.serviceId eq serviceId) and
                    (Deployments.environment eq environment) and
                    (Deployments.cutoverState eq "repair_required")
            }.count() > 0) {
            return@transaction "Service is in repair-required state; repair its nginx route before queuing another deployment"
        }
        null
    }

    fun clearRepairRequired(serviceId: UUID, environment: String = "production"): Int = transaction {
        Deployments.update({
            (Deployments.serviceId eq serviceId) and
                (Deployments.environment eq environment) and
                (Deployments.cutoverState eq "repair_required")
        }) {
            it[Deployments.cutoverState] = "restored"
            it[Deployments.cutoverError] = null
            it[Deployments.updatedAt] = LocalDateTime.now()
        }
    }

    /** Persist an already-running Docker runtime as an active deployment without asking the worker to recreate it. */
    fun recordAdoptedRuntime(
        id: UUID,
        projectId: UUID,
        serviceId: UUID,
        configurationId: UUID,
        executionId: UUID,
        environment: String,
        triggerSource: String,
        containerName: String,
        hostPort: Int,
        containerPort: Int,
        portMappings: Map<Int, Int>,
        imageDigest: String?,
        immutableImageReference: String?,
        portHostIps: Map<Int, String>,
        networks: List<String>,
        runtimeOptions: com.gatekeeper.docker.ContainerRuntimeOptions,
        secretSetId: UUID?,
        secretSetVersion: Int?
    ): Boolean = transaction {
        val now = LocalDateTime.now()
        Deployments.insert {
            it[Deployments.id] = id
            it[Deployments.projectId] = projectId
            it[Deployments.serviceId] = serviceId
            it[Deployments.environment] = environment
            it[Deployments.configurationId] = configurationId
            it[Deployments.executionId] = executionId
            it[Deployments.secretSetId] = secretSetId
            it[Deployments.secretSetVersion] = secretSetVersion
            it[status] = DeploymentStatus.READY
            it[Deployments.runtimeContainerName] = containerName
            it[Deployments.runtimeHostPort] = hostPort
            it[Deployments.runtimePortsJson] = Json.encodeToString(portMappings.mapKeys { entry -> entry.key.toString() })
            it[Deployments.runtimePortHostIpsJson] = Json.encodeToString(portHostIps.mapKeys { entry -> entry.key.toString() })
            it[Deployments.runtimeImageReference] = immutableImageReference ?: imageDigest
            it[Deployments.runtimeNetworksJson] = Json.encodeToString(networks.distinct())
            it[Deployments.runtimeOptionsJson] = Json.encodeToString(runtimeOptions)
            it[Deployments.triggerSource] = triggerSource
            it[healthCheckingAt] = now
            it[readyAt] = now
            it[createdAt] = now
            it[updatedAt] = now
        }
        com.gatekeeper.db.tables.DeploymentExecutions.update({ com.gatekeeper.db.tables.DeploymentExecutions.id eq executionId }) {
            it[com.gatekeeper.db.tables.DeploymentExecutions.imageDigest] = imageDigest
            it[com.gatekeeper.db.tables.DeploymentExecutions.status] = "succeeded"
            it[com.gatekeeper.db.tables.DeploymentExecutions.currentStep] = "readiness_succeeded"
            it[com.gatekeeper.db.tables.DeploymentExecutions.completedAt] = now
            it[com.gatekeeper.db.tables.DeploymentExecutions.updatedAt] = now
        }
        true
    }

    fun recordCandidateRuntime(
        id: UUID,
        containerName: String,
        hostPort: Int?,
        containerPort: Int?,
        portMappings: Map<Int, Int> = emptyMap(),
        imageReference: String? = null,
        networks: List<String> = emptyList(),
        portHostIps: Map<Int, String> = emptyMap()
    ): Boolean = transaction {
        require(containerName.isNotBlank()) { "Candidate container name must not be blank" }
        require(hostPort == null || hostPort in 1..65535) { "Candidate host port must be between 1 and 65535" }
        require(containerPort == null || containerPort in 1..65535) { "Candidate container port must be between 1 and 65535" }
        require(portMappings.all { (mappedContainerPort, mappedHostPort) -> mappedContainerPort in 1..65535 && mappedHostPort in 1..65535 }) {
            "Candidate port mapping is invalid"
        }
        val deployment = Deployments.selectAll().where {
            (Deployments.id eq id) and (Deployments.status eq DeploymentStatus.HEALTH_CHECKING)
        }.singleOrNull() ?: return@transaction false
        val updated = Deployments.update({ (Deployments.id eq id) and (Deployments.status eq DeploymentStatus.HEALTH_CHECKING) }) {
            it[Deployments.runtimeContainerName] = containerName
            it[Deployments.runtimeHostPort] = hostPort
            it[Deployments.runtimePortsJson] = Json.encodeToString(portMappings.mapKeys { entry -> entry.key.toString() })
            it[Deployments.runtimePortHostIpsJson] = Json.encodeToString(portHostIps.mapKeys { entry -> entry.key.toString() })
            it[Deployments.runtimeImageReference] = imageReference
            it[Deployments.runtimeNetworksJson] = Json.encodeToString(networks.distinct())
            it[updatedAt] = LocalDateTime.now()
        } == 1
        if (!updated) return@transaction false
        if (containerPort != null) {
            val executionId = deployment[Deployments.executionId]
            com.gatekeeper.db.tables.DeploymentExecutions.update({ com.gatekeeper.db.tables.DeploymentExecutions.id eq executionId }) {
                it[com.gatekeeper.db.tables.DeploymentExecutions.containerPort] = containerPort
            }
            val configurationId = deployment[Deployments.configurationId]
            com.gatekeeper.db.tables.DeploymentConfigurations.update({ com.gatekeeper.db.tables.DeploymentConfigurations.id eq configurationId }) {
                it[com.gatekeeper.db.tables.DeploymentConfigurations.containerPort] = containerPort
                it[com.gatekeeper.db.tables.DeploymentConfigurations.updatedAt] = LocalDateTime.now()
            }
            com.gatekeeper.db.tables.DeploymentJobs.update({ com.gatekeeper.db.tables.DeploymentJobs.id eq id }) {
                it[com.gatekeeper.db.tables.DeploymentJobs.containerPort] = containerPort
            }
        }
        true
    }

    fun recordRuntimeImageReference(id: UUID, imageReference: String): Boolean = transaction {
        require(imageReference.contains("@sha256:") || imageReference.startsWith("sha256:")) {
            "Runtime image reference must be immutable"
        }
        Deployments.update({ Deployments.id eq id }) {
            it[Deployments.runtimeImageReference] = imageReference
            it[updatedAt] = LocalDateTime.now()
        } == 1
    }

    fun recordRuntimeNetworkAttachments(id: UUID, networks: List<String>): Boolean = transaction {
        Deployments.update({ Deployments.id eq id }) {
            it[Deployments.runtimeNetworksJson] = Json.encodeToString(networks.distinct())
            it[updatedAt] = LocalDateTime.now()
        } == 1
    }

    fun recordRuntimeRestorationSnapshot(
        id: UUID,
        imageReference: String,
        ports: Map<Int, Int>,
        portHostIps: Map<Int, String>,
        networks: List<String>,
        runtimeOptions: com.gatekeeper.docker.ContainerRuntimeOptions
    ): Boolean = transaction {
        require(imageReference.contains("@sha256:") || imageReference.startsWith("sha256:")) {
            "Runtime image reference must be immutable"
        }
        Deployments.update({ Deployments.id eq id }) {
            it[Deployments.runtimeImageReference] = imageReference
            it[Deployments.runtimePortsJson] = Json.encodeToString(ports.mapKeys { entry -> entry.key.toString() })
            it[Deployments.runtimePortHostIpsJson] = Json.encodeToString(portHostIps.mapKeys { entry -> entry.key.toString() })
            it[Deployments.runtimeNetworksJson] = Json.encodeToString(networks.distinct())
            it[Deployments.runtimeOptionsJson] = Json.encodeToString(runtimeOptions)
            it[updatedAt] = LocalDateTime.now()
        } == 1
    }

    fun prepareRuntimeCutover(
        id: UUID,
        previousId: UUID?,
        previousNginxConfig: String?,
        cutoverFiles: DurableCutoverFiles? = null
    ): Boolean = transaction {
        val savedNginxState = cutoverFiles?.copy(previousSiteConfig = previousNginxConfig)?.let { Json.encodeToString(it) }
            ?: previousNginxConfig
        Deployments.update({ Deployments.id eq id }) {
            it[Deployments.replacesDeploymentId] = previousId
            it[Deployments.cutoverPreviousNginxConfig] = savedNginxState
            it[Deployments.cutoverState] = "prepared"
            it[Deployments.cutoverError] = null
            it[updatedAt] = LocalDateTime.now()
        } == 1
    }

    fun updateCutoverState(id: UUID, state: String, error: String? = null): Boolean = transaction {
        require(state in setOf("not_started", "prepared", "route_switched", "draining", "retiring_previous", "previous_retired", "restoring", "runtime_restored", "restore_failed", "restored", "repair_required", "activated"))
        Deployments.update({ Deployments.id eq id }) {
            it[Deployments.cutoverState] = state
            it[Deployments.cutoverError] = error
            it[updatedAt] = LocalDateTime.now()
        } == 1
    }

    fun recordCredentialReference(id: UUID, credentialId: UUID, version: Int): Boolean = transaction {
        require(version > 0) { "Credential version must be positive" }
        Deployments.update({
            (Deployments.id eq id) and (Deployments.status inList listOf(
                DeploymentStatus.QUEUED, DeploymentStatus.BUILDING, DeploymentStatus.STARTING, DeploymentStatus.HEALTH_CHECKING
            ))
        }) {
            it[Deployments.credentialSetId] = credentialId
            it[Deployments.credentialSetVersion] = version
            it[updatedAt] = LocalDateTime.now()
        } == 1
    }

    fun clearCandidateRuntime(id: UUID): Boolean = transaction {
        Deployments.update({ (Deployments.id eq id) and (Deployments.status inList listOf(DeploymentStatus.QUEUED, DeploymentStatus.BUILDING, DeploymentStatus.STARTING)) }) {
            it[Deployments.runtimeContainerName] = null
            it[Deployments.runtimeHostPort] = null
            it[Deployments.runtimePortsJson] = "{}"
            it[updatedAt] = LocalDateTime.now()
        } == 1
    }

    fun clearCandidateRuntimeAfterCutoverRecovery(id: UUID): Boolean = transaction {
        Deployments.update({
            (Deployments.id eq id) and
                    (Deployments.status inList listOf(DeploymentStatus.READY, DeploymentStatus.FAILED))
        }) {
            it[Deployments.runtimeContainerName] = null
            it[Deployments.runtimeHostPort] = null
            it[Deployments.runtimePortsJson] = "{}"
            it[Deployments.runtimePortHostIpsJson] = "{}"
            it[Deployments.runtimeNetworksJson] = "[]"
            it[updatedAt] = LocalDateTime.now()
        } == 1
    }

    /** Promote only after the external gateway has accepted the candidate and old runtime cleanup succeeded. */
    fun activateAfterCutover(id: UUID, replacesDeploymentId: UUID?): Boolean = transaction {
        val row = Deployments.selectAll().where { Deployments.id eq id }.singleOrNull() ?: return@transaction false
        val currentStatus = row[Deployments.status]
        check(currentStatus.canTransition(DeploymentStatus.ACTIVE)) {
            "Deployment $id is not ready for activation"
        }
        val projectId = row[Deployments.projectId] ?: error("Deployment has no project_id")
        val serviceId = row[Deployments.serviceId] ?: error("Deployment has no service_id")
        val environment = row[Deployments.environment]
        val activeRows = Deployments.selectAll().where {
            (Deployments.serviceId eq serviceId) and (Deployments.environment eq environment) and (Deployments.status eq DeploymentStatus.ACTIVE)
        }.toList()
        check(activeRows.size <= 1) { "Multiple active deployments found for $serviceId/$environment" }
        val previousId = activeRows.singleOrNull()?.get(Deployments.id)
        if (replacesDeploymentId != null) check(previousId == replacesDeploymentId) { "Active deployment changed during cutover" }
        val now = LocalDateTime.now()
        previousId?.let { oldId ->
            val updated = Deployments.update({ (Deployments.id eq oldId) and (Deployments.status eq DeploymentStatus.ACTIVE) }) {
                it[status] = DeploymentStatus.SUPERSEDED
                it[supersededAt] = now
                it[updatedAt] = now
            }
            check(updated == 1) { "Unable to supersede previous deployment $oldId" }
        }
        val updated = Deployments.update({ (Deployments.id eq id) and (Deployments.status eq currentStatus) }) {
            it[status] = DeploymentStatus.ACTIVE
            it[activeAt] = now
            it[Deployments.replacesDeploymentId] = previousId
            it[Deployments.cutoverState] = "activated"
            it[Deployments.cutoverError] = null
            it[updatedAt] = now
        }
        check(updated == 1) { "Unable to activate deployment $id" }
        if (environment == "production") {
            AuditLog.insert {
                it[AuditLog.projectId] = projectId
                it[AuditLog.action] = "deployment_activated"
                it[AuditLog.actor] = "deployment-worker"
                it[AuditLog.reason] = "deployment=$id previous=${previousId ?: "none"}"
            }
        }
        true
    }

    /** Updates canonical deployment state through the centralized transition graph. */
    fun transition(
        id: UUID,
        target: DeploymentStatus,
        failureReason: String? = null,
        replacesDeploymentId: UUID? = null,
        rolledBackToDeploymentId: UUID? = null
    ): Boolean = transaction {
        val row = Deployments.selectAll().where { Deployments.id eq id }.singleOrNull() ?: return@transaction false
        val current = row[Deployments.status]
        if (current == target) return@transaction true
        require(current.canTransition(target)) {
            "Invalid deployment transition ${current.value} -> ${target.value} for $id"
        }
        val now = LocalDateTime.now()
        var effectiveReplacementId = replacesDeploymentId
        if (target == DeploymentStatus.ACTIVE) {
            val serviceId = row[Deployments.serviceId] ?: error("Deployment has no service_id")
            run {
                val environment = row[Deployments.environment]
                val prior = Deployments.selectAll().where {
                    (Deployments.serviceId eq serviceId) and
                        (Deployments.environment eq environment) and
                        (Deployments.status eq DeploymentStatus.ACTIVE)
                }.singleOrNull()
                if (prior != null) {
                    val priorId = prior[Deployments.id]
                    require(prior[Deployments.status].canTransition(DeploymentStatus.SUPERSEDED))
                    val superseded = Deployments.update({
                        (Deployments.id eq priorId) and (Deployments.status eq DeploymentStatus.ACTIVE)
                    }) {
                        it[status] = DeploymentStatus.SUPERSEDED
                        it[supersededAt] = now
                        it[updatedAt] = now
                    }
                    check(superseded == 1) { "Active deployment changed concurrently for service $serviceId/$environment" }
                    effectiveReplacementId = effectiveReplacementId ?: priorId
                }
            }
        }
        val changed = Deployments.update({ (Deployments.id eq id) and (Deployments.status eq current) }) {
            it[status] = target
            it[updatedAt] = now
            when (target) {
                DeploymentStatus.QUEUED -> it[queuedAt] = now
                DeploymentStatus.BUILDING -> it[buildingAt] = now
                DeploymentStatus.STARTING -> it[startingAt] = now
                DeploymentStatus.HEALTH_CHECKING -> it[healthCheckingAt] = now
                DeploymentStatus.READY -> it[readyAt] = now
                DeploymentStatus.ACTIVE -> {
                    it[activeAt] = now
                    effectiveReplacementId?.let { value -> it[Deployments.replacesDeploymentId] = value }
                }
                DeploymentStatus.SUPERSEDED -> it[supersededAt] = now
                DeploymentStatus.FAILED -> {
                    it[failedAt] = now
                    it[Deployments.failureReason] = failureReason
                }
                DeploymentStatus.CANCELLED -> it[cancelledAt] = now
                DeploymentStatus.ROLLED_BACK -> {
                    it[rolledBackAt] = now
                    rolledBackToDeploymentId?.let { value -> it[Deployments.rolledBackToDeploymentId] = value }
                }
            }
        }
        check(changed == 1) { "Deployment state changed concurrently for $id" }
        true
    }
}