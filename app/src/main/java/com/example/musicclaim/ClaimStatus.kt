package com.example.musicclaim

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

object ClaimPrefs {
    const val NAME = "claim_settings"
    const val KEY_MODE = "dwell_mode"
    const val KEY_SECONDS_EXTERNAL = "dwell_seconds_external"
    const val KEY_SECONDS_INTERNAL = "dwell_seconds_internal"
    const val KEY_BACK_ATTEMPTS = "back_attempts"
    const val MODE_ADAPTIVE = "adaptive"
    const val MODE_FIXED = "fixed"
}

data class ClaimUiState(
    val serviceConnected: Boolean = false,
    val running: Boolean = false,
    val status: String = "尚未运行",
    val log: String = ""
)

object ClaimStatus {
    private val _state = MutableStateFlow(ClaimUiState())
    val state: StateFlow<ClaimUiState> = _state

    private val timeFormat = SimpleDateFormat("HH:mm:ss", Locale.CHINA)

    @Synchronized
    fun setServiceConnected(connected: Boolean) {
        _state.value = _state.value.copy(serviceConnected = connected)
    }

    @Synchronized
    fun update(status: String, running: Boolean = _state.value.running) {
        _state.value = _state.value.copy(status = status, running = running)
        appendLog(status)
    }

    @Synchronized
    fun log(message: String) {
        appendLog(message)
    }

    private fun appendLog(message: String) {
        val old = _state.value.log
        val next = buildString(old.length + message.length + 16) {
            if (old.isNotEmpty()) {
                append(old)
                append('\n')
            }
            append(timeFormat.format(Date()))
            append("  ")
            append(message)
        }
        _state.value = _state.value.copy(log = next.takeLast(14_000))
    }
}
