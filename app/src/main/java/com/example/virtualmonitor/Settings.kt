package com.example.virtualmonitor

import android.content.Context
import java.security.MessageDigest
import java.util.UUID
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.json.JSONArray
import org.json.JSONObject

enum class Mode { WIFI, USB }

/** Устройство-источник, которому мы разрешили показывать экран на этом мониторе. */
data class TrustedSource(val id: String, val name: String, val token: String)

/** Сопряжённый монитор: к нему можно подключаться одним нажатием, в том числе удалённо. */
data class PairedDevice(
    val id: String,
    val name: String,
    val type: String,
    val token: String,
    val lastIp: String,
    val port: Int,
    val remote: String,
)

data class SettingsState(
    val mode: Mode = Mode.WIFI,
    val resIndex: Int = 1,
    val fps: Int = 60,
    val qualityIndex: Int = 1,
    val touchControl: Boolean = true,
    val keepScreenOn: Boolean = true,
    val showStats: Boolean = false,
    val autostart: Boolean = true,
    val orientation: Int = 0,
    val trusted: List<TrustedSource> = emptyList(),
    val paired: List<PairedDevice> = emptyList(),
)

object Options {
    val resolutions = listOf(1280 to 720, 1920 to 1080, 2560 to 1440)
    val resolutionNames = resolutions.map { "${it.first} × ${it.second}" }
    val fpsList = listOf(30, 60)
    val fpsNames = fpsList.map { "$it Гц" }
    val qualityNames = listOf("Экономия трафика", "Стандартный", "Высокое качество")
    val qualityValues = listOf(45, 70, 88)
    val orientationNames = listOf("Авто (по картинке)", "Альбомная", "Книжная")
}

class SettingsStore private constructor(context: Context) {
    companion object {
        @Volatile private var inst: SettingsStore? = null

        fun get(context: Context): SettingsStore =
            inst ?: synchronized(this) {
                inst ?: SettingsStore(context.applicationContext).also { inst = it }
            }
    }

    private val sp = context.getSharedPreferences("settings", Context.MODE_PRIVATE)

    /** Постоянный идентификатор этого устройства (по нему узнают сопряжённые устройства). */
    val deviceId: String = sp.getString("device_id", null)
        ?: UUID.randomUUID().toString().also { sp.edit().putString("device_id", it).apply() }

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
            autostart = sp.getBoolean("autostart", true),
            orientation = sp.getInt("orientation", 0).coerceIn(0, Options.orientationNames.lastIndex),
            trusted = parseTrusted(sp.getString("trusted2", null)),
            paired = parsePaired(sp.getString("paired2", null)),
        )
    }

    private fun parseTrusted(json: String?): List<TrustedSource> {
        if (json.isNullOrBlank()) return emptyList()
        return try {
            val arr = JSONArray(json)
            (0 until arr.length()).map {
                val o = arr.getJSONObject(it)
                TrustedSource(o.getString("id"), o.optString("name"), o.getString("token"))
            }
        } catch (e: Exception) {
            emptyList()
        }
    }

    private fun parsePaired(json: String?): List<PairedDevice> {
        if (json.isNullOrBlank()) return emptyList()
        return try {
            val arr = JSONArray(json)
            (0 until arr.length()).map {
                val o = arr.getJSONObject(it)
                PairedDevice(
                    id = o.getString("id"),
                    name = o.optString("name"),
                    type = o.optString("type", "phone"),
                    token = o.optString("token"),
                    lastIp = o.optString("lastIp"),
                    port = o.optInt("port", MonitorServer.PORT),
                    remote = o.optString("remote"),
                )
            }
        } catch (e: Exception) {
            emptyList()
        }
    }

    @Synchronized
    fun update(block: (SettingsState) -> SettingsState) {
        val n = block(_state.value)
        _state.value = n
        val trusted = JSONArray()
        n.trusted.forEach {
            trusted.put(JSONObject().put("id", it.id).put("name", it.name).put("token", it.token))
        }
        val paired = JSONArray()
        n.paired.forEach {
            paired.put(
                JSONObject().put("id", it.id).put("name", it.name).put("type", it.type)
                    .put("token", it.token).put("lastIp", it.lastIp).put("port", it.port)
                    .put("remote", it.remote),
            )
        }
        sp.edit()
            .putString("mode", if (n.mode == Mode.USB) "usb" else "wifi")
            .putInt("res", n.resIndex)
            .putInt("fps", n.fps)
            .putInt("quality", n.qualityIndex)
            .putBoolean("touch", n.touchControl)
            .putBoolean("awake", n.keepScreenOn)
            .putBoolean("stats", n.showStats)
            .putBoolean("autostart", n.autostart)
            .putInt("orientation", n.orientation)
            .putString("trusted2", trusted.toString())
            .putString("paired2", paired.toString())
            .apply()
    }

    fun reset() = update { SettingsState(trusted = it.trusted, paired = it.paired) }

    /** Проверка пары «id + токен» источника (сравнение за постоянное время). */
    fun isTrusted(id: String, token: String): Boolean {
        if (id.isBlank() || token.isBlank()) return false
        val t = _state.value.trusted.firstOrNull { it.id == id } ?: return false
        return MessageDigest.isEqual(t.token.toByteArray(), token.toByteArray())
    }

    fun addTrusted(id: String, name: String, token: String) =
        update { s -> s.copy(trusted = s.trusted.filter { it.id != id } + TrustedSource(id, name, token)) }

    fun clearTrusted() = update { it.copy(trusted = emptyList()) }

    fun upsertPaired(p: PairedDevice) =
        update { s -> s.copy(paired = s.paired.filter { it.id != p.id } + p) }

    fun removePaired(id: String) = update { s -> s.copy(paired = s.paired.filter { it.id != id }) }

    fun setRemote(id: String, remote: String) =
        update { s -> s.copy(paired = s.paired.map { if (it.id == id) it.copy(remote = remote.trim()) else it }) }
}

/** Адреса для подключения к сопряжённому устройству: найденный в сети, последний известный, удалённый. */
fun targetsFor(p: PairedDevice, found: List<FoundMonitor>): List<String> {
    val l = mutableListOf<String>()
    found.firstOrNull { it.id == p.id }?.let { l += "${it.ip}:${it.port}" }
    if (p.lastIp.isNotBlank()) l += "${p.lastIp}:${p.port}"
    if (p.remote.isNotBlank()) l += if (p.remote.contains(":")) p.remote else "${p.remote}:${p.port}"
    return l.distinct()
}
