package com.example.virtualmonitor

import android.content.Context
import android.graphics.BitmapFactory
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONObject

data class PendingRequest(val pcName: String, val ip: String)

data class ServerState(
    val running: Boolean = false,
    val connected: Boolean = false,
    val peer: String = "",
    val fps: Int = 0,
    val frameW: Int = 0,
    val frameH: Int = 0,
    val error: String? = null,
    val pending: PendingRequest? = null,
)

/**
 * Протокол v2.
 *
 * Обнаружение (UDP, порт 5556): телефон раз в 2 с рассылает broadcast
 *   {"app":"pm","v":2,"name":"<имя телефона>","port":5555}
 *
 * Подключение (TCP, порт 5555):
 *   источник -> монитор: "PM2 <имя>\t<id источника>\t<токен>\n"  (id и токен необязательны)
 *   монитор проверяет токен сопряжения; если его нет или он неверный, показывает запрос.
 *   монитор -> источник:  {"width":..,"height":..,"fps":..,"quality":..,"id":..,"name":..,"type":..,"token":..}\n
 *                        (token приходит только при «Запомнить», иначе "DENIED\n")
 *   ПК  -> телефон: кадры: 4 байта длины (big-endian) + JPEG; длина 0 = keep-alive
 *   телефон -> ПК:  события строками JSON:
 *       {"t":"click","x":0..1,"y":0..1,"b":"left|right"}
 *       {"t":"down"|"move"|"up","x":..,"y":..}   (перетаскивание)
 */
object MonitorServer {
    const val PORT = 5555
    const val DISCOVERY_PORT = 5556

    private val _state = MutableStateFlow(ServerState())
    val state: StateFlow<ServerState> = _state

    private val _frame = MutableStateFlow<ImageBitmap?>(null)
    val frame: StateFlow<ImageBitmap?> = _frame

    private var serverScope: CoroutineScope? = null
    @Volatile private var serverSocket: ServerSocket? = null
    @Volatile private var currentClient: Socket? = null
    @Volatile private var outbox: Channel<String>? = null
    private val decisions = LinkedBlockingQueue<Int>()
    @Volatile private var myName: String = "Телефон"

    fun start(context: Context, deviceName: String, store: SettingsStore) {
        if (_state.value.running) return
        val app = context.applicationContext
        val s = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        serverScope = s
        myName = deviceName
        _state.value = ServerState(running = true)
        s.launch { announceLoop(s, deviceName, store.deviceId) }
        s.launch { acceptLoop(s, app, store) }
    }

    fun stop() {
        _state.value = ServerState()
        decisions.offer(0)
        serverScope?.cancel()
        serverScope = null
        runCatching { currentClient?.close() }
        runCatching { serverSocket?.close() }
        currentClient = null
        serverSocket = null
        outbox = null
        _frame.value = null
    }

    /** Ответ пользователя на запрос подключения ПК. */
    fun answer(allow: Boolean, always: Boolean) {
        decisions.offer(if (!allow) 0 else if (always) 2 else 1)
    }

    fun sendTap(x: Float, y: Float, button: String) {
        outbox?.trySend("{\"t\":\"click\",\"x\":$x,\"y\":$y,\"b\":\"$button\"}")
    }

    fun sendPointer(type: String, x: Float, y: Float) {
        outbox?.trySend("{\"t\":\"$type\",\"x\":$x,\"y\":$y}")
    }

    // ───────────── Обнаружение: телефон объявляет себя в сети ─────────────

    private suspend fun announceLoop(scope: CoroutineScope, deviceName: String, deviceId: String) {
        try {
            DatagramSocket().use { sock ->
                sock.broadcast = true
                val safe = deviceName.replace("\\", "\\\\").replace("\"", "\\\"")
                val payload = "{\"app\":\"pm\",\"v\":3,\"id\":\"$deviceId\",\"name\":\"$safe\",\"port\":$PORT,\"type\":\"phone\"}".toByteArray()
                while (scope.isActive) {
                    for (addr in broadcastAddresses()) {
                        try {
                            sock.send(DatagramPacket(payload, payload.size, addr, DISCOVERY_PORT))
                        } catch (e: Exception) {
                            // сеть может быть недоступна, пробуем снова через 2 секунды
                        }
                    }
                    delay(2000)
                }
            }
        } catch (e: Exception) {
            // объявление не критично: подключиться можно и по IP
        }
    }

    // ───────────── Подключение ПК ─────────────

    private fun acceptLoop(scope: CoroutineScope, app: Context, store: SettingsStore) {
        try {
            val ss = ServerSocket()
            ss.reuseAddress = true
            ss.bind(InetSocketAddress(PORT))
            serverSocket = ss
            while (scope.isActive) {
                val client = ss.accept()
                currentClient = client
                handleClient(scope, client, app, store)
            }
        } catch (e: Exception) {
            if (_state.value.running) {
                _state.update { it.copy(error = e.message ?: e.javaClass.simpleName) }
            }
        }
    }

