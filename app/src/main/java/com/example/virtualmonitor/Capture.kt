package com.example.virtualmonitor

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.util.DisplayMetrics
import android.view.WindowManager
import androidx.core.content.ContextCompat
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.net.InetSocketAddress
import java.net.Socket
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import org.json.JSONObject

enum class SourcePhase { IDLE, CONNECTING, WAITING, STREAMING, DENIED, ERROR, ENDED }

data class SourceUi(
    val phase: SourcePhase = SourcePhase.IDLE,
    val message: String = "",
    val fps: Int = 0,
)

/** Состояние трансляции экрана этого телефона на другой монитор (роль «Это экран»). */
object SourceState {
    private val _state = MutableStateFlow(SourceUi())
    val state: StateFlow<SourceUi> = _state

    fun set(phase: SourcePhase, message: String = "") {
        _state.value = SourceUi(phase, message, 0)
    }

    fun fps(n: Int) {
        _state.update { it.copy(fps = n) }
    }

    fun reset() {
        _state.value = SourceUi()
    }
}

/**
 * @param targets адреса «хост:порт» по порядку: пробуем каждый, пока один не ответит
 * @param monitorId id сопряжённого монитора (пусто, если подключаемся впервые)
 * @param token токен сопряжения (пусто, если подключаемся впервые)
 */
fun startCapture(
    context: Context,
    code: Int,
    data: Intent,
    targets: List<String>,
    monitorId: String,
    token: String,
    name: String,
) {
    SourceState.set(SourcePhase.CONNECTING, targets.firstOrNull() ?: "")
    val i = Intent(context, CaptureService::class.java)
        .setAction(CaptureService.ACTION_START)
        .putExtra("code", code)
        .putExtra("data", data)
        .putStringArrayListExtra("targets", ArrayList(targets))
        .putExtra("monitorId", monitorId)
        .putExtra("token", token)
        .putExtra("name", name)
    ContextCompat.startForegroundService(context, i)
}

fun stopCapture(context: Context) {
    context.stopService(Intent(context, CaptureService::class.java))
    SourceState.reset()
}

fun readProtoLine(input: InputStream): String {
    val bos = ByteArrayOutputStream()
    while (bos.size() < 1024) {
        val b = input.read()
        if (b < 0) throw EOFException()
        if (b == '\n'.code) return bos.toString("UTF-8").trim()
        bos.write(b)
    }
    throw IOException("line too long")
}

/**
 * Захватывает экран телефона (MediaProjection) и отправляет JPEG-кадры на выбранный монитор
 * по тому же протоколу, что и программа для ПК.
 */
class CaptureService : Service() {
    companion object {
        const val ACTION_START = "com.example.virtualmonitor.START"
        private const val CHANNEL = "capture"
        private const val NOTIF_ID = 42
    }

