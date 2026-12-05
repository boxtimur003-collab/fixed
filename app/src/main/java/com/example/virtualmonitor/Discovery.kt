package com.example.virtualmonitor

import android.content.Context
import android.net.wifi.WifiManager
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.net.SocketTimeoutException
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONObject

data class FoundMonitor(val ip: String, val name: String, val port: Int, val type: String, val id: String = "")

/** Ищет в сети устройства с ролью «монитор» по их UDP-объявлениям (порт 5556). */
object Discovery {
    private val _found = MutableStateFlow<List<FoundMonitor>>(emptyList())
    val found: StateFlow<List<FoundMonitor>> = _found

    private val seen = ConcurrentHashMap<String, Pair<FoundMonitor, Long>>()
    private var scope: CoroutineScope? = null
    private var lock: WifiManager.MulticastLock? = null
    @Volatile private var socket: DatagramSocket? = null

    fun start(context: Context) {
        if (scope != null) return
        val s = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        scope = s
        seen.clear()
        _found.value = emptyList()
        try {
            val wifi = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            lock = wifi.createMulticastLock("pm-discovery").apply {
                setReferenceCounted(false)
                acquire()
            }
        } catch (e: Exception) {
            // без блокировки приём broadcast на части устройств может не работать
        }
        s.launch { listen(s) }
    }

    fun stop() {
        scope?.cancel()
        scope = null
        runCatching { socket?.close() }
        socket = null
        runCatching { lock?.release() }
        lock = null
        seen.clear()
        _found.value = emptyList()
    }

    private fun listen(s: CoroutineScope) {
        try {
            val sock = DatagramSocket(null)
            socket = sock
            sock.reuseAddress = true
            sock.bind(InetSocketAddress(MonitorServer.DISCOVERY_PORT))
            sock.soTimeout = 1000
            val buf = ByteArray(2048)
            while (s.isActive) {
                try {
                    val p = DatagramPacket(buf, buf.size)
                    sock.receive(p)
                    val msg = JSONObject(String(p.data, 0, p.length, Charsets.UTF_8))
                    if (msg.optString("app") == "pm") {
                        val ip = p.address.hostAddress ?: continue
                        val m = FoundMonitor(
                            ip = ip,
                            name = msg.optString("name", "Устройство"),
                            port = msg.optInt("port", MonitorServer.PORT),
                            type = msg.optString("type", "phone"),
                            id = msg.optString("id", ""),
                        )
                        seen[ip] = Pair(m, System.currentTimeMillis())
                    }
                } catch (e: SocketTimeoutException) {
                    // просто обновим список
                } catch (e: org.json.JSONException) {
                    // чужой пакет
                }
                publish()
            }
        } catch (e: Exception) {
            // порт занят или сеть недоступна
        }
    }

    private fun publish() {
        val now = System.currentTimeMillis()
        _found.value = seen.values
            .filter { now - it.second < 7000 }
            .map { it.first }
            .sortedBy { it.name }
    }
}