    private fun handleClient(
        scope: CoroutineScope,
        client: Socket,
        app: Context,
        store: SettingsStore,
    ) {
        val frames = Channel<ByteArray>(1, BufferOverflow.DROP_OLDEST)
        val box = Channel<String>(Channel.UNLIMITED)
        var decoder: Job? = null
        var sender: Job? = null
        try {
            client.tcpNoDelay = true
            client.soTimeout = 10_000
            val input = DataInputStream(BufferedInputStream(client.getInputStream(), 1 shl 16))
            val output = client.getOutputStream()

            val hello = readLine(input)
            if (!hello.startsWith("PM2 ")) {
                output.write("ERR\n".toByteArray())
                output.flush()
                return
            }
            val parts = hello.substring(4).split("\t")
            val pcName = parts[0].trim().take(64).ifBlank { "ПК" }
            val srcId = parts.getOrElse(1) { "" }.trim().take(64)
            val srcToken = parts.getOrElse(2) { "" }.trim().take(128)
            val ip = client.inetAddress?.hostAddress ?: ""

            // Сопряжённое устройство (верный id + токен) подключается без запроса
            var allowed = store.isTrusted(srcId, srcToken)
            var newToken: String? = null
            if (!allowed) {
                decisions.clear()
                _state.update { it.copy(pending = PendingRequest(pcName, ip)) }
                Waker.wake(app, "Запрос на подключение", "«$pcName» хочет показать свой экран на этом устройстве")
                val d = decisions.poll(30, TimeUnit.SECONDS) ?: 0
                _state.update { it.copy(pending = null) }
                if (d == 2 && srcId.isNotEmpty()) {
                    newToken = randomToken()
                    store.addTrusted(srcId, pcName, newToken)
                }
                allowed = d >= 1
            } else {
                Waker.wake(app, "Монитор подключён", "«$pcName» показывает экран на этом устройстве")
            }
            if (!allowed) {
                output.write("DENIED\n".toByteArray())
                output.flush()
                return
            }

            val cfg = store.state.value
            val (w, h) = Options.resolutions[cfg.resIndex]
            val quality = Options.qualityValues[cfg.qualityIndex]
            val reply = JSONObject()
                .put("width", w).put("height", h).put("fps", cfg.fps).put("quality", quality)
                .put("id", store.deviceId).put("name", myName).put("type", "phone")
            if (newToken != null) reply.put("token", newToken)
            output.write((reply.toString() + "\n").toByteArray())
            output.flush()

            outbox = box
            sender = scope.launch {
                for (line in box) {
                    try {
                        output.write((line + "\n").toByteArray())
                        output.flush()
                    } catch (e: IOException) {
                        break
                    }
                }
            }
            _state.update { it.copy(connected = true, peer = pcName, error = null) }
            decoder = scope.launch { decodeLoop(frames) }

            client.soTimeout = 15_000
            while (scope.isActive) {
                val len = input.readInt()
                if (len < 0 || len > 20_000_000) throw IOException("bad frame length")
                if (len == 0) continue
                val buf = ByteArray(len)
                input.readFully(buf)
                frames.trySend(buf)
            }
        } catch (e: Exception) {
            // клиент отключился или ошибка соединения
        } finally {
            outbox = null
            box.close()
            sender?.cancel()
            decoder?.cancel()
            frames.close()
            runCatching { client.close() }
            currentClient = null
            _state.update { it.copy(connected = false, fps = 0, peer = "", pending = null) }
            _frame.value = null
        }
    }

    private suspend fun decodeLoop(frames: Channel<ByteArray>) {
        var count = 0
        var t0 = System.nanoTime()
        for (bytes in frames) {
            val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: continue
            _frame.value = bmp.asImageBitmap()
            count++
            val now = System.nanoTime()
            if (now - t0 >= 1_000_000_000L) {
                val fps = count
                _state.update { it.copy(fps = fps, frameW = bmp.width, frameH = bmp.height) }
                count = 0
                t0 = now
            }
        }
    }

    private fun readLine(input: InputStream): String {
        val bos = ByteArrayOutputStream()
        while (bos.size() < 1024) {
            val b = input.read()
            if (b < 0) throw EOFException()
            if (b == '\n'.code) return bos.toString("UTF-8").trim()
            bos.write(b)
        }
        throw IOException("line too long")
    }
}

fun broadcastAddresses(): List<InetAddress> {
    val list = mutableListOf<InetAddress>()
    try {
        list.add(InetAddress.getByName("255.255.255.255"))
    } catch (e: Exception) {
        // игнорируем
    }
    try {
        for (ni in NetworkInterface.getNetworkInterfaces().toList()) {
            if (!ni.isUp || ni.isLoopback) continue
            for (ia in ni.interfaceAddresses) {
                val b = ia.broadcast
                if (b != null) list.add(b)
            }
        }
    } catch (e: Exception) {
        // игнорируем
    }
    return list.distinct()
}

fun localAddresses(): List<String> = try {
    NetworkInterface.getNetworkInterfaces().toList()
        .filter { it.isUp && !it.isLoopback }
        .flatMap { it.inetAddresses.toList() }
        .filter { it is Inet4Address && !it.isLoopbackAddress && !it.isLinkLocalAddress }
        .sortedBy { if (it.isSiteLocalAddress) 0 else 1 }
        .mapNotNull { it.hostAddress }
} catch (e: Exception) {
    emptyList()
}
