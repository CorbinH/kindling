package io.github.inductiveautomation.kindling.livediagnostics.model

import kotlinx.serialization.Serializable

@Serializable
data class CurrentPerformanceData(val cpu: Double, val heapMemory: Double, val nonHeapMemory: Double? = 0.0)
