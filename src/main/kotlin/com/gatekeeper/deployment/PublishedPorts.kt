package com.gatekeeper.deployment

/** Normalizes the published-port data recorded across deployment/runtime records. */
object PublishedPorts {
    fun normalize(ports: Map<Int, Int>, containerPort: Int?, hostPort: Int?): Map<Int, Int> {
        val validPorts = ports.filter { (container, host) -> container in 1..65535 && host in 1..65535 }
        if (validPorts.isNotEmpty()) return validPorts

        val validContainerPort = containerPort?.takeIf { it in 1..65535 } ?: return emptyMap()
        val validHostPort = hostPort?.takeIf { it in 1..65535 } ?: return emptyMap()
        return mapOf(validContainerPort to validHostPort)
    }

    fun publishedHostPort(portMappings: String, containerPort: Int): Int? =
        portMappings.split(',').firstNotNullOfOrNull { mapping ->
            val parts = mapping.trim().substringBefore('/').split(':')
            parts.takeIf { it.size == 2 && it[1].toIntOrNull() == containerPort }
                ?.first()?.toIntOrNull()
        }

    fun applicationPort(containerPort: Int?, ports: Map<Int, Int>, preferredContainerPort: Int? = null): Int? {
        val selectedContainerPort = preferredContainerPort?.takeIf { it in 1..65535 }
            ?: containerPort?.takeIf { it in 1..65535 }
            ?: ports.keys.singleOrNull()?.takeIf { it in 1..65535 }
            ?: return null
        return ports[selectedContainerPort]?.takeIf { it in 1..65535 }
    }
}

internal fun String.publishedHostPort(containerPort: Int): Int? =
    PublishedPorts.publishedHostPort(this, containerPort)