package com.gatekeeper.deployment

import com.gatekeeper.db.tables.Deployments
import com.gatekeeper.db.tables.Projects
import com.gatekeeper.db.tables.Services
import java.time.LocalDateTime
import java.util.UUID
import kotlinx.serialization.json.Json
import org.jetbrains.exposed.sql.SqlExpressionBuilder.eq
import org.jetbrains.exposed.sql.SqlExpressionBuilder.neq
import org.jetbrains.exposed.sql.and
import org.jetbrains.exposed.sql.or
import org.jetbrains.exposed.sql.selectAll
import org.jetbrains.exposed.sql.transactions.transaction

internal object DeploymentRuntimeQueries {

    fun defaultServiceId(projectId: UUID): UUID = Services.selectAll().where {
        (Services.projectId eq projectId) and (Services.isDefault eq true)
    }.singleOrNull()?.get(Services.id) ?: error("Default service not found for project $projectId")

    fun runtimeContainersForService(serviceId: UUID): List<String> = transaction {
        val serviceNames = Deployments.selectAll().where { Deployments.serviceId eq serviceId }
            .mapNotNull { it[Deployments.runtimeContainerName] }
            .distinct()
        if (serviceNames.isEmpty()) return@transaction emptyList()

        val references = Deployments.selectAll().where { Deployments.runtimeContainerName inList serviceNames }
            .map { it[Deployments.serviceId] to it[Deployments.runtimeContainerName] }
        serviceNames.filter { name ->
            references.none { (ownerServiceId, referencedName) ->
                referencedName == name && ownerServiceId != serviceId
            }
        }
    }

    fun runtimeUsedByAnotherActiveDeployment(id: UUID, containerName: String): Boolean = transaction {
        Deployments.selectAll().where {
            (Deployments.id neq id) and
                (Deployments.runtimeContainerName eq containerName) and
                (Deployments.status eq DeploymentStatus.ACTIVE)
        }.count() > 0
    }

    fun deploymentHasReferences(id: UUID): Boolean = transaction {
        Deployments.selectAll().where {
            (Deployments.replacesDeploymentId eq id) or (Deployments.rolledBackToDeploymentId eq id)
        }.count() > 0
    }

    fun cutoverRecovery(id: UUID): DeploymentApplicationService.CutoverRecoveryRecord? = transaction {
        Deployments.selectAll().where { Deployments.id eq id }.singleOrNull()?.let {
            val raw = it[Deployments.cutoverPreviousNginxConfig]
            val files = raw?.let { value ->
                runCatching { Json.decodeFromString<DurableCutoverFiles>(value) }.getOrNull()
            }?.takeIf { snapshot -> snapshot.format == "deployment-upstream-v1" }
            DeploymentApplicationService.CutoverRecoveryRecord(
                it[Deployments.cutoverState],
                files?.previousSiteConfig ?: raw,
                it[Deployments.replacesDeploymentId],
                it[Deployments.serviceId],
                it[Deployments.environment],
                files
            )
        }
    }

    fun pendingCutovers(): List<Pair<UUID, DeploymentApplicationService.CutoverRecoveryRecord>> = transaction {
        Deployments.selectAll().where {
            Deployments.cutoverState inList listOf(
                "prepared", "route_switched", "draining", "retiring_previous", "previous_retired", "repair_required"
            )
        }.mapNotNull { row ->
            val raw = row[Deployments.cutoverPreviousNginxConfig]
            val files = raw?.let { value ->
                runCatching { Json.decodeFromString<DurableCutoverFiles>(value) }.getOrNull()
            }?.takeIf { snapshot -> snapshot.format == "deployment-upstream-v1" }
                ?: return@mapNotNull null
            row[Deployments.id] to DeploymentApplicationService.CutoverRecoveryRecord(
                row[Deployments.cutoverState],
                files.previousSiteConfig,
                row[Deployments.replacesDeploymentId],
                row[Deployments.serviceId],
                row[Deployments.environment],
                files
            )
        }
    }

    fun candidateContainerName(id: UUID): String? = transaction {
        Deployments.selectAll().where { Deployments.id eq id }.singleOrNull()?.get(Deployments.runtimeContainerName)
    }

