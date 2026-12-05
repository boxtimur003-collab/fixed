package com.example.virtualmonitor

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.provider.Settings
import androidx.core.content.ContextCompat
import java.security.SecureRandom

fun deviceName(context: Context): String {
    val raw: String? = try {
        Settings.Global.getString(context.contentResolver, "device_name")
    } catch (e: Exception) {
        null
    }
    return raw?.takeIf { it.isNotBlank() } ?: Build.MODEL
}

fun randomToken(): String {
    val b = ByteArray(24)
    SecureRandom().nextBytes(b)
    return b.joinToString("") { "%02x".format(it) }
}

/**
 * Поднимает экран приложения, когда на этот телефон пришло подключение, а приложение не открыто.
 * Пробуем сразу открыть Activity (работает, если выдано «Поверх других приложений»),
 * и всегда показываем уведомление с полноэкранным намерением (откроется на заблокированном экране).
 */
object Waker {
    @Volatile var uiVisible = false
    private const val CHANNEL = "wake"
    private const val NOTIF_ID = 77

    fun wake(context: Context, title: String, text: String) {
        if (uiVisible) return
        val intent = Intent(context, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            .putExtra("wake", true)
        try {
            context.startActivity(intent)
        } catch (e: Exception) {
            // фоновый запуск может быть запрещён системой: останется уведомление
        }
        try {
            val nm = context.getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL, "Подключения к монитору", NotificationManager.IMPORTANCE_HIGH),
            )
            val pi = PendingIntent.getActivity(
                context, 7, intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            val n = Notification.Builder(context, CHANNEL)
                .setSmallIcon(android.R.drawable.ic_menu_view)
                .setContentTitle(title)
                .setContentText(text)
                .setContentIntent(pi)
                .setFullScreenIntent(pi, true)
                .setAutoCancel(true)
                .build()
            nm.notify(NOTIF_ID, n)
        } catch (e: Exception) {
            // нет разрешения на уведомления
        }
    }

    fun clear(context: Context) {
        try {
            context.getSystemService(NotificationManager::class.java).cancel(NOTIF_ID)
        } catch (e: Exception) {
            // игнорируем
        }
    }
}

/**
 * Фоновая служба: держит монитор «включённым» (слушает порт и объявляет себя в сети),
 * даже когда приложение закрыто. ПК или другой телефон могут подключиться в любой момент.
 */
class MonitorService : Service() {
    companion object {
        const val ACTION_START = "com.example.virtualmonitor.MONITOR_START"
        private const val CHANNEL = "monitor"
        private const val NOTIF_ID = 41

        fun start(context: Context) {
            try {
                ContextCompat.startForegroundService(
                    context,
                    Intent(context, MonitorService::class.java).setAction(ACTION_START),
                )
            } catch (e: Exception) {
                // система не разрешила запуск из фона
            }
        }

        fun stop(context: Context) {
            MonitorServer.stop()
            context.stopService(Intent(context, MonitorService::class.java))
        }
    }

    private var wifiLock: WifiManager.WifiLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        try {
            goForeground()
        } catch (e: Exception) {
            stopSelf()
            return START_NOT_STICKY
        }
        val store = SettingsStore.get(applicationContext)
        MonitorServer.start(applicationContext, deviceName(applicationContext), store)
        acquireWifiLock()
        return START_STICKY
    }

    private fun goForeground() {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL, "Монитор ждёт подключения", NotificationManager.IMPORTANCE_LOW),
        )
        val open = PendingIntent.getActivity(
            this, 1, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val n = Notification.Builder(this, CHANNEL)
            .setContentTitle("Виртуальный монитор")
            .setContentText("Готов к подключению. Нажмите, чтобы открыть приложение")
            .setSmallIcon(android.R.drawable.ic_menu_view)
            .setContentIntent(open)
            .setOngoing(true)
            .build()
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIF_ID, n)
        }
    }

    @Suppress("DEPRECATION")
    private fun acquireWifiLock() {
        if (wifiLock?.isHeld == true) return
        try {
            val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            wifiLock = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "pm-wifi").apply {
                setReferenceCounted(false)
                acquire()
            }
        } catch (e: Exception) {
            // без блокировки Wi-Fi может засыпать при выключенном экране
        }
    }

    override fun onDestroy() {
        MonitorServer.stop()
        runCatching { wifiLock?.release() }
        wifiLock = null
        super.onDestroy()
    }
}

/** Запускает фоновый монитор после перезагрузки телефона (если включено в настройках). */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val a = intent.action
        if (a == Intent.ACTION_BOOT_COMPLETED || a == Intent.ACTION_MY_PACKAGE_REPLACED) {
            if (SettingsStore.get(context).state.value.autostart) MonitorService.start(context)
        }
    }
}
