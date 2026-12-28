package io.github.inductiveautomation.kindling.livediagnostics.model

import kotlinx.serialization.Serializable

@Serializable
data class BundleStatus(
    val state: BundleState = BundleState.Unknown,
    val fileSize: Long? = null,
)

@Serializable
enum class BundleState {
    Generating,
    Valid,

    /** Any state reported by the gateway that this tool doesn't know about. */
    Unknown,
}