    fun candidateRuntime(id: UUID): DeploymentApplicationService.CandidateRuntime? = transaction {
        val deployment = Deployments.selectAll().where { Deployments.id eq id }.singleOrNull() ?: return@transaction null
        val projectId = deployment[Deployments.projectId] ?: error("Deployment has no project_id")
        val slug = Projects.selectAll().where { Projects.id eq projectId }.singleOrNull()?.get(Projects.slug)
        val ports = runCatching {
            Json.decodeFromString<Map<String, Int>>(deployment[Deployments.runtimePortsJson]).mapKeys { it.key.toInt() }
        }.getOrDefault(emptyMap())
        DeploymentApplicationService.CandidateRuntime(
            projectId,
            slug,
            deployment[Deployments.runtimeContainerName],
            deployment[Deployments.runtimeHostPort],
            ports,
            deployment[Deployments.status]
        )
    }

    fun activeRuntime(serviceId: UUID, environment: String): DeploymentApplicationService.ActiveRuntime? = transaction {
        Deployments.selectAll().where {
            (Deployments.serviceId eq serviceId) and (Deployments.environment eq environment) and
                (Deployments.status eq DeploymentStatus.ACTIVE)
        }.singleOrNull()?.let { row ->
            val execution = com.gatekeeper.db.tables.DeploymentExecutions.selectAll()
                .where { com.gatekeeper.db.tables.DeploymentExecutions.id eq row[Deployments.executionId] }.singleOrNull()
            val image = row[Deployments.runtimeImageReference]
                ?: execution?.get(com.gatekeeper.db.tables.DeploymentExecutions.imageDigest)
            val env = execution?.let {
                Json.decodeFromString<Map<String, String>>(it[com.gatekeeper.db.tables.DeploymentExecutions.envJson])
            }.orEmpty()
            val volumes = execution?.let {
                Json.decodeFromString<List<com.gatekeeper.docker.VolumeMount>>(
                    it[com.gatekeeper.db.tables.DeploymentExecutions.volumesJson]
                )
            }.orEmpty()
            val ports = runCatching {
                Json.decodeFromString<Map<String, Int>>(row[Deployments.runtimePortsJson]).mapKeys { it.key.toInt() }
            }.getOrDefault(emptyMap())
            val portHostIps = runCatching {
                Json.decodeFromString<Map<String, String>>(row[Deployments.runtimePortHostIpsJson]).mapKeys { it.key.toInt() }
            }.getOrDefault(emptyMap())
            val networks = runCatching {
                Json.decodeFromString<List<String>>(row[Deployments.runtimeNetworksJson])
            }.getOrDefault(emptyList()).ifEmpty {
                listOfNotNull(execution?.get(com.gatekeeper.db.tables.DeploymentExecutions.network))
            }
            val runtimeOptions = runCatching {
                Json.decodeFromString<com.gatekeeper.docker.ContainerRuntimeOptions>(row[Deployments.runtimeOptionsJson])
            }.getOrDefault(com.gatekeeper.docker.ContainerRuntimeOptions())
            DeploymentApplicationService.ActiveRuntime(
                row[Deployments.id],
                row[Deployments.executionId],
                row[Deployments.runtimeContainerName],
                row[Deployments.runtimeHostPort],
                image,
                execution?.get(com.gatekeeper.db.tables.DeploymentExecutions.hostPort),
                execution?.get(com.gatekeeper.db.tables.DeploymentExecutions.containerPort),
                execution?.get(com.gatekeeper.db.tables.DeploymentExecutions.network) ?: "bridge",
                execution?.get(com.gatekeeper.db.tables.DeploymentExecutions.restartPolicy) ?: "unless-stopped",
                env,
                emptyMap(),
                volumes,
                ports,
                portHostIps,
                networks,
                runtimeOptions,
                row[Deployments.triggerSource]
            )
        }
    }

