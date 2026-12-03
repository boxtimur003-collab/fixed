package com.example.virtualmonitor

import android.os.Build
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val store = SettingsStore(applicationContext)
        val rawName: String? = try {
            Settings.Global.getString(contentResolver, "device_name")
        } catch (e: Exception) {
            null
        }
        val deviceName = rawName ?: Build.MODEL
        setContent {
            VirtualMonitorTheme {
                App(store, deviceName)
            }
        }
    }

    override fun onDestroy() {
        if (isFinishing) MonitorServer.stop()
        super.onDestroy()
    }
}
