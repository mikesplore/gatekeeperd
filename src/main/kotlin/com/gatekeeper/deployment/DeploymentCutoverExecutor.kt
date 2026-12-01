package com.gatekeeper.deployment

import com.gatekeeper.config.AppSettings
import com.gatekeeper.core.ports.CutoverProbe
import com.gatekeeper.docker.DockerGateway
import com.gatekeeper.feature.audit.domain.repository.AuditRepository
import com.gatekeeper.feature.deployment.domain.repository.DeploymentJobRecord
import com.gatekeeper.feature.deployment.domain.repository.ServiceDomainRepository
import com.gatekeeper.db.tables.TlsMode
import com.gatekeeper.feature.nginx.application.ConvertSiteToDeploymentManagedUseCase
import com.gatekeeper.feature.nginx.application.InspectSiteConfigUseCase
import com.gatekeeper.feature.nginx.application.SwitchDeploymentUpstreamUseCase
import com.gatekeeper.feature.nginx.domain.port.NginxSiteStorage
import com.gatekeeper.feature.nginx.infrastructure.DeploymentUpstreamIncludes
import com.gatekeeper.feature.nginx.presentation.canDeploymentCutoverUpdateRoute
import com.gatekeeper.feature.service.domain.repository.SiteRepository
import org.slf4j.LoggerFactory
import java.io.File
import java.util.concurrent.TimeUnit