    fun deploymentHistory(projectId: UUID, environment: String, serviceId: UUID? = null): List<DeploymentApplicationService.DeploymentHistoryEntry> =
        transaction {
            val deployments = Deployments.selectAll().where {
                (Deployments.projectId eq projectId) and (Deployments.environment eq environment)
            }.toList().filter { serviceId == null || it[Deployments.serviceId] == serviceId }
                .sortedByDescending { it[Deployments.createdAt] }
            val latestDeploymentByService = deployments.groupBy { it[Deployments.serviceId] }
                .mapValues { (_, rows) -> rows.first()[Deployments.id] }
            deployments.mapNotNull { deployment ->
                val execution = com.gatekeeper.db.tables.DeploymentExecutions.selectAll()
                    .where { com.gatekeeper.db.tables.DeploymentExecutions.id eq deployment[Deployments.executionId] }
                    .singleOrNull() ?: return@mapNotNull null
                val status = deployment[Deployments.status]
                val currentStep = execution[com.gatekeeper.db.tables.DeploymentExecutions.currentStep]
                val canCancel = status in setOf(
                    DeploymentStatus.QUEUED,
                    DeploymentStatus.BUILDING,
                    DeploymentStatus.STARTING,
                    DeploymentStatus.HEALTH_CHECKING
                ) && currentStep !in setOf("readiness_succeeded", "cutover_in_progress")
                val healthResult = when {
                    currentStep == "readiness_succeeded" || currentStep == "cutover_in_progress" ||
                        status == DeploymentStatus.ACTIVE || status == DeploymentStatus.SUPERSEDED ||
                        status == DeploymentStatus.ROLLED_BACK ||
                        status == DeploymentStatus.FAILED && deployment[Deployments.cutoverState] == "repair_required" -> "passed"
                    status == DeploymentStatus.FAILED && currentStep == "health_checking" -> "failed"
                    status == DeploymentStatus.HEALTH_CHECKING -> "running"
                    status == DeploymentStatus.FAILED -> "not_passed"
                    else -> "not_run"
                }
                val targetId = deployment[Deployments.id]
                val canRollback = status == DeploymentStatus.SUPERSEDED && deployments.any {
                    it[Deployments.status] == DeploymentStatus.ACTIVE && it[Deployments.environment] == environment
                        && it[Deployments.serviceId] == deployment[Deployments.serviceId]
                }
                DeploymentApplicationService.DeploymentHistoryEntry(
                    targetId,
                    deployment[Deployments.projectId] ?: error("Deployment has no project_id"),
                    deployment[Deployments.environment],
                    status.value,
                    execution[com.gatekeeper.db.tables.DeploymentExecutions.commitSha],
                    execution[com.gatekeeper.db.tables.DeploymentExecutions.imageName],
                    execution[com.gatekeeper.db.tables.DeploymentExecutions.imageTag],
                    execution[com.gatekeeper.db.tables.DeploymentExecutions.imageDigest],
                    deployment[Deployments.triggerSource],
                    null,
                    deployment[Deployments.createdAt],
                    deployment[Deployments.activeAt],
                    deployment[Deployments.failureReason],
                    healthResult,
                    deployment[Deployments.credentialSetId],
                    deployment[Deployments.credentialSetVersion],
                    deployment[Deployments.secretSetId]
                        ?: execution[com.gatekeeper.db.tables.DeploymentExecutions.secretSetId],
                    deployment[Deployments.secretSetVersion]
                        ?: execution[com.gatekeeper.db.tables.DeploymentExecutions.secretSetVersion],
                    canRollback,
                    status == DeploymentStatus.ACTIVE ||
                        status == DeploymentStatus.FAILED &&
                        latestDeploymentByService[deployment[Deployments.serviceId]] == targetId,
                    canCancel,
                    deployment[Deployments.configurationId],
                    deployment[Deployments.cutoverState],
                    deployment[Deployments.cutoverError],
                    deployment[Deployments.runtimeContainerName],
                    deployment[Deployments.runtimeHostPort],
                    runCatching {
                        Json.decodeFromString<Map<String, Int>>(deployment[Deployments.runtimePortsJson])
                            .mapKeys { it.key.toInt() }
                    }.getOrDefault(emptyMap())
                )
            }
        }

