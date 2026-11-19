package com.gatekeeper.api

import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement

/**
 * Standard envelope for procedure/action endpoints that are not resource representations.
 *
 * Prefer returning the affected resource when one exists (e.g. payment link, site config).
 * Use this shape for confirm/validate/reload-style actions that primarily communicate outcome.
 */
@Serializable
@OptIn(ExperimentalSerializationApi::class)
data class ActionResponse(
    val ok: Boolean = true,
    val message: String,
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    val data: JsonElement? = null,
)

fun actionOk(message: String, data: JsonElement? = null): ActionResponse =
    ActionResponse(ok = true, message = message, data = data)

fun actionFailed(message: String, data: JsonElement? = null): ActionResponse =
    ActionResponse(ok = false, message = message, data = data)
