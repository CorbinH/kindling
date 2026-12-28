package io.github.inductiveautomation.kindling.livediagnostics.model

import kotlinx.serialization.Serializable

@Serializable
data class LiveDiagnosticConfigFile(val url: String, val key: String)