    fun deploymentHistoryPage(limit: Int, offset: Int): Pair<List<Pair<String, DeploymentApplicationService.DeploymentHistoryEntry>>, Long> =
        transaction {
            val rows = Deployments.selectAll()
                .orderBy(Deployments.createdAt to org.jetbrains.exposed.sql.SortOrder.DESC)
            val total = rows.count()
            val latestDeploymentByService = Deployments.selectAll().toList()
                .groupBy { it[Deployments.serviceId] to it[Deployments.environment] }
                .mapValues { (_, serviceDeployments) ->
                    serviceDeployments.maxByOrNull { it[Deployments.createdAt] }?.get(Deployments.id)
                }
            val page = rows.limit(limit, offset.toLong()).mapNotNull { deployment ->
                val projectId = deployment[Deployments.projectId] ?: error("Deployment has no project_id")
                val project = Projects.selectAll().where { Projects.id eq projectId }.singleOrNull()
                    ?: return@mapNotNull null
                val execution = com.gatekeeper.db.tables.DeploymentExecutions.selectAll()
                    .where { com.gatekeeper.db.tables.DeploymentExecutions.id eq deployment[Deployments.executionId] }
                    .singleOrNull() ?: return@mapNotNull null
                val environment = deployment[Deployments.environment]
                val status = deployment[Deployments.status]
                val currentStep = execution[com.gatekeeper.db.tables.DeploymentExecutions.currentStep]
                val canCancel = status in setOf(
                    DeploymentStatus.QUEUED,
                    DeploymentStatus.BUILDING,
                    DeploymentStatus.STARTING,
                    DeploymentStatus.HEALTH_CHECKING
                ) && currentStep !in setOf("readiness_succeeded", "cutover_in_progress")
                val health = when {
                    currentStep == "readiness_succeeded" || currentStep == "cutover_in_progress" ||
                        status == DeploymentStatus.ACTIVE || status == DeploymentStatus.SUPERSEDED ||
                        status == DeploymentStatus.ROLLED_BACK -> "passed"
                    status == DeploymentStatus.FAILED && currentStep == "health_checking" -> "failed"
                    status == DeploymentStatus.HEALTH_CHECKING -> "running"
                    status == DeploymentStatus.FAILED -> "not_passed"
                    else -> "not_run"
                }
                val hasActive = Deployments.selectAll().where {
                    (Deployments.serviceId eq deployment[Deployments.serviceId]) and
                        (Deployments.environment eq environment) and (Deployments.status eq DeploymentStatus.ACTIVE)
                }.count() > 0
                val entry = DeploymentApplicationService.DeploymentHistoryEntry(
                    deployment[Deployments.id],
                    projectId,
                    environment,
                    status.value,
                    execution[com.gatekeeper.db.tables.DeploymentExecutions.commitSha],
                    execution[com.gatekeeper.db.tables.DeploymentExecutions.imageName],
                    execution[com.gatekeeper.db.tables.DeploymentExecutions.imageTag],
                    execution[com.gatekeeper.db.tables.DeploymentExecutions.imageDigest],
                    deployment[Deployments.triggerSource],
                    null,
                    deployment[Deployments.createdAt],
                    deployment[Deployments.activeAt],
                    deployment[Deployments.failureReason],
                    health,
                    deployment[Deployments.credentialSetId],
                    deployment[Deployments.credentialSetVersion],
                    deployment[Deployments.secretSetId]
                        ?: execution[com.gatekeeper.db.tables.DeploymentExecutions.secretSetId],
                    deployment[Deployments.secretSetVersion]
                        ?: execution[com.gatekeeper.db.tables.DeploymentExecutions.secretSetVersion],
                    status == DeploymentStatus.SUPERSEDED && hasActive,
                    status == DeploymentStatus.ACTIVE ||
                        status == DeploymentStatus.FAILED &&
                        latestDeploymentByService[deployment[Deployments.serviceId] to environment] ==
                        deployment[Deployments.id],
                    canCancel,
                    deployment[Deployments.configurationId],
                    deployment[Deployments.cutoverState],
                    deployment[Deployments.cutoverError],
                    deployment[Deployments.runtimeContainerName],
                    deployment[Deployments.runtimeHostPort],
                    runCatching {
                        Json.decodeFromString<Map<String, Int>>(deployment[Deployments.runtimePortsJson])
                            .mapKeys { it.key.toInt() }
                    }.getOrDefault(emptyMap())
                )
                project[Projects.slug] to entry
            }
            page to total
        }

