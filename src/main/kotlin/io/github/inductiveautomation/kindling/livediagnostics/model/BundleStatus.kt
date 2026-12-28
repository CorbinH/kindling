package io.github.inductiveautomation.kindling.livediagnostics.model

import kotlinx.serialization.Serializable

@Serializable
data class BundleStatus(
    val state: BundleState = BundleState.Unknown,
    val fileSize: Long? = null,
)

@Serializable
enum class BundleState {
    /** There is no bundle to download, because none has been generated or the last one has expired. */
    Invalid,
    Generating,
    Valid,

    /** Any state reported by the gateway that this tool doesn't know about. */
    Unknown,
}
