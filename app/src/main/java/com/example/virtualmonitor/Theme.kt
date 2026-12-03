package com.example.virtualmonitor

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

object C {
    val bg = Color(0xFF0B1020)
    val surface = Color(0xFF131A2E)
    val surface2 = Color(0xFF1A2340)
    val border = Color(0xFF263154)
    val blue = Color(0xFF2D7BFF)
    val cyan = Color(0xFF39C8FF)
    val green = Color(0xFF1ED6A0)
    val amber = Color(0xFFFFB84D)
    val red = Color(0xFFFF6B6B)
    val text = Color(0xFFEAF0FF)
    val muted = Color(0xFF8E9BBF)
}

@Composable
fun VirtualMonitorTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = darkColorScheme(
            primary = C.blue,
            background = C.bg,
            surface = C.surface,
            onSurface = C.text,
            onBackground = C.text,
        ),
        content = content,
    )
}
