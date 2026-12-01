package com.gatekeeper.docker

import com.gatekeeper.config.AppSettings
import com.gatekeeper.core.ports.ProcessRunner
import org.slf4j.LoggerFactory

private val logger = LoggerFactory.getLogger("com.gatekeeper.docker.DockerGatewayFactory")

object DockerGatewayFactory {
    fun create(settings: AppSettings.DockerSettings, processRunner: ProcessRunner): DockerGateway {
        val docker = DockerService(settings.socket, settings, processRunner)
        return try {
            docker.verifyAvailability()
            docker.createNetworkIfMissing(settings.internalNetwork)
            docker
        } catch (failure: Exception) {
            docker.close()
            logger.warn("Docker is unavailable; continuing in degraded mode", failure)
            UnavailableDockerGateway
        }
    }
}

private object UnavailableDockerGateway : DockerGateway {
    override val available: Boolean = false
    override fun containerHealth(containerNameOrId: String): String = throw IllegalStateException("Docker is unavailable")
    override fun dockerHealthStatus(containerNameOrId: String): String? = throw IllegalStateException("Docker is unavailable")
    override fun close() = Unit
}