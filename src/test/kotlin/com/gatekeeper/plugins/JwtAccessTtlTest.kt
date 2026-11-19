package com.gatekeeper.plugins

import com.auth0.jwt.JWT
import com.gatekeeper.auth.AuthSupport
import com.gatekeeper.config.AppSettings
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class JwtAccessTtlTest {
    @Test
    fun `access tokens expire in fifteen minutes`() {
        val settings = AppSettings.fromEnv(
            mapOf(
                "JWT_SECRET" to "jwt-access-ttl-test-secret-with-enough-entropy",
                "JWT_ISSUER" to "gatekeeperd-test",
                "JWT_AUDIENCE" to "gatekeeperd-test",
            ),
            loadDotenv = false,
        ).auth
        val token = JwtConfig.createToken(settings, "admin@example.test", "admin")
        val decoded = JWT.decode(token)
        val lifetimeMs = decoded.expiresAt.time - decoded.issuedAt.time
        assertEquals(AuthSupport.ACCESS_TTL_SECONDS * 1000L, lifetimeMs)
        assertTrue(lifetimeMs < 60 * 60 * 1000L, "Access JWT must be shorter than one hour")
    }
}
