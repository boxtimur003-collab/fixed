package com.example.virtualmonitor

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat

class MainActivity : ComponentActivity() {
    private val notifPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val store = SettingsStore.get(applicationContext)
        handleLaunch(intent, store)
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            notifPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
        val name = deviceName(applicationContext)
        setContent {
            VirtualMonitorTheme {
                App(store, name)
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleLaunch(intent, SettingsStore.get(applicationContext))
    }

    /** Запуск «по звонку» (подключение ПК, команда adb): включаем экран и поднимаем монитор. */
    private fun handleLaunch(i: Intent?, store: SettingsStore) {
        val wake = i?.getBooleanExtra("wake", false) == true
        val startMonitor = i?.getBooleanExtra("start_monitor", false) == true
        if (wake || startMonitor) {
            if (Build.VERSION.SDK_INT >= 27) {
                setShowWhenLocked(true)
                setTurnScreenOn(true)
            }
        }
        if (startMonitor || store.state.value.autostart) MonitorService.start(this)
    }

    override fun onStart() {
        super.onStart()
        Waker.uiVisible = true
        Waker.clear(this)
    }

    override fun onStop() {
        Waker.uiVisible = false
        super.onStop()
    }

    override fun onDestroy() {
        if (isFinishing && !SettingsStore.get(applicationContext).state.value.autostart) {
            MonitorService.stop(this)
        }
        super.onDestroy()
    }
}
