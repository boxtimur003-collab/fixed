package com.example.virtualmonitor

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

enum class Mode { WIFI, USB }

data class SettingsState(
    val mode: Mode = Mode.WIFI,
    val resIndex: Int = 1,
    val fps: Int = 60,
    val qualityIndex: Int = 1,
    val touchControl: Boolean = true,
    val keepScreenOn: Boolean = true,
    val showStats: Boolean = false,
    val trusted: Set<String> = emptySet(),
)

object Options {
    val resolutions = listOf(1280 to 720, 1920 to 1080, 2560 to 1440)
    val resolutionNames = resolutions.map { "${it.first} × ${it.second}" }
    val fpsList = listOf(30, 60)
    val fpsNames = fpsList.map { "$it Гц" }
    val qualityNames = listOf("Экономия трафика", "Стандартный", "Высокое качество")
    val qualityValues = listOf(45, 70, 88)
}

class SettingsStore(context: Context) {
    private val sp = context.getSharedPreferences("settings", Context.MODE_PRIVATE)
    private val _state = MutableStateFlow(load())
    val state: StateFlow<SettingsState> = _state

    private fun load(): SettingsState {
        return SettingsState(
            mode = if (sp.getString("mode", "wifi") == "usb") Mode.USB else Mode.WIFI,
            resIndex = sp.getInt("res", 1).coerceIn(0, Options.resolutions.lastIndex),
            fps = sp.getInt("fps", 60),
            qualityIndex = sp.getInt("quality", 1).coerceIn(0, Options.qualityValues.lastIndex),
            touchControl = sp.getBoolean("touch", true),
            keepScreenOn = sp.getBoolean("awake", true),
            showStats = sp.getBoolean("stats", false),
            trusted = (sp.getStringSet("trusted", emptySet()) ?: emptySet()).toSet(),
        )
    }

    fun update(block: (SettingsState) -> SettingsState) {
        val n = block(_state.value)
        _state.value = n
        sp.edit()
            .putString("mode", if (n.mode == Mode.USB) "usb" else "wifi")
            .putInt("res", n.resIndex)
            .putInt("fps", n.fps)
            .putInt("quality", n.qualityIndex)
            .putBoolean("touch", n.touchControl)
            .putBoolean("awake", n.keepScreenOn)
            .putBoolean("stats", n.showStats)
            .putStringSet("trusted", HashSet(n.trusted))
            .apply()
    }

    fun reset() = update { SettingsState(trusted = it.trusted) }

    fun addTrusted(name: String) = update { it.copy(trusted = it.trusted + name) }

    fun clearTrusted() = update { it.copy(trusted = emptySet()) }
}