    fun activeDeploymentSummaryForService(serviceId: UUID, environment: String): DeploymentApplicationService.ActiveDeploymentSummary? = transaction {
        val deployment = Deployments.selectAll().where {
            (Deployments.serviceId eq serviceId) and (Deployments.environment eq environment) and
                (Deployments.status eq DeploymentStatus.ACTIVE)
        }.singleOrNull() ?: return@transaction null
        val projectId = deployment[Deployments.projectId] ?: return@transaction null
        val execution = com.gatekeeper.db.tables.DeploymentExecutions.selectAll()
            .where { com.gatekeeper.db.tables.DeploymentExecutions.id eq deployment[Deployments.executionId] }
            .singleOrNull() ?: return@transaction null
        val runtimePorts = runCatching {
            Json.decodeFromString<Map<String, Int>>(deployment[Deployments.runtimePortsJson])
                .mapKeys { it.key.toInt() }
        }.getOrDefault(emptyMap())
        DeploymentApplicationService.ActiveDeploymentSummary(
            deployment[Deployments.id],
            projectId,
            deployment[Deployments.environment],
            deployment[Deployments.status].value,
            deployment[Deployments.triggerSource],
            deployment[Deployments.createdAt],
            deployment[Deployments.activeAt],
            deployment[Deployments.runtimeContainerName],
            deployment[Deployments.runtimeHostPort],
            runtimePorts,
            execution[com.gatekeeper.db.tables.DeploymentExecutions.imageName],
            execution[com.gatekeeper.db.tables.DeploymentExecutions.imageTag],
            execution[com.gatekeeper.db.tables.DeploymentExecutions.imageDigest],
            execution[com.gatekeeper.db.tables.DeploymentExecutions.commitSha],
            deployment[Deployments.credentialSetId],
            deployment[Deployments.credentialSetVersion],
            deployment[Deployments.secretSetId],
            deployment[Deployments.secretSetVersion]
        )
    }

    fun activeDeploymentSummary(projectId: UUID, environment: String): DeploymentApplicationService.ActiveDeploymentSummary? =
        activeDeploymentSummaryForService(defaultServiceId(projectId), environment)

    fun latestDeploymentStateForService(serviceId: UUID, environment: String): Pair<UUID, String>? = transaction {
        Deployments.selectAll().where {
            (Deployments.serviceId eq serviceId) and (Deployments.environment eq environment)
        }.maxByOrNull { it[Deployments.createdAt] }?.let { it[Deployments.id] to it[Deployments.status].value }
    }

    fun latestDeploymentState(projectId: UUID, environment: String): Pair<UUID, String>? =
        latestDeploymentStateForService(defaultServiceId(projectId), environment)

    fun activeDeploymentRuntime(serviceId: UUID, environment: String): DeploymentApplicationService.ActiveDeploymentRuntime? = transaction {
        val row = Deployments.selectAll().where {
            (Deployments.serviceId eq serviceId) and (Deployments.environment eq environment) and
                (Deployments.status eq DeploymentStatus.ACTIVE)
        }.singleOrNull() ?: return@transaction null
        val containerPort = com.gatekeeper.db.tables.DeploymentExecutions.selectAll()
            .where { com.gatekeeper.db.tables.DeploymentExecutions.id eq row[Deployments.executionId] }
            .singleOrNull()?.get(com.gatekeeper.db.tables.DeploymentExecutions.containerPort)
        val recordedPorts = runCatching {
            Json.decodeFromString<Map<String, Int>>(row[Deployments.runtimePortsJson])
                .mapKeys { it.key.toInt() }
        }.getOrDefault(emptyMap())
        val publishedPorts = PublishedPorts.normalize(recordedPorts, containerPort, row[Deployments.runtimeHostPort])
        DeploymentApplicationService.ActiveDeploymentRuntime(
            row[Deployments.id],
            row[Deployments.projectId] ?: error("Active deployment has no project_id"),
            row[Deployments.environment],
            row[Deployments.status],
            row[Deployments.runtimeContainerName],
            containerPort,
            publishedPorts,
            row[Deployments.serviceId] ?: error("Active deployment has no service_id")
        )
    }

