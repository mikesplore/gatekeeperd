package com.gatekeeper.docker

import org.slf4j.LoggerFactory
import java.security.MessageDigest

private val logger = LoggerFactory.getLogger("com.gatekeeper.docker.DockerContainerCreationSupport")

internal fun generatedImageVolumeName(containerName: String, containerPath: String): String {
    fun token(raw: String, fallback: String, limit: Int): String = raw.lowercase()
        .replace(Regex("[^a-z0-9_.-]+"), "-")
        .trim('-', '.', '_')
        .take(limit)
        .trimEnd('-', '.', '_')
        .ifBlank { fallback }

    val container = token(containerName, "container", 36)
    val mount = token(containerPath.substringAfterLast('/'), "data", 8)
    val digest = MessageDigest.getInstance("SHA-256")
        .digest("$containerName:$containerPath".toByteArray(Charsets.UTF_8))
        .take(4)
        .joinToString("") { "%02x".format(it) }
    return "gk-$container-$mount-$digest".take(63)
}

/** Cleans up only after create returned an identity for the resource this operation owns. */
internal fun <Handle, Result> createContainerWithCleanup(
    beforeCreate: () -> Unit = {},
    create: () -> Handle,
    start: (Handle) -> Unit,
    inspect: (Handle) -> Result,
    remove: (Handle) -> Unit
): Result {
    beforeCreate()
    var created: Handle? = null
    try {
        created = create()
        start(created)
        return inspect(created)
    } catch (failure: Throwable) {
        val ownedContainer = created
        if (ownedContainer != null) {
            try {
                remove(ownedContainer)
            } catch (cleanupFailure: Throwable) {
                if (cleanupFailure !== failure) failure.addSuppressed(cleanupFailure)
                logger.warn("Could not remove container created by failed operation", cleanupFailure)
            }
        }
        throw failure
    }
}