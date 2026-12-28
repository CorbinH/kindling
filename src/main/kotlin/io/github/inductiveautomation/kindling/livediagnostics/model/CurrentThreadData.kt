package io.github.inductiveautomation.kindling.livediagnostics.model

import kotlinx.serialization.Serializable

@Serializable
data class CurrentThreadData(val running: Int, val waiting: Double, val timedWaiting: Double, val blocked: Double)
