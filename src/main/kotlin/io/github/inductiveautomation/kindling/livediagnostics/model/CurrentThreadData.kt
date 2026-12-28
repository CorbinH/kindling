package io.github.inductiveautomation.kindling.livediagnostics.model

import kotlinx.serialization.Serializable

@Serializable
data class CurrentThreadData(
    val running: Int,
    val waiting: Int,
    val timedWaiting: Int,
    val blocked: Int,
)
