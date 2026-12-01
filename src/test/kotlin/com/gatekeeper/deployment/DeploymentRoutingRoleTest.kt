package com.gatekeeper.deployment

import kotlin.test.Test
import kotlin.test.assertEquals

class DeploymentRoutingRoleTest {
    @Test
    fun `every status maps to the documented role`() {
        val expected = mapOf(
            DeploymentStatus.ACTIVE to "active",
            DeploymentStatus.READY to "standby",
            DeploymentStatus.QUEUED to "pending",
            DeploymentStatus.BUILDING to "pending",
            DeploymentStatus.STARTING to "pending",
            DeploymentStatus.HEALTH_CHECKING to "pending",
            DeploymentStatus.SUPERSEDED to "retired",
            DeploymentStatus.ROLLED_BACK to "retired",
            DeploymentStatus.FAILED to "inactive",
            DeploymentStatus.CANCELLED to "inactive"
        )
        assertEquals(DeploymentStatus.entries.toSet(), expected.keys)
        expected.forEach { (status, role) ->
            assertEquals(role, DeploymentRoutingRole.forStatusValue(status.value), status.value)
        }
    }

    @Test
    fun `unknown stored status is reported as inactive`() {
        assertEquals("inactive", DeploymentRoutingRole.forStatusValue("something-new"))
    }
}
