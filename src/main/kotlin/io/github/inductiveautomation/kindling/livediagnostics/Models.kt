package io.github.inductiveautomation.kindling.livediagnostics

import kotlinx.serialization.Serializable

@Serializable
data class LiveDiagnosticConfigFile(val url: String, val key: String)

@Serializable
enum class BundleState {
    Generating,
    Valid,

    /** Any state reported by the gateway that this tool doesn't know about. */
    Unknown,
}

@Serializable
data class BundleStatus(
    val state: BundleState = BundleState.Unknown,
    val fileSize: Long? = null,
)

@Serializable
data class CurrentPerformanceData(val cpu: Double, val heapMemory: Double, val nonHeapMemory: Double? = 0.0)

@Serializable
data class CurrentThreadData(val running: Int, val waiting: Double, val timedWaiting: Double, val blocked: Double)
