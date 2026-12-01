package com.gatekeeper.deployment

import com.gatekeeper.docker.CreateContainerRequest
import com.gatekeeper.docker.DockerGateway
import com.gatekeeper.feature.nginx.application.SwitchDeploymentUpstreamUseCase
import com.gatekeeper.feature.nginx.domain.port.NginxSiteStorage
import com.gatekeeper.feature.service.domain.repository.SiteRecord
import com.gatekeeper.feature.service.domain.repository.SiteRepository
import java.util.UUID

/** Replays previous container + gateway route state during failed or interrupted cutover. */
internal class DeploymentPreviousRuntimeRestorer(
    private val deploymentQueue: DeploymentQueue,
    private val switchDeploymentUpstreamUseCase: SwitchDeploymentUpstreamUseCase,
    private val nginx: NginxSiteStorage,
    private val siteRepository: SiteRepository,
) {
    fun restore(
        deploymentId: UUID,
        previous: DeploymentApplicationService.ActiveRuntime?,
        previousNginxConfig: String?,
        docker: DockerGateway,
        ownerSlug: String?,
        site: SiteRecord?
    ) {
        val secretValues =
            previous?.let { deploymentQueue.resolveEnvironmentForExecution(it.executionId).values }.orEmpty()
        val image = previous?.let { runtime ->
            runtime.image ?: runtime.name?.let(docker::containerImageId)?.also {
                check(
                    DeploymentApplicationService.recordRuntimeImageReference(
                        runtime.id,
                        it
                    )
                ) { "Unable to persist immutable previous image identity" }
            }
        }
        val runtimeNetworks = previous?.let { runtime ->
            val actual = runtime.name?.let(docker::getContainer)?.networks.orEmpty()
            (actual.ifEmpty { runtime.networks }).also {
                check(
                    DeploymentApplicationService.recordRuntimeNetworkAttachments(
                        runtime.id,
                        it
                    )
                ) { "Unable to persist previous runtime networks" }
            }
        }.orEmpty()
        val plan = previous?.let { runtime ->
            val immutableImage =
                image ?: error("Previous runtime has no immutable image identity; refusing tag-based restoration")
            check(immutableImage.contains("@sha256:") || immutableImage.startsWith("sha256:")) {
                "Previous runtime image identity is not immutable"
            }
            check(runtime.name != null) { "Previous runtime container name is unavailable" }
            check(runtime.ports.isNotEmpty() || (runtime.hostPort != null && runtime.containerPort != null)) {
                "Previous runtime published port mappings are unavailable"
            }
            val portMap = runtime.ports.ifEmpty { mapOf(runtime.containerPort!! to runtime.hostPort!!) }
            RuntimeRestorePlan(
                containerName = runtime.name,
                imageReference = immutableImage,
                publishedPorts = portMap,
                portHostIps = runtime.portHostIps,
                networkMode = runtimeNetworks.firstOrNull() ?: runtime.network,
                networkAttachments = runtimeNetworks,
                restartPolicy = runtime.restartPolicy,
                environment = secretValues,
                volumes = runtime.volumes,
                runtimeOptions = runtime.runtimeOptions
            )
        }
        PreviousRuntimeRecovery.restore(
            plan = plan,
            previousNginxConfig = previousNginxConfig,
            docker = { restorePlan ->
                val hostToContainer =
                    restorePlan.publishedPorts.entries.associate { (containerPort, hostPort) -> hostPort to containerPort }
                docker.ensureRestoredContainer(
                    CreateContainerRequest(
                        name = restorePlan.containerName,
                        image = restorePlan.imageReference,
                        ports = hostToContainer,
                        env = restorePlan.environment,
                        network = restorePlan.networkMode,
                        additionalNetworks = restorePlan.networkAttachments,
                        volumes = restorePlan.volumes,
                        restartPolicy = restorePlan.restartPolicy,
                        pullImage = false,
                        portHostIp = restorePlan.portHostIp,
                        portHostIps = restorePlan.portHostIps,
                        runtimeOptions = restorePlan.runtimeOptions
                    )
                )
            },
            route = { config ->
                if (site?.upstreamKind == "DEPLOYMENT_MANAGED") {
                    previous?.let { old ->
                        val oldHostPort = old.containerPort?.let(old.ports::get) ?: old.hostPort
                        site.serviceId?.let {
                            switchDeploymentUpstreamUseCase.restoreDeploymentUpstream(
                                it,
                                oldHostPort
                            )
                        } ?: false
                    } ?: false
                } else {
                    val routeRestored =
                        ownerSlug == null || nginx.restoreSiteConfiguration(ownerSlug, config)
                    if (routeRestored && site != null) siteRepository.restoreDeploymentUpstreamForSite(site) != null else routeRestored
                }
            },
            state = { state, error ->
                check(
                    DeploymentApplicationService.updateCutoverState(
                        deploymentId,
                        state,
                        error
                    )
                ) { "Unable to persist cutover restoration state" }
            },
            secrets = secretValues.values
        )
    }
}