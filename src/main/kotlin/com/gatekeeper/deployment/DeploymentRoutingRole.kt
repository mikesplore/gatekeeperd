package com.gatekeeper.deployment

/**
 * Blue-green role of a deployment release, derived purely from its lifecycle status.
 *
 * `active` serves production traffic and `standby` is a healthy candidate that has not been cut over yet.
 * `pending` is still being built or checked, `retired` was superseded or rolled back, and `inactive`
 * failed or was cancelled.
 */
enum class DeploymentRoutingRole(val value: String) {
    ACTIVE("active"),
    STANDBY("standby"),
    PENDING("pending"),
    RETIRED("retired"),
    INACTIVE("inactive");

    companion object {
        fun forStatus(status: DeploymentStatus): DeploymentRoutingRole = when (status) {
            DeploymentStatus.ACTIVE -> ACTIVE
            DeploymentStatus.READY -> STANDBY
            DeploymentStatus.QUEUED, DeploymentStatus.BUILDING, DeploymentStatus.STARTING,
            DeploymentStatus.HEALTH_CHECKING -> PENDING
            DeploymentStatus.SUPERSEDED, DeploymentStatus.ROLLED_BACK -> RETIRED
            DeploymentStatus.FAILED, DeploymentStatus.CANCELLED -> INACTIVE
        }

        /** Maps a stored status value; unknown values are reported as `inactive`. */
        fun forStatusValue(status: String): String =
            DeploymentStatus.entries.firstOrNull { it.value == status }?.let(::forStatus)?.value ?: INACTIVE.value
    }
}
