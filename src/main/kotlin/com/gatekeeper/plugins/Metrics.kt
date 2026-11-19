package com.gatekeeper.plugins

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

object Metrics {
    private val counters = ConcurrentHashMap<String, AtomicLong>()

    fun increment(name: String) {
        counters.computeIfAbsent(name) { AtomicLong() }.incrementAndGet()
    }

    fun snapshot(): Map<String, Long> = counters.entries
        .associate { it.key to it.value.get() }
        .toSortedMap()

    /** Prometheus text exposition for process-local counters. */
    fun prometheusText(): String {
        val body = StringBuilder()
        snapshot().forEach { (name, value) ->
            val metric = "gatekeeperd_" + name
                .replace(Regex("[^a-zA-Z0-9_:]"), "_")
                .replace(Regex("_+"), "_")
                .trim('_')
                .ifBlank { "counter" }
            body.append("# TYPE ").append(metric).append(" counter\n")
            body.append(metric).append(' ').append(value).append('\n')
        }
        return body.toString()
    }
}