    @Volatile private var running = false
    @Volatile private var stoppedByUser = false
    @Volatile private var sock: Socket? = null
    private var projection: MediaProjection? = null
    private var display: VirtualDisplay? = null
    private var reader: ImageReader? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent == null || intent.action != ACTION_START) {
            stopSelf()
            return START_NOT_STICKY
        }
        goForeground()
        if (running) return START_NOT_STICKY

        val code = intent.getIntExtra("code", 0)
        @Suppress("DEPRECATION")
        val data = intent.getParcelableExtra<Intent>("data")
        val targets = intent.getStringArrayListExtra("targets") ?: arrayListOf()
        val monitorId = intent.getStringExtra("monitorId") ?: ""
        val token = intent.getStringExtra("token") ?: ""
        val name = intent.getStringExtra("name") ?: Build.MODEL
        if (data == null || targets.isEmpty()) {
            SourceState.set(SourcePhase.ERROR, "Нет разрешения на захват экрана")
            stopSelf()
            return START_NOT_STICKY
        }

        running = true
        stoppedByUser = false
        Thread {
            try {
                stream(code, data, targets, monitorId, token, name)
                if (!stoppedByUser && SourceState.state.value.phase == SourcePhase.STREAMING) {
                    SourceState.set(SourcePhase.ENDED, "Соединение закрыто")
                }
            } catch (e: Exception) {
                if (!stoppedByUser) {
                    SourceState.set(SourcePhase.ERROR, e.message ?: e.javaClass.simpleName)
                }
            } finally {
                release()
                running = false
                stopSelf()
            }
        }.start()
        return START_NOT_STICKY
    }

    private fun goForeground() {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL, "Трансляция экрана", NotificationManager.IMPORTANCE_LOW),
        )
        val n = Notification.Builder(this, CHANNEL)
            .setContentTitle("Виртуальный монитор")
            .setContentText("Экран телефона показывается на другом мониторе")
            .setSmallIcon(android.R.drawable.ic_menu_share)
            .setOngoing(true)
            .build()
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        } else {
            startForeground(NOTIF_ID, n)
        }
    }

    private fun realMetrics(): DisplayMetrics {
        val dm = DisplayMetrics()
        @Suppress("DEPRECATION")
        (getSystemService(Context.WINDOW_SERVICE) as WindowManager).defaultDisplay.getRealMetrics(dm)
        return dm
    }

    /** Размер кадра с учётом текущей ориентации экрана и ограничения монитора. */
    private fun calcSize(dm: DisplayMetrics, maxW: Int, maxH: Int): Pair<Int, Int> {
        val longEdge = maxOf(dm.widthPixels, dm.heightPixels).toFloat()
        val shortEdge = minOf(dm.widthPixels, dm.heightPixels).toFloat()
        val scale = minOf(1f, maxOf(maxW, maxH) / longEdge, minOf(maxW, maxH) / shortEdge)
        val w = ((dm.widthPixels * scale).toInt() / 2) * 2
        val h = ((dm.heightPixels * scale).toInt() / 2) * 2
        return Pair(maxOf(w, 2), maxOf(h, 2))
    }

    private fun connectAny(targets: List<String>): Triple<Socket, String, Int> {
        var lastError: Exception? = null
        for ((i, t) in targets.withIndex()) {
            if (stoppedByUser) throw IOException("Остановлено")
            val idx = t.lastIndexOf(':')
            val host = if (idx > 0) t.substring(0, idx) else t
            val port = if (idx > 0) t.substring(idx + 1).toIntOrNull() ?: MonitorServer.PORT else MonitorServer.PORT
            SourceState.set(SourcePhase.CONNECTING, "$host:$port")
            val s = Socket()
            sock = s
            try {
                s.connect(InetSocketAddress(host, port), if (i == targets.lastIndex) 8000 else 3500)
                return Triple(s, host, port)
            } catch (e: Exception) {
                runCatching { s.close() }
                lastError = e
            }
        }
        val why = lastError?.message?.let { " ($it)" } ?: ""
        throw IOException("Не удалось подключиться. Проверьте, что на втором устройстве включён монитор.$why")
    }

    private fun stream(code: Int, data: Intent, targets: List<String>, monitorId: String, token: String, name: String) {
        val store = SettingsStore.get(applicationContext)
        val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val mp = mpm.getMediaProjection(code, data) ?: throw IOException("Не удалось получить доступ к экрану")
        projection = mp
        mp.registerCallback(
            object : MediaProjection.Callback() {
                override fun onStop() {
                    running = false
                }
            },
            Handler(Looper.getMainLooper()),
        )

        val (s, host, port) = connectAny(targets)
        s.tcpNoDelay = true
        val input = DataInputStream(BufferedInputStream(s.getInputStream()))
        val out = DataOutputStream(BufferedOutputStream(s.getOutputStream()))
        val safeName = name.replace('\t', ' ').replace('\n', ' ')
        out.write("PM2 $safeName\t${store.deviceId}\t$token\n".toByteArray(Charsets.UTF_8))
        out.flush()

        SourceState.set(SourcePhase.WAITING, "Подтвердите подключение на мониторе")
        s.soTimeout = 40_000
        val reply = readProtoLine(input)
        if (reply == "DENIED") {
            SourceState.set(SourcePhase.DENIED, "Монитор отклонил подключение")
            return
        }
        if (!reply.startsWith("{")) throw IOException("Неожиданный ответ монитора: $reply")
        val cfg = JSONObject(reply)
        s.soTimeout = 0

        // Сопряжение: монитор прислал токен («Запомнить») или мы уже были сопряжены
        val monId = cfg.optString("id", monitorId)
        val newToken = cfg.optString("token", "")
        val existing = store.state.value.paired.firstOrNull { it.id == monId }
        if (monId.isNotEmpty() && (newToken.isNotEmpty() || existing != null)) {
            val keepIp = existing != null && existing.remote.isNotBlank() && existing.remote.startsWith(host)
            store.upsertPaired(
                PairedDevice(
                    id = monId,
                    name = cfg.optString("name", existing?.name ?: host),
                    type = cfg.optString("type", existing?.type ?: "phone"),
                    token = if (newToken.isNotEmpty()) newToken else existing?.token ?: "",
                    lastIp = if (keepIp) existing!!.lastIp else host,
                    port = if (keepIp) existing!!.port else port,
                    remote = existing?.remote ?: "",
                ),
            )
        }

        val fps = cfg.optInt("fps", 30).coerceIn(5, 30)
        val quality = cfg.optInt("quality", 70).coerceIn(30, 95)
        val maxW = cfg.optInt("width", 1920)
        val maxH = cfg.optInt("height", 1080)

        var dm = realMetrics()
        var (w, h) = calcSize(dm, maxW, maxH)
        var r = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 2)
        reader = r
        display = mp.createVirtualDisplay(
            "pm-capture", w, h, dm.densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, r.surface, null, null,
        )

        // Поток, который замечает закрытие соединения монитором (события касаний телефон-источник игнорирует)
        Thread {
            try {
                while (running) readProtoLine(input)
            } catch (e: Exception) {
                running = false
            }
        }.start()

        SourceState.set(SourcePhase.STREAMING, "$host:$port")
        val bos = ByteArrayOutputStream(512 * 1024)
        val interval = 1000L / fps
        var lastSent = SystemClock.elapsedRealtime()
        var count = 0
        var tStat = lastSent
        var tRotate = lastSent
        while (running) {
            val t0 = SystemClock.elapsedRealtime()

            // Поворот экрана источника: подстраиваем виртуальный дисплей, чтобы картинка не обрезалась
            if (t0 - tRotate >= 500) {
                tRotate = t0
                val dm2 = realMetrics()
                val (nw, nh) = calcSize(dm2, maxW, maxH)
                if (nw != w || nh != h) {
                    val nr = ImageReader.newInstance(nw, nh, PixelFormat.RGBA_8888, 2)
                    display?.resize(nw, nh, dm2.densityDpi)
                    display?.surface = nr.surface
                    runCatching { r.close() }
                    r = nr
                    reader = nr
                    w = nw
                    h = nh
                    dm = dm2
                }
            }

            val img = r.acquireLatestImage()
            if (img != null) {
                val jpg = try {
                    encode(img, quality, bos)
                } finally {
                    img.close()
                }
                out.writeInt(jpg.size)
                out.write(jpg)
                out.flush()
                lastSent = t0
                count++
            } else if (t0 - lastSent > 5000) {
                out.writeInt(0)
                out.flush()
                lastSent = t0
            }
            if (t0 - tStat >= 1000) {
                SourceState.fps(count)
                count = 0
                tStat = t0
            }
            val spent = SystemClock.elapsedRealtime() - t0
            if (spent < interval) Thread.sleep(interval - spent)
        }
    }

    private fun encode(img: Image, quality: Int, bos: ByteArrayOutputStream): ByteArray {
        val plane = img.planes[0]
        val pixelStride = plane.pixelStride
        val rowPadding = plane.rowStride - pixelStride * img.width
        val padded = Bitmap.createBitmap(img.width + rowPadding / pixelStride, img.height, Bitmap.Config.ARGB_8888)
        padded.copyPixelsFromBuffer(plane.buffer)
        val bmp = if (rowPadding == 0) padded else Bitmap.createBitmap(padded, 0, 0, img.width, img.height)
        bos.reset()
        bmp.compress(Bitmap.CompressFormat.JPEG, quality, bos)
        if (bmp !== padded) bmp.recycle()
        padded.recycle()
        return bos.toByteArray()
    }

    private fun release() {
        runCatching { display?.release() }
        display = null
        runCatching { reader?.close() }
        reader = null
        runCatching { projection?.stop() }
        projection = null
        runCatching { sock?.close() }
        sock = null
    }

    override fun onDestroy() {
        stoppedByUser = true
        running = false
        release()
        super.onDestroy()
    }
}
