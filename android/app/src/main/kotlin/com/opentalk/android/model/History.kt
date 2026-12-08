package com.opentalk.android.model

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
enum class HistoryStatus {
    @SerialName("ok") OK,
    @SerialName("failed") FAILED,
    @SerialName("discarded") DISCARDED,
}

/** Port of `core/history.rs` Entry. */
@Serializable
data class HistoryEntry(
    val id: Long = 0,
    val ts: Long = 0,
    val text: String = "",
    val raw: String = "",
    val status: HistoryStatus = HistoryStatus.OK,
    val error: String? = null,
    @SerialName("app_name") val appName: String? = null,
    @SerialName("app_exe") val appExe: String? = null,   // Android: appExe = package name
    @SerialName("app_path") val appPath: String? = null,
    val provider: String = "",
    val model: String = "",
    @SerialName("duration_ms") val durationMs: Long = 0,   // VAD speech_ms, not wall time
    @SerialName("latency_ms") val latencyMs: Long = 0,     // stop -> delivered
    @SerialName("ai_cleaned") val aiCleaned: Boolean = false,
    @SerialName("cleanup_failed") val cleanupFailed: Boolean = false,
    val rewritten: Boolean = false,
    val original: String? = null,
)
