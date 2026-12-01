package com.gatekeeper.deployment

import com.gatekeeper.config.AppSettings
import com.gatekeeper.core.ports.CutoverProbe
import com.gatekeeper.core.ports.DeploymentLock
import com.gatekeeper.core.ports.HttpPortProbe
import com.gatekeeper.core.ports.PortProbe
import com.gatekeeper.docker.DockerGateway
import com.gatekeeper.feature.audit.domain.repository.AuditRepository
import com.gatekeeper.feature.deployment.domain.repository.DeploymentJobRecord
import com.gatekeeper.feature.deployment.domain.repository.DeploymentPortAllocationRepository
import com.gatekeeper.feature.deployment.domain.repository.ServiceDomainRepository
import com.gatekeeper.feature.nginx.application.ConvertSiteToDeploymentManagedUseCase
import com.gatekeeper.feature.nginx.application.InspectSiteConfigUseCase
import com.gatekeeper.feature.nginx.application.RecoverInterruptedCutoverUseCase
import com.gatekeeper.feature.nginx.application.SwitchDeploymentUpstreamUseCase
import com.gatekeeper.feature.nginx.domain.port.NginxSiteStorage
import com.gatekeeper.feature.service.domain.repository.SiteRepository
import kotlinx.coroutines.*
import org.slf4j.LoggerFactory
import java.time.LocalDateTime
import java.util.*
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.Duration.Companion.milliseconds

