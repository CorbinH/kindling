package io.github.inductiveautomation.kindling.livediagnostics.model

import kotlinx.serialization.Serializable

/**
 * The gateway's API documentation also lists `nonHeapMemory`, but no 8.3 gateway (as of 8.3.11) actually sends it.
 *
 * @param cpu The percentage of CPU in use, from 0 to 100.
 * @param heapMemory The heap memory in use, in bytes.
 * @param maxMemory The most heap memory the gateway can use, in bytes. Sent by the gateway, but not documented.
 */
@Serializable
data class CurrentPerformanceData(
    val cpu: Double,
    val heapMemory: Double,
    val maxMemory: Double? = null,
)
