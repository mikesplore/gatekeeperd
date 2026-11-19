package com.gatekeeper.auth

import com.gatekeeper.config.AppEnvironment
import com.gatekeeper.config.AppSettings
import io.ktor.http.Cookie
import io.ktor.http.HttpHeaders
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.header

/**
 * Admin refresh-token cookie. HttpOnly + SameSite=Strict; Secure in PROD.
 * Path is limited to `/api/auth` so only auth endpoints receive it.
 */
object AuthCookies {
    const val REFRESH_COOKIE = "gk_admin_refresh"

    fun secure(settings: AppSettings): Boolean = settings.environment == AppEnvironment.PROD

    fun ApplicationCall.setRefreshCookie(rawToken: String, settings: AppSettings) {
        response.cookies.append(
            Cookie(
                name = REFRESH_COOKIE,
                value = rawToken,
                maxAge = AuthSupport.REFRESH_TTL_SECONDS,
                path = "/api/auth",
                secure = secure(settings),
                httpOnly = true,
                extensions = mapOf("SameSite" to "Strict"),
            )
        )
    }

    fun ApplicationCall.clearRefreshCookie(settings: AppSettings) {
        response.cookies.append(
            Cookie(
                name = REFRESH_COOKIE,
                value = "",
                maxAge = 0,
                path = "/api/auth",
                secure = secure(settings),
                httpOnly = true,
                extensions = mapOf("SameSite" to "Strict"),
            )
        )
    }

    fun ApplicationCall.refreshTokenFromRequest(bodyToken: String?): String? {
        val fromBody = bodyToken?.takeIf { it.isNotBlank() }
        if (fromBody != null) return fromBody
        return request.cookies[REFRESH_COOKIE]?.takeIf { it.isNotBlank() }
    }

    /**
     * When refresh is cookie-only (no body token), require Origin/Referer to match CORS allowlist.
     * Body-token refresh keeps working for non-browser clients.
     */
    fun ApplicationCall.cookieRefreshOriginAllowed(settings: AppSettings, usedCookieOnly: Boolean): Boolean {
        if (!usedCookieOnly) return true
        val allowed = settings.application.corsAllowedHosts.flatMap { entry ->
            entry.schemes.map { scheme -> "$scheme://${entry.host}".lowercase() }
        }.toSet()
        if (allowed.isEmpty()) return true
        val origin = request.header(HttpHeaders.Origin)?.trim()?.lowercase()
        if (origin != null && origin in allowed) return true
        val referer = request.header(HttpHeaders.Referrer)?.trim()?.lowercase().orEmpty()
        return allowed.any { host -> referer.startsWith(host) }
    }
}
