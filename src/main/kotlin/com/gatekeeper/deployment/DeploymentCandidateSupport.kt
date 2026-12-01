package com.gatekeeper.deployment

import com.gatekeeper.docker.DockerGateway
import com.gatekeeper.feature.audit.domain.repository.AuditRepository
import com.gatekeeper.feature.deployment.domain.repository.DeploymentJobRecord
import org.slf4j.LoggerFactory
import java.util.UUID

/** Candidate container cleanup and failure diagnostics outside the main worker loop. */
internal class DeploymentCandidateSupport(
    private val docker: DockerGateway,
    private val deploymentQueue: DeploymentQueue,
    private val auditRepository: AuditRepository,
) {
    private val logger = LoggerFactory.getLogger(DeploymentCandidateSupport::class.java)

    fun cleanupInterruptedCandidate(deploymentId: UUID, candidateName: String?, reason: String): Boolean {
        return candidateName.isNullOrBlank() || runCatching {
            val present = docker.listContainers(all = true).any { container ->
                container.name.removePrefix("/") == candidateName
            }
            !present || docker.removeContainerIfPresent(candidateName)
        }.onSuccess { cleaned ->
            if (cleaned) {
                DeploymentApplicationService.clearCandidateRuntimeAfterCutoverRecovery(deploymentId)
                auditRepository.write(
                    null,
                    "deployment_candidate_cleaned_up",
                    "deployment-worker",
                    "deployment=$deploymentId container=$candidateName reason=$reason"
                )
            }
        }.getOrElse { error ->
            logger.error("Could not remove interrupted deployment candidate {} during recovery", candidateName, error)
            false
        }
    }

    fun removeCandidatePreservingFailure(
        job: DeploymentJobRecord,
        existingDocker: DockerGateway?,
        containerId: String,
        failure: Throwable
    ) {
        var cleanupDocker = existingDocker
        try {
            if (cleanupDocker == null) cleanupDocker = docker
            // Docker deletes its log stream with the container. Snapshot the final
            // output into deployment diagnostics before removing a failed candidate.
            captureCandidateDiagnostics(job, cleanupDocker, containerId)
            cleanupDocker.removeContainerByIdIfPresent(containerId)
        } catch (cleanupFailure: Throwable) {
            if (cleanupFailure !== failure) failure.addSuppressed(cleanupFailure)
            logger.warn("Could not remove failed deployment candidate {}", containerId, cleanupFailure)
        }
    }

    fun captureCandidateDiagnostics(job: DeploymentJobRecord, docker: DockerGateway, containerId: String) {
        val runtime = runCatching { docker.containerDiagnostics(containerId) }
            .onFailure { logger.warn("Could not inspect failed deployment candidate {}", containerId, it) }
            .getOrNull()
        val tail = runCatching { docker.containerLogs(containerId, 100) }
            .onFailure { logger.warn("Could not capture final logs for failed deployment candidate {}", containerId, it) }
            .getOrNull()
        runCatching {
            deploymentQueue.update(
                job.id,
                requireNotNull(job.claimToken) { "Claim token missing for deployment ${job.id}" },
                log = buildString {
                    appendLine()
                    append(CandidateDiagnosticsFormatter.format(runtime))
                    appendLine("--- final candidate stdout/stderr (last 100 lines) ---")
                    appendLine(tail?.takeLast(12_000)?.takeIf(String::isNotBlank)
                        ?: "Docker returned no stdout/stderr output for this candidate")
                    appendLine("--- end candidate diagnostics ---")
                }
            )
        }.onFailure { logger.warn("Could not persist final diagnostics for failed deployment candidate {}", containerId, it) }
    }

    fun removeCandidateContainer(containerName: String): Boolean = runCatching {
        val exists = docker.listContainers(all = true).any { it.name.removePrefix("/") == containerName }
        if (!exists) true
        else docker.removeContainerIfPresent(containerName) ||
            docker.listContainers(all = true).none { it.name.removePrefix("/") == containerName }
    }.getOrDefault(false)
}