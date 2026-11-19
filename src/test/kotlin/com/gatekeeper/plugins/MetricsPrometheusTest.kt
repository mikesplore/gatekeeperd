package com.gatekeeper.plugins

import kotlin.test.Test
import kotlin.test.assertTrue

class MetricsPrometheusTest {
    @Test
    fun `prometheus text includes counter samples`() {
        Metrics.increment("gate.check")
        Metrics.increment("gate.check")
        val text = Metrics.prometheusText()
        assertTrue(text.contains("# TYPE gatekeeperd_gate_check counter"))
        assertTrue(text.contains("gatekeeperd_gate_check "))
    }
}
