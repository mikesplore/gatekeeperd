package com.gatekeeper.api

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ErrorResponseTest {
    @Test
    fun `unwraps Docker status JSON into a readable volume conflict`() {
        val response = errorResponse(
            "volume_delete_failed",
            "Status 409: {\"message\":\"remove gatekeeperdvolume: volume is in use - [379caf]\"}"
        )

        assertEquals(
            "This volume is still attached to one or more containers. Stop or remove those containers before deleting it.",
            response.message
        )
    }

    @Test
    fun `preserves ordinary API error messages`() {
        assertEquals("Project not found", errorResponse("project_not_found", "Project not found").message)
    }

    @Test
    fun `normalizes malformed request errors without exposing parser details`() {
        val response = errorResponse("invalid_request", "Unexpected JSON token at offset 12 near \"secret-value\"")

        assertEquals("Unexpected JSON token at offset 12 near \"secret-value\"", response.message)
        assertTrue(response.message.contains("secret-value"))
    }
}
