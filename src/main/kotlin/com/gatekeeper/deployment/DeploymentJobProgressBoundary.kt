package com.gatekeeper.deployment

import com.gatekeeper.feature.deployment.domain.repository.DeploymentJobRecord

internal class DeploymentJobProgressBoundary(
    private val onUpdate: (
        DeploymentJobRecord,
        String?,
        String?,
        String?,
        String?,
        String?,
        String?
    ) -> Unit,
) {
    fun update(
        job: DeploymentJobRecord,
        step: String? = null,
        log: String? = null,
        commitSha: String? = null,
        imageDigest: String? = null,
        status: String? = null,
        error: String? = null,
    ) {
        onUpdate(job, step, log, commitSha, imageDigest, status, error)
    }
}