/** Gateway cutover, previous-runtime retirement, and canonical activation for ready deployments. */
internal class DeploymentCutoverExecutor(
    private val schedulerSettings: AppSettings.SchedulerSettings,
    private val nginxSettings: AppSettings.NginxSettings,
    private val cutoverProbe: CutoverProbe,
    private val siteRepository: SiteRepository,
    private val serviceDomains: ServiceDomainRepository,
    private val switchDeploymentUpstreamUseCase: SwitchDeploymentUpstreamUseCase,
    private val inspectSiteConfigUseCase: InspectSiteConfigUseCase,
    private val convertSiteToDeploymentManagedUseCase: ConvertSiteToDeploymentManagedUseCase,
    private val nginx: NginxSiteStorage,
    private val restartLoopDetector: CandidateRestartLoopDetector,
    private val previousRuntimeRestorer: DeploymentPreviousRuntimeRestorer,
) {
    private val logger = LoggerFactory.getLogger(DeploymentCutoverExecutor::class.java)

    fun cutover(
        job: DeploymentJobRecord,
        docker: DockerGateway,
        auditRepository: AuditRepository,
        onRouteRollback: ((() -> Boolean)?) -> Unit,
        progress: DeploymentJobProgressBoundary
    ) {
        var durableState = DeploymentApplicationService.cutoverRecovery(job.id)
            ?: error("Cutover state is missing for deployment ${job.id}")
        if (durableState.state == "activated") {
            progress.update(job, step = "active", log = "Deployment activation recovered", status = "succeeded")
            return
        }
        val runtime = DeploymentApplicationService.candidateRuntime(job.id)
            ?: error("Canonical candidate runtime missing for deployment ${job.id}")
        val candidateRuntimeName = requireNotNull(runtime.name) { "Candidate container name is missing" }
        val candidateInfo = docker.getContainer(candidateRuntimeName)
        if (candidateInfo == null) {
            throw CandidateRuntimeUnstableException("Candidate container is missing; deployment cannot remain ready")
        }
        if (!candidateInfo.state.equals("running", ignoreCase = true)) {
            throw CandidateRuntimeUnstableException(
                "Candidate container is ${candidateInfo.state}; deployment cannot remain ready"
            )
        }
        if (restartLoopDetector.observe(candidateRuntimeName, candidateInfo.restartCount)) {
            throw CandidateRuntimeUnstableException(
                "Candidate container restarted at least ${CandidateRestartLoopDetector.RESTART_LIMIT} times within ${CandidateRestartLoopDetector.WINDOW_MILLIS / 1000} seconds"
            )
        }
        check(docker.containerHealth(candidateRuntimeName) == "running") { "Ready candidate runtime is no longer running" }
        var previousDeployment = DeploymentApplicationService.activeRuntime(job.serviceId, job.environment)
        val previousContainer = previousDeployment?.name
        val changesProductionRoute = job.environment == "production"
        val site = if (changesProductionRoute) siteRepository.findByServiceId(job.serviceId) else null
        // The persisted project slug may be a dashboard slug that differs from the
        // physical nginx filename. Resolve the file by Gatekeeperd ownership markers.
        val siteOwnerSlug = site?.let(inspectSiteConfigUseCase::resolveSiteConfigSlug)
        val existingSiteConfig =
            if (siteOwnerSlug != null) inspectSiteConfigUseCase.inspectSite(siteOwnerSlug) else null
        // Legacy explicit sites may already receive managed deployments. Convert them on cutover
        // so deployment changes only the stable service include after this first activation.
        val referencesStableUpstream = DeploymentSiteCutoverPolicy.referencesServiceUpstream(
            existingSiteConfig?.content,
            job.serviceId
        )
        val convertsLegacySite = DeploymentSiteCutoverPolicy.convertsLegacySite(
            site?.upstreamKind,
            referencesStableUpstream
        )
        val expectsManagedCutover =
            DeploymentSiteCutoverPolicy.hasDeploymentRoute(site?.upstreamKind) || referencesStableUpstream
        val canUpdateManagedRoute = existingSiteConfig?.canDeploymentCutoverUpdateRoute() == true
        check(!expectsManagedCutover || canUpdateManagedRoute) {
            "Managed nginx site config could not be resolved as an enabled Gatekeeperd-managed file; refusing to retire the previous runtime"
        }
        val hasEnabledManagedSite = expectsManagedCutover && canUpdateManagedRoute
        val managedRoute = if (hasEnabledManagedSite) {
            val managedSite = requireNotNull(site)
            val containerPort = job.containerPort ?: runtime.ports.keys.singleOrNull()
                ?: error("Managed service needs an explicit primary container port when the image exposes multiple TCP ports")
            val hostPort = runtime.ports[containerPort]
                ?: error("Candidate does not publish managed service primary container port $containerPort")
            val path = job.readinessTarget?.takeIf { it.startsWith("/") } ?: "/"
            check(cutoverProbe.candidate(hostPort, managedSite.domain, path)) {
                "Candidate failed its direct loopback HTTP probe before nginx cutover"
            }
            containerPort to hostPort
        } else null
        val managedPreviousHostPort = managedRoute?.let { route ->
            previousDeployment?.ports?.get(route.first) ?: previousDeployment?.hostPort
                ?: if (convertsLegacySite) site?.upstreamExplicitPort else null
        }
        val durableCutoverFiles = managedRoute?.let { route ->
            val serviceId = job.serviceId
            val includes = DeploymentUpstreamIncludes(File(nginxSettings.upstreamIncludeDirectory))
            val oldInclude = includes.file(serviceId).takeIf { it.isFile }?.readText()
            val candidateInclude = includes.render(serviceId, route.second)
            DurableCutoverFiles(
                previousSiteConfig = existingSiteConfig?.content,
                siteSlug = siteOwnerSlug,
                previousUpstreamKind = site?.upstreamKind,
                previousIncludeContent = oldInclude,
                pendingIncludeContent = candidateInclude,
                pendingChecksum = includes.checksum(candidateInclude)
            )
        }
        if (durableState.state == "not_started") {
            previousDeployment?.let { previous ->
                val observedRuntime = previous.name?.let(docker::adoptionDetails)
                check(observedRuntime != null || previous.triggerSource != "container_adoption") {
                    "Adopted previous runtime settings are incomplete without the original Docker container; refusing to retire it"
                }
                val immutableImage = observedRuntime?.imageDigest ?: observedRuntime?.imageId ?: previous.image
                    ?: error("Previous runtime has no immutable image identity; refusing to retire it")
                check(immutableImage.contains("@sha256:") || immutableImage.startsWith("sha256:")) {
                    "Previous runtime image identity is not immutable; refusing to retire it"
                }
                val attachedNetworks = observedRuntime?.networks?.takeIf { it.isNotEmpty() } ?: previous.networks
                val publishedPorts = observedRuntime?.ports?.takeIf { it.isNotEmpty() } ?: previous.ports
                val portHostIps = observedRuntime?.portHostIps?.takeIf { it.isNotEmpty() }
                    ?: previous.portHostIps.takeIf { it.isNotEmpty() }
                    ?: if (previous.triggerSource == "container_adoption") emptyMap()
                    else previous.ports.keys.associateWith { "127.0.0.1" }
                val runtimeOptions = observedRuntime?.runtimeOptions ?: previous.runtimeOptions
                check(publishedPorts.isEmpty() || portHostIps.keys.containsAll(publishedPorts.keys)) {
                    "Previous runtime published port addresses are unavailable; refusing to retire it"
                }
                check(
                    DeploymentApplicationService.recordRuntimeRestorationSnapshot(
                        previous.id, immutableImage, publishedPorts, portHostIps, attachedNetworks, runtimeOptions
                    )
                ) {
                    "Unable to persist previous runtime restoration snapshot"
                }
                previousDeployment = previous.copy(
                    image = immutableImage, ports = publishedPorts, networks = attachedNetworks,
                    portHostIps = portHostIps, runtimeOptions = runtimeOptions
                )
            }
            check(
                DeploymentApplicationService.prepareRuntimeCutover(
                    job.id,
                    previousDeployment?.id,
                    existingSiteConfig?.content,
                    durableCutoverFiles
                )
            ) {
                "Unable to persist cutover recovery information"
            }
            durableState = DeploymentApplicationService.cutoverRecovery(job.id)
                ?: error("Cutover recovery information disappeared")
        }
        var rollbackRoute: (() -> Boolean)? = null
        if (hasEnabledManagedSite) {
            val managedSite = requireNotNull(site)
            val ownerSlug = requireNotNull(siteOwnerSlug)
            val recovery = DeploymentApplicationService.cutoverRecovery(job.id) ?: error("Cutover state disappeared")
            val previousConfig = recovery.previousNginxConfig ?: existingSiteConfig.content
            val (containerPort, hostPort) = managedRoute ?: error("Managed site candidate route was not prepared")
            rollbackRoute = {
                if (convertsLegacySite) {
                    val restoredSite = previousConfig?.let { nginx.restoreSiteConfiguration(ownerSlug, it) } == true
                    val restoredInclude = switchDeploymentUpstreamUseCase.restoreDeploymentUpstream(
                        job.serviceId,
                        managedPreviousHostPort
                    )
                    val restoredKind =
                        siteRepository.restoreUpstreamKind(managedSite.id, managedSite.upstreamKind) != null
                    restoredSite && restoredInclude && restoredKind
                } else {
                    val restored = switchDeploymentUpstreamUseCase.restoreDeploymentUpstream(
                        job.serviceId,
                        managedPreviousHostPort
                    )
                    restored && siteRepository.restoreDeploymentUpstreamForSite(managedSite) != null
                }
            }
            onRouteRollback(rollbackRoute)

            if (recovery.state in setOf("restoring", "runtime_restored", "restore_failed")) {
                onRouteRollback(null)
                previousRuntimeRestorer.restore(
                    job.id, previousDeployment, previousConfig, docker, ownerSlug, managedSite
                )
            }
            val routeActivated = if (convertsLegacySite) {
                convertSiteToDeploymentManagedUseCase.execute(managedSite, hostPort).success
            } else {
                switchDeploymentUpstreamUseCase.switchDeploymentUpstream(
                    job.serviceId,
                    ownerSlug,
                    "127.0.0.1",
                    containerPort,
                    hostPort
                )
            }
            check(routeActivated) {
                "Gateway/site upstream cutover failed; previous runtime remains active"
            }
            check(
                DeploymentApplicationService.updateCutoverState(
                    job.id,
                    "route_switched"
                )
            ) { "Unable to persist route cutover state" }
            check(
                DeploymentApplicationService.updateCutoverState(
                    job.id,
                    "draining"
                )
            ) { "Unable to persist deployment drain state" }
            if (schedulerSettings.deploymentDrainDelaySeconds > 0) Thread.sleep(
                TimeUnit.SECONDS.toMillis(
                    schedulerSettings.deploymentDrainDelaySeconds
                )
            )
            val postDrain = switchDeploymentUpstreamUseCase.verifyAfterDrain(
                job.serviceId, managedSite.domain,
                managedSite.tlsMode != TlsMode.HTTP_ONLY,
                managedPreviousHostPort
            )
            if (!postDrain.candidateHealthy) {
                val rollbackSucceeded = rollbackRoute.invoke()
                val persistedRouteRestored = if (convertsLegacySite) {
                    rollbackSucceeded
                } else {
                    siteRepository.restoreDeploymentUpstreamForSite(managedSite) != null
                }
                val previousRouteRestored = (postDrain.previousRouteRestored || rollbackSucceeded) && persistedRouteRestored
                if (!previousRouteRestored) DeploymentApplicationService.updateCutoverState(
                    job.id,
                    "repair_required",
                    "Post-drain probe failed and previous upstream restoration failed"
                )
                check(previousRouteRestored) { "Post-drain probe failed and the previous route could not be restored; service requires repair" }
                error("Candidate failed its post-drain nginx probe; previous route was restored")
            }
        } else if (durableState.state in setOf("restoring", "runtime_restored", "restore_failed")) {
            onRouteRollback(null)
            previousRuntimeRestorer.restore(
                job.id, previousDeployment, durableState.previousNginxConfig, docker, null, null
            )
        }

        if (changesProductionRoute && previousDeployment != null && previousContainer != null && previousContainer != candidateRuntimeName) {
            check(
                DeploymentApplicationService.updateCutoverState(
                    job.id,
                    "retiring_previous"
                )
            ) { "Unable to persist previous-runtime retirement state" }
            try {
                docker.getContainer(previousContainer)?.let {
                    if (docker.containerHealth(previousContainer) == "running") docker.stopContainer(previousContainer)
                    docker.deleteContainer(previousContainer)
                }
                check(DeploymentApplicationService.updateCutoverState(job.id, "previous_retired")) {
                    "Unable to persist previous-runtime retirement completion"
                }
            } catch (retirementError: Exception) {
                onRouteRollback(null)
                previousRuntimeRestorer.restore(
                    job.id, previousDeployment, durableState.previousNginxConfig,
                    docker, siteOwnerSlug, site
                )
                throw retirementError
            }
        }
        PreviousRuntimeRecovery.activateOrRestore(
            activate = {
                check(DeploymentApplicationService.activateAfterCutover(job.id, previousDeployment?.id)) {
                    "Canonical deployment activation failed after cutover"
                }
            },
            restore = {
                onRouteRollback(null)
                previousRuntimeRestorer.restore(
                    job.id, previousDeployment, durableState.previousNginxConfig ?: existingSiteConfig?.content,
                    docker, siteOwnerSlug, site
                )
            }
        )
        if (changesProductionRoute) {
            runCatching { serviceDomains.reconcilePorts(job.serviceId, runtime.ports.keys) }
                .onFailure {
                    logger.warn(
                        "Unable to reconcile domain bindings for service {} after deployment {}",
                        job.serviceId,
                        job.id,
                        it
                    )
                }
        }
        progress.update(
            job,
            step = "active",
            log = if (hasEnabledManagedSite) "Gateway switched to candidate; previous runtime retired" else "Deployment activated; Nginx site creation/activation remains a separate action",
            status = "succeeded"
        )
        DeploymentApplicationService.rollbackTargetId(job.id)?.let { targetId ->
            auditRepository.write(
                null,
                "deployment_rollback_activated",
                "deployment-worker",
                "deployment=${job.id} rolled_back_to=$targetId"
            )
        }
        if (previousContainer != null && previousContainer != candidateRuntimeName) {
            previousDeployment?.let { previous ->
                auditRepository.write(
                    null,
                    "deployment_runtime_superseded",
                    "deployment-worker",
                    "deployment=${previous.id} container=$previousContainer"
                )
            }
        }
    }
}