class DeploymentWorker(
    private val portAllocationRepository: DeploymentPortAllocationRepository,
    private val sourceFetcher: SourceFetcher,
    private val imageBuilder: ImageBuilder,
    private val auditRepository: AuditRepository,
    private val deploymentQueue: DeploymentQueue,
    private val deploymentLock: DeploymentLock,
    private val docker: DockerGateway,
    private val schedulerSettings: AppSettings.SchedulerSettings,
    private val workerSettings: AppSettings.DeploymentWorkerSettings,
    private val nginxSettings: AppSettings.NginxSettings,
    private val readinessPorts: PortProbe,
    private val readinessHttp: HttpPortProbe,
    private val cutoverProbe: CutoverProbe,
    private val siteRepository: SiteRepository,
    private val serviceDomains: ServiceDomainRepository,
    private val recoverInterruptedCutoverUseCase: RecoverInterruptedCutoverUseCase,
    private val nginx: NginxSiteStorage,
    private val switchDeploymentUpstreamUseCase: SwitchDeploymentUpstreamUseCase,
    private val inspectSiteConfigUseCase: InspectSiteConfigUseCase,
    private val convertSiteToDeploymentManagedUseCase: ConvertSiteToDeploymentManagedUseCase
) {
    private val logger = LoggerFactory.getLogger("com.gatekeeper.deployment.DeploymentWorker")
    private val slotLeadership = DeploymentWorkerSlotLeadership(workerSettings)
    private val started = AtomicBoolean(false)
    private val restartLoopDetector = CandidateRestartLoopDetector()
    private val readinessChecker = ReadinessChecker(readinessPorts, readinessHttp, restartLoopDetector)
    private val candidateSupport = DeploymentCandidateSupport(docker, deploymentQueue, auditRepository)
    private val previousRuntimeRestorer = DeploymentPreviousRuntimeRestorer(
        deploymentQueue, switchDeploymentUpstreamUseCase, nginx, siteRepository
    )
    private val cutoverExecutor = DeploymentCutoverExecutor(
        schedulerSettings,
        nginxSettings,
        cutoverProbe,
        siteRepository,
        serviceDomains,
        switchDeploymentUpstreamUseCase,
        inspectSiteConfigUseCase,
        convertSiteToDeploymentManagedUseCase,
        nginx,
        restartLoopDetector,
        previousRuntimeRestorer,
    )
    private val interruptedCutoverRecovery = InterruptedCutoverRecovery(
        docker, siteRepository, deploymentQueue, recoverInterruptedCutoverUseCase, candidateSupport
    )

    fun start(scope: CoroutineScope) {
        if (!started.compareAndSet(false, true)) return
        scope.launch(Dispatchers.IO) {
            var nextRecoveryAt = Long.MIN_VALUE
            var wasActive: Boolean? = null
            while (isActive) {
                val active = slotLeadership.isActive()
                if (active != wasActive) {
                    logger.info(
                        "Deployment worker {} for slot {}",
                        if (active) "enabled" else "paused",
                        workerSettings.slotName ?: "standalone"
                    )
                    wasActive = active
                }
                if (active) {
                    if (System.nanoTime() >= nextRecoveryAt) {
                        runCatching { interruptedCutoverRecovery.recoverInterruptedCutovers() }
                            .onFailure { logger.error("Interrupted deployment cutover recovery failed", it) }
                        runCatching { recoverStaleJobs() }
                            .onFailure { logger.error("Stale deployment recovery failed", it) }
                        nextRecoveryAt = System.nanoTime() + TimeUnit.MINUTES.toNanos(1)
                    }
                    runCatching { processNext() }.onFailure { logger.error("Deployment worker cycle failed", it) }
                }
                delay(1000.milliseconds)
            }
        }
    }

    private suspend fun processNext() {
        val job = deploymentQueue.claimNext() ?: return
        val claimToken = requireNotNull(job.claimToken) { "Claim token missing for deployment ${job.id}" }
        DeploymentJobRecovery.executeClaimed(
            RecoverableDeploymentJob(job.id, job.serviceId, job.environment, claimToken),
            withLock = { key, block -> deploymentLock.withLock(key, block) },
            ownsClaim = { deploymentQueue.ownsClaim(job.id, claimToken) },
            process = { runBlocking { processClaimedJob(job) } },
            release = { error ->
                deploymentQueue.releaseClaim(
                    job.id,
                    claimToken,
                    "Deployment worker attempt interrupted: ${error.message ?: error::class.simpleName}"
                )
            }
        )
    }

    private fun recoverStaleJobs() {
        val cutoff = LocalDateTime.now().minusMinutes(schedulerSettings.deploymentStaleMinutes)
        val staleJobs = deploymentQueue.staleRunningJobs(cutoff)
        DeploymentJobRecovery.recoverStale(
            staleJobs.map { RecoverableDeploymentJob(it.id, it.serviceId, it.environment, it.claimToken) },
            cutoff,
            LocalDateTime.now(),
            tryWithLock = { key, block -> deploymentLock.tryWithLock(key, block) },
            recover = { recoverable, staleBefore, recoveredAt ->
                val current = staleJobs.first { it.id == recoverable.id }
                deploymentQueue.recoverStale(
                    current,
                    staleBefore,
                    recoveredAt,
                    "Recovered abandoned deployment after ${schedulerSettings.deploymentStaleMinutes} minutes without progress"
                )
            }
        )
    }

    private val claimedJobProcessor = DeploymentClaimedJobProcessor(
        portAllocationRepository = portAllocationRepository,
        sourceFetcher = sourceFetcher,
        imageBuilder = imageBuilder,
        auditRepository = auditRepository,
        deploymentQueue = deploymentQueue,
        docker = docker,
        schedulerSettings = schedulerSettings,
        siteRepository = siteRepository,
        readinessChecker = readinessChecker,
        restartLoopDetector = restartLoopDetector,
        candidateSupport = candidateSupport,
        cutoverExecutor = cutoverExecutor,
    )

    private suspend fun processClaimedJob(claimedJob: DeploymentJobRecord) {
        claimedJobProcessor.process(claimedJob)
    }

    fun rollback(id: UUID): UUID? {
        return runCatching { deploymentQueue.createRollback(id) }
            .onFailure { logger.warn("Unable to queue rollback deployment for {}", id, it) }
            .getOrNull()
    }

    fun cancel(id: UUID): Boolean {
        val changed = deploymentQueue.cancel(id)
        if (changed) {
            DeploymentApplicationService.candidateContainerName(id)?.let { candidate ->
                runCatching {
                    docker.deleteContainer(candidate)
                }
                    .onFailure { logger.warn("Unable to remove cancelled candidate {}", candidate, it) }
            }
        }
        return changed
    }
}
