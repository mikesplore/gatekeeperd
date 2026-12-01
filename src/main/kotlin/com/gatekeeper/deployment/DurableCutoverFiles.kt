package com.gatekeeper.deployment

import kotlinx.serialization.Serializable

@Serializable
data class DurableCutoverFiles(
    val format: String = "deployment-upstream-v1",
    val previousSiteConfig: String? = null,
    val siteSlug: String? = null,
    val previousUpstreamKind: String? = null,
    val previousIncludeContent: String? = null,
    val pendingIncludeContent: String? = null,
    val pendingChecksum: String? = null
)