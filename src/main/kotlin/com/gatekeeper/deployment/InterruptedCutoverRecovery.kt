package com.gatekeeper.deployment

import com.gatekeeper.docker.DockerGateway
import com.gatekeeper.feature.nginx.application.RecoverInterruptedCutoverUseCase
import com.gatekeeper.feature.nginx.model.InterruptedCutoverResult
import com.gatekeeper.feature.service.domain.repository.SiteRepository
import com.gatekeeper.plugins.DistributedLock
import org.slf4j.LoggerFactory

/** Repairs deployments left mid-cutover after a worker crash or restart. */
internal class InterruptedCutoverRecovery(
    private val docker: DockerGateway,
    private val siteRepository: SiteRepository,
    private val deploymentQueue: DeploymentQueue,
    private val recoverInterruptedCutoverUseCase: RecoverInterruptedCutoverUseCase,
    private val candidateSupport: DeploymentCandidateSupport,
) {
    private val logger = LoggerFactory.getLogger(InterruptedCutoverRecovery::class.java)

    fun recoverInterruptedCutovers() {
        val pending = DeploymentApplicationService.pendingCutovers()
        if (pending.isEmpty()) return
        val observedContainers = runCatching { docker.listContainers(all = true) }.getOrElse { error ->
            logger.warn("Skipping interrupted cutover recovery because Docker inventory is unavailable", error)
            return
        }
        for ((deploymentId, recovery) in pending) {
            val serviceId = recovery.serviceId ?: continue
            val lockKey = "deployment-service:$serviceId:${recovery.environment}"
            DistributedLock.tryWithLock(lockKey) {
                val site = siteRepository.findByServiceId(serviceId)
                val files = recovery.files
                val candidate = DeploymentApplicationService.candidateRuntime(deploymentId)
                if (site == null || files == null) {
                    val cleaned = candidateSupport.cleanupInterruptedCandidate(
                        deploymentId,
                        candidate?.name,
                        "missing recovery data or site"
                    )
                    if (site == null && cleaned) {
                        deploymentQueue.failInterruptedCutover(
                            deploymentId,
                            "Service site no longer exists; discarded the interrupted deployment candidate"
                        )
                        DeploymentApplicationService.updateCutoverState(
                            deploymentId,
                            "restored",
                            "Service site no longer exists; the interrupted candidate was discarded"
                        )
                    } else {
                        DeploymentApplicationService.updateCutoverState(
                            deploymentId,
                            "repair_required",
                            "Pending upstream recovery data or site is missing"
                        )
                    }
                    return@tryWithLock
                }
                val candidateRunning = candidate?.name?.let { name ->
                    observedContainers.firstOrNull { it.name.removePrefix("/") == name }
                        ?.state?.equals("running", ignoreCase = true) == true
                } == true
                val restoringFailedCutover = recovery.state == "repair_required"
                val result = recoverInterruptedCutoverUseCase.execute(
                    site, files, candidateRunning && !restoringFailedCutover
                )
                when (result) {
                    InterruptedCutoverResult.TARGET_RELOADED,
                    InterruptedCutoverResult.PREVIOUS_RESTORED -> {
                        if (restoringFailedCutover && result == InterruptedCutoverResult.PREVIOUS_RESTORED) {
                            val removed = candidateSupport.cleanupInterruptedCandidate(
                                deploymentId,
                                candidate?.name,
                                "repair-required cutover recovery"
                            )
                            if (removed) {
                                DeploymentApplicationService.updateCutoverState(
                                    deploymentId,
                                    "restored",
                                    "Previous gateway route restored and failed candidate removed"
                                )
                            }
                        } else if (result == InterruptedCutoverResult.PREVIOUS_RESTORED) {
                            val removed = candidateSupport.cleanupInterruptedCandidate(
                                deploymentId,
                                candidate?.name,
                                "interrupted cutover restored previous route"
                            )
                            if (removed) {
                                deploymentQueue.failInterruptedCutover(
                                    deploymentId,
                                    "Interrupted cutover restored the previous gateway route; discarded ready candidate to avoid stale port conflicts"
                                )
                                DeploymentApplicationService.updateCutoverState(
                                    deploymentId,
                                    "restored",
                                    "Previous gateway route restored and interrupted candidate removed"
                                )
                            }
                        } else if (candidateRunning) {
                            deploymentQueue.requeueInterruptedCutover(deploymentId)
                        } else {
                            deploymentQueue.failInterruptedCutover(
                                deploymentId, "Candidate runtime was not running during startup cutover recovery"
                            )
                        }
                    }

                    InterruptedCutoverResult.CONFLICT -> {
                        DeploymentApplicationService.updateCutoverState(
                            deploymentId,
                            "repair_required",
                            "Upstream include checksum matches neither saved cutover target nor previous content"
                        )
                    }
                }
            }
        }
    }
}