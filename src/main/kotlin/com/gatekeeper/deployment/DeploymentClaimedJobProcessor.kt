package com.gatekeeper.deployment

import com.gatekeeper.config.AppSettings
import com.gatekeeper.docker.CreateContainerRequest
import com.gatekeeper.docker.DockerGateway
import com.gatekeeper.feature.audit.domain.repository.AuditRepository
import com.gatekeeper.feature.deployment.domain.repository.DeploymentJobRecord
import com.gatekeeper.feature.deployment.domain.repository.DeploymentPortAllocationRepository
import com.gatekeeper.feature.service.domain.repository.SiteRepository
import com.gatekeeper.security.SecretValueCipher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.slf4j.LoggerFactory
import java.nio.file.Files
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlin.coroutines.cancellation.CancellationException

/** Runs one claimed deployment job: image prep, candidate container, readiness, cutover. */
internal class DeploymentClaimedJobProcessor(
    private val portAllocationRepository: DeploymentPortAllocationRepository,
    private val sourceFetcher: SourceFetcher,
    private val imageBuilder: ImageBuilder,
    private val auditRepository: AuditRepository,
    private val deploymentQueue: DeploymentQueue,
    private val docker: DockerGateway,
    private val schedulerSettings: AppSettings.SchedulerSettings,
    private val siteRepository: SiteRepository,
    private val readinessChecker: ReadinessChecker,
    private val restartLoopDetector: CandidateRestartLoopDetector,
    private val candidateSupport: DeploymentCandidateSupport,
    private val cutoverExecutor: DeploymentCutoverExecutor,
    private val candidateStabilityMillis: Long = 10_000L,
) {
    private val logger = LoggerFactory.getLogger(DeploymentClaimedJobProcessor::class.java)

    suspend fun process(claimedJob: DeploymentJobRecord) {
        var job = claimedJob
        val site = if (job.environment == "production") siteRepository.findByServiceId(job.serviceId) else null
        if (job.containerPort == null) {
            job = job.copy(
                containerPort = DeploymentSiteCutoverPolicy.primaryContainerPort(
                    null, site?.upstreamKind, site?.upstreamExplicitPort
                )
            )
        }
        DeploymentApplicationService.deploymentBlockReason(job.serviceId, job.environment)?.let { reason ->
            update(job, step = "failed", log = reason, status = "failed", error = reason)
            return
        }
        if (job.currentStep == "readiness_succeeded" || job.currentStep == "cutover_in_progress") {
            var routeRollback: (() -> Boolean)? = null
            try {
                performCutover(job) { rollback -> routeRollback = rollback }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                val routeRestored = routeRollback?.let { runCatching(it).getOrDefault(false) } ?: true
                if (!routeRestored) {
                    DeploymentApplicationService.updateCutoverState(
                        job.id,
                        "repair_required",
                        "Gateway restoration failed after cutover error"
                    )
                    logger.error(
                        "Deployment {} failed after gateway cutover; candidate retained because gateway restoration failed",
                        job.id
                    )
                    update(
                        job,
                        step = "failed",
                        log = "Cutover failed and the previous gateway route could not be restored; operator repair is required: ${error.message}",
                        status = "failed",
                        error = "Cutover failed and gateway route restoration requires operator repair: ${error.message}"
                    )
                } else {
                    val requeued = deploymentQueue.requeueReadyCutover(
                        job.id,
                        requireNotNull(job.claimToken),
                        error.message ?: "Cutover failed"
                    )
                    if (!requeued) logger.warn(
                        "Deployment {} cutover retry was not queued because its claim changed",
                        job.id
                    )
                }
                auditRepository.write(
                    null,
                    "deployment_cutover_failed",
                    "deployment-worker",
                    "job=${job.id} error=${error.message}"
                )
            }
            return
        }
        val workspace = withContext(Dispatchers.IO) {
            Files.createTempDirectory("gatekeeper-deployment-${job.id}-")
        }
        val deterministicCandidateName = deploymentContainerName(job.serviceName, job.environment, job.id)
        var candidateName: String? = null
        var candidateContainerId: String? = null
        var routeRollback: (() -> Boolean)? = null
        try {
            val recordedCandidateName = DeploymentApplicationService.candidateContainerName(job.id)
            CandidateRetryRecovery.prepareForRetry(
                deterministicName = deterministicCandidateName,
                recordedName = recordedCandidateName,
                containers = CandidateContainerBoundary { name -> docker.removeContainerIfPresent(name) },
                clearRecordedRuntime = { DeploymentApplicationService.clearCandidateRuntime(job.id) }
            )
            ensureNotCancelled(job.id, requireNotNull(job.claimToken))
            val rollbackArtifact = DeploymentApplicationService.rollbackArtifact(job.id)
            val commit: String?
            val image: String
            var imageBuiltLocally = false
            var prebuiltImageAvailableLocally = false
            if (rollbackArtifact != null) {
                commit = rollbackArtifact.commitSha
                image = rollbackArtifact.image
                update(job, "checking_image", "Checking for rollback image on the deployment host: $image", commitSha = commit)
                prebuiltImageAvailableLocally = docker.imageExists(image)
                if (prebuiltImageAvailableLocally) {
                    update(job, "image_ready", "Using rollback image already present on the deployment host")
                }
            } else if (job.repository.isNullOrBlank()) {
                commit = null
                image = registryImage(job.registry, job.imageName, job.imageTag)
                update(job, "checking_image", "Checking for image on the deployment host: $image")
                prebuiltImageAvailableLocally = docker.imageExists(image)
                if (prebuiltImageAvailableLocally) {
                    update(job, "image_ready", "Using image already present on the deployment host")
                }
            } else {
                val repository = job.repository
                update(job, "cloning", "Cloning $repository@${job.gitRef}")
                commit = sourceFetcher.fetch(
                    repository = repository,
                    gitRef = job.gitRef,
                    workspace = workspace,
                    resetWorkspace = {
                        workspace.toFile().deleteRecursively()
                        Files.createDirectories(workspace)
                    },
                    checkCancelled = { ensureNotCancelled(job.id, requireNotNull(job.claimToken)) },
                    onLog = { message ->
                        logger.info(message)
                        update(job, log = message)
                    },
                    onOutput = { line, token ->
                        update(job, log = SecretValueCipher.redact(line, listOf(token)))
                    }
                )
                update(job, "checked_out", "Repository checked out", commitSha = commit)
                image = registryImage(job.registry, job.imageName, job.imageTag)
            }
            val needsRegistry = rollbackArtifact != null && !prebuiltImageAvailableLocally ||
                job.repository.isNullOrBlank() && !prebuiltImageAvailableLocally ||
                rollbackArtifact == null && !job.repository.isNullOrBlank()
            if (needsRegistry) deploymentQueue.registryCredentialForDeployment(job.id)?.let { credential ->
                imageBuilder.authenticate(job.registry, credential.username, credential.password) {
                    ensureNotCancelled(job.id, requireNotNull(job.claimToken))
                }
                deploymentQueue.update(
                    job.id,
                    requireNotNull(job.claimToken),
                    "registry_authenticated",
                    "Authenticated to registry ${job.registry}"
                )
            }
            if (rollbackArtifact == null && !job.repository.isNullOrBlank()) {
                update(job, "building", "Building $image")
                imageBuilder.build(
                    image,
                    workspace,
                    { ensureNotCancelled(job.id, requireNotNull(job.claimToken)) }) { line ->
                    deploymentQueue.update(job.id, requireNotNull(job.claimToken), log = line)
                }
                imageBuiltLocally = true
                update(job, "pushing", "Pushing $image")
                imageBuilder.push(
                    image,
                    workspace,
                    { ensureNotCancelled(job.id, requireNotNull(job.claimToken)) }) { line ->
                    deploymentQueue.update(job.id, requireNotNull(job.claimToken), log = line)
                }
            }
            if (!imageBuiltLocally && !prebuiltImageAvailableLocally) {
                update(job, "pulling", "Pulling $image on the deployment host")
                imageBuilder.pull(
                    image,
                    workspace,
                    { ensureNotCancelled(job.id, requireNotNull(job.claimToken)) }) { line ->
                    deploymentQueue.update(job.id, requireNotNull(job.claimToken), log = line)
                }
            } else {
                update(job, "image_ready", "Using image built during this deployment")
            }
            update(job, "starting_container", "Starting application container")
            ensureNotCancelled(job.id, requireNotNull(job.claimToken))
            val digest = docker.imageDigest(image)
            val immutableImageReference = docker.immutableImageReference(image)
                ?: error("Docker could not determine an immutable image identity for deployment recovery")
            update(job, log = "Image digest: ${digest ?: "unavailable"}", imageDigest = digest)
            if (job.network != "bridge" && job.createNetworkIfMissing) docker.createNetworkIfMissing(job.network)
            candidateName = deterministicCandidateName
            restartLoopDetector.reset(candidateName)
            val imagePorts = docker.imageExposedTcpPorts(image)
            val managedSite =
                if (job.environment == "production") siteRepository.findByServiceId(job.serviceId) else null
            if (DeploymentSiteCutoverPolicy.hasDeploymentRoute(managedSite?.upstreamKind) && job.containerPort == null && imagePorts.size != 1) {
                error("Managed service must configure a primary container port when its image exposes zero or multiple TCP ports")
            }
            val dynamicContainerPorts = (imagePorts + listOfNotNull(job.containerPort)).toSet()
            update(
                job,
                log = if (imagePorts.isNotEmpty()) {
                    "Docker image declares TCP port(s): ${imagePorts.joinToString()}; configured primary port ${job.containerPort ?: "not set"} is preserved"
                } else if (job.containerPort != null) {
                    "Docker image declares no TCP ports; using saved container port ${job.containerPort} as a fallback"
                } else {
                    "Docker image declares no TCP ports; readiness will use container process state"
                }
            )
            val activePorts =
                DeploymentApplicationService.activeRuntime(job.serviceId, job.environment)?.ports.orEmpty()
            val rejectedPorts = mutableSetOf<Int>()
            var reservedPorts = emptyMap<Int, Int>()
            var created: Pair<String, com.gatekeeper.docker.ContainerInfo>? = null
            for (attempt in 0 until 4) {
                reservedPorts = if (dynamicContainerPorts.isEmpty()) emptyMap() else {
                    val site =
                        if (job.environment == "production") siteRepository.findByServiceId(job.serviceId) else null
                    portAllocationRepository.allocateSlot(
                        serviceId = job.serviceId,
                        environment = job.environment,
                        activePorts = activePorts,
                        containerPorts = dynamicContainerPorts,
                        dockerPortsInUse = docker.hostPortsInUse() + HostPortListeners.read(),
                        portRange = schedulerSettings.deploymentHostPortRange,
                        rejectedPorts = rejectedPorts,
                        preferredHostPorts = buildMap {
                            val explicitPort = site?.upstreamExplicitPort
                            val containerPort = job.containerPort
                            if (explicitPort != null && containerPort != null) put(containerPort, explicitPort)
                        }
                    )
                }
                if (reservedPorts.isNotEmpty()) {
                    update(
                        job,
                        log = "Reserved stable host ports for candidate: " +
                                reservedPorts.entries.sortedBy { it.key }.joinToString { "${it.value}->${it.key}" }
                    )
                }
                try {
                    val result = docker.createContainerTracked(
                        CreateContainerRequest(
                            preset = job.preset,
                            runtimeOptions = job.runtimeOptions,
                            name = candidateName,
                            image = immutableImageReference,
                            ports = reservedPorts.map { (containerPort, hostPort) -> hostPort to containerPort }
                                .toMap(),
                            portHostIp = "127.0.0.1",
                            network = job.network,
                            restartPolicy = job.restartPolicy,
                            env = deploymentQueue.resolveEnvironmentForExecution(job.id).values,
                            volumes = job.volumes,
                            pullImage = false
                        )
                    )
                    created = result.id to result.info
                    break
                } catch (error: Exception) {
                    if (!isHostPortConflict(error) || attempt == 3 || reservedPorts.isEmpty()) throw error
                    rejectedPorts += reservedPorts.values
                    update(
                        job,
                        log = "Docker could not bind reserved port(s) ${reservedPorts.values.joinToString()}; reallocating from the configured pool"
                    )
                }
            }
            val (createdId, candidateInfo) = created
                ?: error("Docker did not create the candidate container")
            candidateContainerId = createdId
            val candidatePortMappings = dynamicContainerPorts.associateWith { containerPort ->
                candidateInfo.ports.publishedHostPort(containerPort)
                    ?: error("Docker did not assign a host port for candidate container port $containerPort")
            }
            val selectedProbe = readinessChecker.selectedProbe(job, candidatePortMappings.isNotEmpty())
            update(job, step = "health_checking", log = "Waiting for candidate readiness using $selectedProbe probe")
            val readiness = awaitHealthy(docker, candidateName, candidatePortMappings, job)
            if (readiness?.restartLoopDetected == true) {
                throw CandidateRuntimeUnstableException(
                    "Candidate container restarted ${readiness.restartCount} times within ${CandidateRestartLoopDetector.WINDOW_MILLIS / 1000} seconds"
                )
            }
            if (readiness == null) {
                val failure = IllegalStateException(
                    "Candidate container did not pass automatic readiness checks for port(s) ${
                        dynamicContainerPorts.sorted().joinToString().ifBlank { "none declared" }
                    }"
                )
                candidateContainerId.let { candidateSupport.removeCandidatePreservingFailure(job, docker, it, failure) }
                candidateContainerId = null
                candidateName = null
                throw failure
            }
            update(
                job,
                step = "health_checking",
                log = "Initial readiness passed; verifying the candidate stays healthy for ${candidateStabilityMillis / 1000} seconds before cutover"
            )
            verifyCandidateStability(docker, candidateName, candidatePortMappings, job, readiness.restartCount)
            ensureNotCancelled(job.id, requireNotNull(job.claimToken))
            val resolvedContainerPort = readiness.containerPort ?: job.containerPort
            val candidateHostPort = resolvedContainerPort?.let(candidatePortMappings::get)
            check(
                DeploymentApplicationService.recordCandidateRuntime(
                job.id,
                candidateName,
                candidateHostPort,
                resolvedContainerPort,
                candidatePortMappings,
                immutableImageReference,
                listOf(job.network),
                candidatePortMappings.keys.associateWith { "127.0.0.1" }
            )) {
                "Unable to persist candidate runtime for deployment ${job.id}"
            }
            update(
                job,
                step = "readiness_succeeded",
                log = "Candidate passed readiness checks ($selectedProbe); resolved application container port ${resolvedContainerPort ?: "none"}. Container is ready; gateway cutover is a separate step"
            )
            auditRepository.write(
                null,
                "deployment_readiness_succeeded",
                "deployment-worker",
                "job=${job.id} repository=${job.repository ?: "prebuilt-image"} commit=${commit ?: "not-applicable"}"
            )
            var cutoverSucceeded = false
            performCutover(job.copy(containerPort = resolvedContainerPort)) { rollback -> routeRollback = rollback }
            cutoverSucceeded = true
            if (cutoverSucceeded) {
                candidateName = null
                candidateContainerId = null
            }
        } catch (error: CancellationException) {
            candidateContainerId?.let { id -> candidateSupport.removeCandidatePreservingFailure(job, null, id, error) }
            if (deploymentQueue.isCancelled(job.id)) {
                logger.info("Deployment {} cancelled", job.id)
            } else {
                throw error
            }
        } catch (error: Exception) {
            val candidateIsReady =
                deploymentQueue.find(job.id)?.currentStep in setOf("readiness_succeeded", "cutover_in_progress")
            val routeRestored = routeRollback?.let { rollback -> runCatching(rollback).getOrDefault(false) } ?: true
            if (candidateIsReady && !routeRestored) {
                DeploymentApplicationService.updateCutoverState(
                    job.id,
                    "repair_required",
                    "Gateway restoration failed after cutover error"
                )
                logger.error(
                    "Deployment {} route rollback failed; candidate remains the routed runtime and cutover requires operator review",
                    job.id
                )
                update(
                    job,
                    step = "failed",
                    log = "Cutover failed and the previous gateway route could not be restored; operator repair is required: ${error.message}",
                    status = "failed",
                    error = "Cutover failed and gateway route restoration requires operator repair: ${error.message}"
                )
                auditRepository.write(
                    null,
                    "deployment_cutover_failed",
                    "deployment-worker",
                    "job=${job.id} error=${error.message}"
                )
                return
            }
            if (candidateIsReady && error is CandidateRuntimeUnstableException) {
                val runtimeName = DeploymentApplicationService.candidateContainerName(job.id)
                runtimeName?.let { candidateSupport.captureCandidateDiagnostics(job, docker, it) }
                val removed = runtimeName == null || candidateSupport.removeCandidateContainer(runtimeName)
                if (!removed) {
                    DeploymentApplicationService.updateCutoverState(
                        job.id,
                        "repair_required",
                        "Unstable candidate could not be removed after the previous route was restored"
                    )
                    update(
                        job,
                        step = "failed",
                        log = "Candidate was unstable and could not be removed: ${error.message}",
                        status = "failed",
                        error = "Candidate was unstable and could not be removed: ${error.message}"
                    )
                    return
                }
                update(
                    job,
                    step = "failed",
                    log = error.message ?: "Candidate runtime was unstable",
                    status = "failed",
                    error = error.message ?: "Candidate runtime was unstable"
                )
                DeploymentApplicationService.clearCandidateRuntimeAfterCutoverRecovery(job.id)
                runtimeName?.let(restartLoopDetector::reset)
                auditRepository.write(null, "deployment_failed", "deployment-worker", "job=${job.id} error=${error.message}")
                return
            }
            if (candidateIsReady) {
                val requeued = deploymentQueue.requeueReadyCutover(
                    job.id,
                    requireNotNull(job.claimToken),
                    error.message ?: "Cutover failed"
                )
                if (!requeued) logger.warn(
                    "Deployment {} cutover retry was not queued because its claim changed",
                    job.id
                )
            }
            if (routeRestored && !candidateIsReady) candidateContainerId?.let { id ->
                candidateSupport.removeCandidatePreservingFailure(job, null, id, error)
            }
            else if (!routeRestored) logger.error(
                "Deployment {} failed after gateway cutover; candidate runtime retained because gateway restoration failed",
                job.id
            ) else logger.info(
                "Deployment {} cutover failed; previous route was restored and ready candidate retained for retry",
                job.id
            )
            if (!deploymentQueue.isCancelled(job.id) && !candidateIsReady) {
                auditRepository.write(
                    null,
                    "deployment_failed",
                    "deployment-worker",
                    "job=${job.id} error=${error.message}"
                )
                update(
                    job,
                    "failed",
                    error.message ?: "Deployment failed",
                    status = "failed",
                    error = error.message ?: "Deployment failed"
                )
            }
        } finally {
            workspace.toFile().deleteRecursively()
        }
    }

    private fun performCutover(
        job: DeploymentJobRecord,
        onRouteRollback: ((() -> Boolean)?) -> Unit
    ) {
        cutoverExecutor.cutover(
            job,
            docker,
            auditRepository,
            onRouteRollback,
            DeploymentJobProgressBoundary(
                onUpdate = { j, step, log, commitSha, imageDigest, status, error ->
                    update(j, step, log, commitSha, imageDigest, status, error)
                }
            )
        )
    }

    private fun update(
        job: DeploymentJobRecord,
        step: String? = null,
        log: String? = null,
        commitSha: String? = null,
        imageDigest: String? = null,
        status: String? = null,
        error: String? = null
    ) {
        deploymentQueue.update(
            job.id,
            requireNotNull(job.claimToken) { "Claim token missing for deployment ${job.id}" },
            step,
            log,
            commitSha,
            imageDigest,
            status,
            error
        )
    }

    private fun ensureNotCancelled(id: UUID, claimToken: UUID) {
        if (!deploymentQueue.ownsClaim(id, claimToken)) {
            throw CancellationException("Deployment was cancelled or this worker no longer owns its claim")
        }
    }

    private fun awaitHealthy(
        docker: DockerGateway,
        name: String,
        portMappings: Map<Int, Int>,
        job: DeploymentJobRecord
    ): ReadinessResult? {
        return DeploymentReadiness.await(
            timeoutNanos = job.readinessTimeoutSeconds * 1_000_000_000L,
            intervalMillis = job.readinessIntervalSeconds * 1000L,
            checkCancelled = { ensureNotCancelled(job.id, requireNotNull(job.claimToken)) },
            probe = { readinessChecker.check(docker, name, portMappings, job) },
            pause = { intervalMillis -> Thread.sleep(intervalMillis) }
        )
    }

    private fun verifyCandidateStability(
        docker: DockerGateway,
        name: String,
        portMappings: Map<Int, Int>,
        job: DeploymentJobRecord,
        initialRestartCount: Int
    ) {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(candidateStabilityMillis)
        val intervalMillis = minOf(job.readinessIntervalSeconds.coerceAtLeast(1) * 1000L, 1_000L)
        while (System.nanoTime() < deadline) {
            ensureNotCancelled(job.id, requireNotNull(job.claimToken))
            val readiness = readinessChecker.check(docker, name, portMappings, job)
                ?: throw CandidateRuntimeUnstableException(
                    "Candidate stopped passing readiness during its ${candidateStabilityMillis / 1000}-second pre-cutover stability check"
                )
            if (readiness.restartLoopDetected) {
                throw CandidateRuntimeUnstableException(
                    "Candidate container restarted ${readiness.restartCount} times within ${CandidateRestartLoopDetector.WINDOW_MILLIS / 1000} seconds"
                )
            }
            if (readiness.restartCount != initialRestartCount) {
                throw CandidateRuntimeUnstableException(
                    "Candidate container restarted during its pre-cutover stability check (restart count ${initialRestartCount} -> ${readiness.restartCount})"
                )
            }
            val remainingMillis = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime())
            if (remainingMillis > 0) Thread.sleep(minOf(intervalMillis, remainingMillis))
        }
    }

    private fun registryImage(registry: String, name: String, tag: String): String {
        val host = registry.trim().trimEnd('/')
        return if (host.isBlank() || host == "docker.io") "$name:$tag" else "$host/$name:$tag"
    }
}
