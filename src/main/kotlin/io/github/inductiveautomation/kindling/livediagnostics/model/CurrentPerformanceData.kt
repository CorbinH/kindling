package io.github.inductiveautomation.kindling.livediagnostics.model

import kotlinx.serialization.Serializable

/**
 * @param cpu The percentage of CPU in use, from 0 to 100.
 * @param heapMemory The heap memory in use, in bytes.
 * @param nonHeapMemory The non-heap memory in use, in bytes. Not reported by all gateway versions; 8.3.11 omits it.
 */
@Serializable
data class CurrentPerformanceData(
    val cpu: Double,
    val heapMemory: Double,
    val nonHeapMemory: Double? = null,
)