    fun gatewayDeploymentRuntime(serviceId: UUID, environment: String): DeploymentApplicationService.ActiveDeploymentRuntime? = transaction {
        val active = Deployments.selectAll().where {
            (Deployments.serviceId eq serviceId) and (Deployments.environment eq environment) and
                (Deployments.status eq DeploymentStatus.ACTIVE)
        }.singleOrNull()
        val row = active ?: Deployments.selectAll().where {
            (Deployments.serviceId eq serviceId) and (Deployments.environment eq environment) and
                (Deployments.status eq DeploymentStatus.READY)
        }.maxByOrNull { it[Deployments.createdAt] } ?: return@transaction null
        val execution = com.gatekeeper.db.tables.DeploymentExecutions.selectAll()
            .where { com.gatekeeper.db.tables.DeploymentExecutions.id eq row[Deployments.executionId] }
            .singleOrNull()
        val containerPort = execution?.get(com.gatekeeper.db.tables.DeploymentExecutions.containerPort)
        val recordedPorts = runCatching {
            Json.decodeFromString<Map<String, Int>>(row[Deployments.runtimePortsJson])
                .mapKeys { it.key.toInt() }
        }.getOrDefault(emptyMap())
        val publishedPorts = PublishedPorts.normalize(recordedPorts, containerPort, row[Deployments.runtimeHostPort])
        DeploymentApplicationService.ActiveDeploymentRuntime(
            row[Deployments.id],
            row[Deployments.projectId] ?: error("Gateway runtime has no project_id"),
            row[Deployments.environment],
            row[Deployments.status],
            row[Deployments.runtimeContainerName],
            containerPort,
            publishedPorts,
            row[Deployments.serviceId] ?: error("Gateway runtime has no service_id")
        )
    }

    fun rollbackTargetId(id: UUID): UUID? = transaction {
        Deployments.selectAll().where { Deployments.id eq id }.singleOrNull()?.get(Deployments.rolledBackToDeploymentId)
    }

    fun rollbackArtifact(id: UUID): DeploymentApplicationService.RollbackArtifact? = transaction {
        val deployment = Deployments.selectAll().where { Deployments.id eq id }.singleOrNull() ?: return@transaction null
        val targetId = deployment[Deployments.rolledBackToDeploymentId] ?: return@transaction null
        val target = Deployments.selectAll().where { Deployments.id eq targetId }.singleOrNull() ?: return@transaction null
        val execution = com.gatekeeper.db.tables.DeploymentExecutions.selectAll()
            .where { com.gatekeeper.db.tables.DeploymentExecutions.id eq target[Deployments.executionId] }.singleOrNull()
            ?: return@transaction null
        val registry = execution[com.gatekeeper.db.tables.DeploymentExecutions.registry].trim().trimEnd('/')
        val name = execution[com.gatekeeper.db.tables.DeploymentExecutions.imageName]
        val image = rollbackImageReference(
            registry,
            name,
            execution[com.gatekeeper.db.tables.DeploymentExecutions.imageDigest],
            execution[com.gatekeeper.db.tables.DeploymentExecutions.imageTag]
        )
        DeploymentApplicationService.RollbackArtifact(image, execution[com.gatekeeper.db.tables.DeploymentExecutions.commitSha])
    }
}

internal fun rollbackImageReference(registry: String, imageName: String, imageDigest: String?, imageTag: String): String {
    val registryPrefix = registry.trim().trimEnd('/').takeUnless { it.isBlank() || it == "docker.io" }
        ?.let { "$it/" }.orEmpty()
    val digest = imageDigest?.trim()?.takeIf(String::isNotBlank)
    val immutableReference = digest?.let { value ->
        if ('@' in value) value else "$registryPrefix$imageName@$value"
    }
    return immutableReference ?: "$registryPrefix$imageName:$imageTag"
}