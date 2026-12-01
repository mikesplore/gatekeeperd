package com.gatekeeper.deployment

internal fun isHostPortConflict(error: Throwable): Boolean = generateSequence(error) { it.cause }
    .mapNotNull { it.message?.lowercase() }
    .any { message ->
        "address already in use" in message ||
            "port is already allocated" in message ||
            "failed to bind" in message ||
            "bind for 127.0.0.1" in message
    }