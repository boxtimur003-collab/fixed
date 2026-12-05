package com.example.virtualmonitor

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.pm.ActivityInfo
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import android.media.projection.MediaProjectionManager
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Cast
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.DesktopWindows
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.LightMode
import androidx.compose.material.icons.filled.Palette
import androidx.compose.material.icons.filled.PhoneAndroid
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.RestartAlt
import androidx.compose.material.icons.filled.ScreenRotation
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Speed
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.TouchApp
import androidx.compose.material.icons.filled.Usb
import androidx.compose.material.icons.filled.VpnKey
import androidx.compose.material.icons.filled.Wifi
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.RadioButtonDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat

enum class Screen { ROLE, HOME, MODE, ACTIVE, SETTINGS, ABOUT, VIDEO, SRC_LIST, SRC_ACTIVE }

// ───────────────────────── Корневой экран и навигация ─────────────────────────

@Composable
fun App(store: SettingsStore, deviceName: String) {
    val settings by store.state.collectAsState()
    val server by MonitorServer.state.collectAsState()
    var screen by remember { mutableStateOf(Screen.ROLE) }
    val view = LocalView.current
    val context = LocalContext.current
    val found by Discovery.found.collectAsState()
    val src by SourceState.state.collectAsState()

    // Поиск мониторов в сети нужен только на экране выбора монитора
    val listing = screen == Screen.SRC_LIST
    DisposableEffect(listing) {
        if (listing) Discovery.start(context)
        onDispose { if (listing) Discovery.stop() }
    }

    var pendingPlan by remember { mutableStateOf<ConnectPlan?>(null) }
    val captureLauncher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { res ->
        val t = pendingPlan
        val data = res.data
        if (t != null && res.resultCode == Activity.RESULT_OK && data != null) {
            startCapture(context, res.resultCode, data, t.targets, t.monitorId, t.token, deviceName)
            screen = Screen.SRC_ACTIVE
        }
        pendingPlan = null
    }
    fun connectPlan(plan: ConnectPlan) {
        pendingPlan = plan
        val mpm = context.getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        captureLauncher.launch(mpm.createScreenCaptureIntent())
    }

    SideEffect { view.keepScreenOn = settings.keepScreenOn && server.running }

    // Когда ПК подключился — сразу показываем экран на весь дисплей (в том числе если приложение открылось само)
    LaunchedEffect(server.connected) {
        if (server.connected) {
            if (screen != Screen.SRC_LIST && screen != Screen.SRC_ACTIVE) screen = Screen.VIDEO
        } else if (screen == Screen.VIDEO) {
            screen = Screen.ACTIVE
        }
    }

    fun startServer() = MonitorService.start(context)
    // Явная остановка по кнопке «Остановить»
    fun stopServer() = MonitorService.stop(context)
    // Выход с экрана монитора: в режиме «всегда в фоне» монитор продолжает работать
    fun releaseServer() {
        if (!settings.autostart) MonitorService.stop(context)
    }

    BackHandler(enabled = screen != Screen.ROLE) {
        when (screen) {
            Screen.VIDEO -> screen = Screen.ACTIVE
            Screen.ACTIVE -> {
                releaseServer()
                screen = Screen.HOME
            }
            Screen.HOME -> {
                releaseServer()
                screen = Screen.ROLE
            }
            Screen.SRC_ACTIVE -> {
                stopCapture(context)
                screen = Screen.SRC_LIST
            }
            Screen.SRC_LIST -> screen = Screen.ROLE
            else -> screen = Screen.HOME
        }
    }

    Surface(color = C.bg, contentColor = C.text, modifier = Modifier.fillMaxSize()) {
        when (screen) {
            Screen.HOME, Screen.SETTINGS, Screen.ABOUT -> MainScaffold(screen, { screen = it }) {
                when (screen) {
                    Screen.SETTINGS -> SettingsScreen(settings, store)
                    Screen.ABOUT -> AboutScreen()
                    else -> HomeScreen(
                        server = server,
                        onStart = { screen = if (server.running) Screen.ACTIVE else Screen.MODE },
                        onUsb = {
                            store.update { it.copy(mode = Mode.USB) }
                            startServer()
                            screen = Screen.ACTIVE
                        },
                        onSettings = { screen = Screen.SETTINGS },
                        onRole = {
                            releaseServer()
                            screen = Screen.ROLE
                        },
                    )
                }
            }
            Screen.MODE -> ModeScreen(
                settings = settings,
                onBack = { screen = Screen.HOME },
                onSelect = { m -> store.update { it.copy(mode = m) } },
                onNext = {
                    startServer()
                    screen = Screen.ACTIVE
                },
            )
            Screen.ACTIVE -> ActiveScreen(
                settings = settings,
                server = server,
                onStop = {
                    stopServer()
                    screen = Screen.HOME
                },
                onOpen = { screen = Screen.VIDEO },
            )
            Screen.VIDEO -> VideoScreen(settings, server)
            Screen.ROLE -> RoleScreen(
                onMonitor = { screen = Screen.HOME },
                onSource = { screen = Screen.SRC_LIST },
            )
            Screen.SRC_LIST -> SourceListScreen(
                found = found,
                paired = settings.paired,
                onBack = { screen = Screen.ROLE },
                onConnect = { plan -> connectPlan(plan) },
                onForget = { id -> store.removePaired(id) },
                onRemote = { id, addr -> store.setRemote(id, addr) },
            )
            Screen.SRC_ACTIVE -> SourceActiveScreen(
                ui = src,
                onStop = {
                    stopCapture(context)
                    screen = Screen.SRC_LIST
                },
            )
        }

        server.pending?.let { p ->
            AlertDialog(
                onDismissRequest = { MonitorServer.answer(false, false) },
                containerColor = C.surface,
                titleContentColor = C.text,
                textContentColor = C.muted,
                title = { Text("Запрос на подключение") },
                text = {
                    Text(
                        "Устройство «${p.pcName}» (${p.ip}) хочет показать свой экран на этом телефоне. " +
                            "«Запомнить» — сопрячь устройства: дальше подключение без запросов.",
                    )
                },
                confirmButton = {
                    Row {
                        TextButton(onClick = { MonitorServer.answer(true, true) }) { Text("Запомнить", color = C.muted) }
                        TextButton(onClick = { MonitorServer.answer(true, false) }) { Text("Разрешить", color = C.blue) }
                    }
                },
                dismissButton = {
                    TextButton(onClick = { MonitorServer.answer(false, false) }) { Text("Отклонить", color = C.red) }
                },
            )
        }
    }
}

@Composable
fun MainScaffold(current: Screen, onNav: (Screen) -> Unit, content: @Composable () -> Unit) {
    Column(Modifier.fillMaxSize()) {
        Box(Modifier.weight(1f)) { content() }
        NavigationBar(containerColor = C.surface) {
            NavItem(current == Screen.HOME, Icons.Filled.Home, "Главная") { onNav(Screen.HOME) }
            NavItem(current == Screen.SETTINGS, Icons.Filled.Settings, "Настройки") { onNav(Screen.SETTINGS) }
            NavItem(current == Screen.ABOUT, Icons.Filled.Info, "О приложении") { onNav(Screen.ABOUT) }
        }
    }
}

@Composable
fun RowScope.NavItem(selected: Boolean, icon: ImageVector, label: String, onClick: () -> Unit) {
    NavigationBarItem(
        selected = selected,
        onClick = onClick,
        icon = { Icon(icon, label) },
        label = { Text(label, fontSize = 11.sp) },
        colors = NavigationBarItemDefaults.colors(
            selectedIconColor = C.blue,
            selectedTextColor = C.blue,
            indicatorColor = C.surface2,
            unselectedIconColor = C.muted,
            unselectedTextColor = C.muted,
        ),
    )
}

// ───────────────────────── Общие компоненты ─────────────────────────

@Composable
fun AppCard(
    modifier: Modifier = Modifier,
    selected: Boolean = false,
    padding: Dp = 16.dp,
    onClick: (() -> Unit)? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    val shape = RoundedCornerShape(18.dp)
    var m = modifier
        .fillMaxWidth()
        .clip(shape)
        .background(C.surface, shape)
        .border(1.dp, if (selected) C.blue else C.border, shape)
    if (onClick != null) m = m.clickable(onClick = onClick)
    Column(m.padding(padding), content = content)
}

@Composable
fun PrimaryButton(text: String, icon: ImageVector? = null, onClick: () -> Unit) {
    Button(
        onClick = onClick,
        modifier = Modifier.fillMaxWidth().height(56.dp),
        shape = RoundedCornerShape(18.dp),
        colors = ButtonDefaults.buttonColors(containerColor = C.blue, contentColor = Color.White),
    ) {
        if (icon != null) {
            Icon(icon, null)
            Spacer(Modifier.width(8.dp))
        }
        Text(text, fontWeight = FontWeight.SemiBold, fontSize = 16.sp)
    }
}

@Composable
fun OutlineButton(text: String, icon: ImageVector? = null, onClick: () -> Unit) {
    OutlinedButton(
        onClick = onClick,
        modifier = Modifier.fillMaxWidth().height(56.dp),
        shape = RoundedCornerShape(18.dp),
        border = BorderStroke(1.dp, C.border),
        colors = ButtonDefaults.outlinedButtonColors(contentColor = C.text),
    ) {
        if (icon != null) {
            Icon(icon, null)
            Spacer(Modifier.width(8.dp))
        }
        Text(text, fontWeight = FontWeight.Medium, fontSize = 15.sp)
    }
}

@Composable
fun SectionTitle(text: String) {
    Text(
        text,
        fontSize = 16.sp,
        fontWeight = FontWeight.SemiBold,
        modifier = Modifier.padding(top = 20.dp, bottom = 10.dp),
    )
}

@Composable
fun InfoRow(label: String, value: String) {
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(label, color = C.muted, modifier = Modifier.weight(1f))
        Text(value, fontWeight = FontWeight.Medium)
    }
}

@Composable
fun ModeCard(icon: ImageVector, title: String, subtitle: String, selected: Boolean, onClick: () -> Unit) {
    AppCard(selected = selected, onClick = onClick) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(icon, null, tint = C.blue, modifier = Modifier.size(36.dp))
            Spacer(Modifier.width(14.dp))
            Column(Modifier.weight(1f)) {
                Text(title, fontWeight = FontWeight.SemiBold, fontSize = 17.sp)
                Text(subtitle, color = C.muted, fontSize = 13.sp)
            }
            RadioButton(
                selected = selected,
                onClick = null,
                colors = RadioButtonDefaults.colors(selectedColor = C.blue, unselectedColor = C.muted),
            )
        }
    }
}

@Composable
fun DropdownRow(icon: ImageVector, title: String, options: List<String>, selected: Int, onSelect: (Int) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box {
        Row(
            Modifier.fillMaxWidth().clickable { open = true }.padding(horizontal = 16.dp, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(icon, null, tint = C.muted)
            Spacer(Modifier.width(12.dp))
            Text(title, Modifier.weight(1f))
            Text(options.getOrElse(selected) { "" }, fontWeight = FontWeight.Medium)
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            options.forEachIndexed { i, o ->
                DropdownMenuItem(text = { Text(o) }, onClick = {
                    onSelect(i)
                    open = false
                })
            }
        }
    }
}

@Composable
fun SwitchRow(icon: ImageVector, title: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(icon, null, tint = C.muted)
        Spacer(Modifier.width(12.dp))
        Text(title, Modifier.weight(1f))
        Switch(
            checked = checked,
            onCheckedChange = onChange,
            colors = SwitchDefaults.colors(checkedTrackColor = C.blue, checkedThumbColor = Color.White),
        )
    }
}

// ───────────────────────── Главный экран ─────────────────────────

@Composable
fun HomeScreen(
    server: ServerState,
    onStart: () -> Unit,
    onUsb: () -> Unit,
    onSettings: () -> Unit,
    onRole: () -> Unit,
) {
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 20.dp, vertical = 12.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = onRole) { Text("← Сменить роль", color = C.muted) }
            Spacer(Modifier.weight(1f))
            IconButton(onClick = onSettings) { Icon(Icons.Filled.Settings, "Настройки", tint = C.muted) }
        }
        Spacer(Modifier.height(8.dp))
        Box(Modifier.size(220.dp, 170.dp), contentAlignment = Alignment.Center) {
            Icon(
                Icons.Filled.DesktopWindows, null, tint = C.blue,
                modifier = Modifier.size(150.dp).align(Alignment.CenterStart),
            )
            Icon(
                Icons.Filled.PhoneAndroid, null, tint = C.cyan,
                modifier = Modifier.size(80.dp).align(Alignment.BottomEnd),
            )
            Icon(
                Icons.Filled.Wifi, null, tint = C.cyan,
                modifier = Modifier.size(44.dp).align(Alignment.TopEnd),
            )
        }
        Spacer(Modifier.height(16.dp))
        Text("Это монитор", fontSize = 28.sp, fontWeight = FontWeight.Bold, textAlign = TextAlign.Center)
        Spacer(Modifier.height(10.dp))
        Text(
            "Принимайте изображение с компьютера или другого телефона по Wi-Fi или USB",
            color = C.muted,
            textAlign = TextAlign.Center,
        )
        Spacer(Modifier.height(24.dp))
        PrimaryButton(
            if (server.running) "Открыть монитор" else "Запустить виртуальный монитор",
            Icons.Filled.PlayArrow,
            onStart,
        )
        Spacer(Modifier.height(12.dp))
        OutlineButton("USB-кабель (ADB)", Icons.Filled.Usb, onUsb)
        Spacer(Modifier.height(20.dp))
        AppCard {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(10.dp).background(if (server.running) C.green else C.muted, CircleShape))
                Spacer(Modifier.width(8.dp))
                Text(
                    if (server.running) "Монитор запущен" else "Готов к работе",
                    color = if (server.running) C.green else C.text,
                    fontWeight = FontWeight.Medium,
                )
            }
            Spacer(Modifier.height(6.dp))
            Text(
                if (server.running) "Ожидает подключения ПК или уже транслирует экран" else "Выберите режим и нажмите кнопку для запуска",
                color = C.muted,
                fontSize = 13.sp,
            )
        }
    }
}

// ───────────────────────── Выбор режима ─────────────────────────

@Composable
fun ModeScreen(settings: SettingsState, onBack: () -> Unit, onSelect: (Mode) -> Unit, onNext: () -> Unit) {
    Column(Modifier.fillMaxSize().padding(20.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Назад") }
            Spacer(Modifier.width(8.dp))
            Text("Выбор режима", fontSize = 22.sp, fontWeight = FontWeight.SemiBold)
        }
        Spacer(Modifier.height(20.dp))
        ModeCard(
            Icons.Filled.Wifi, "Беспроводной монитор",
            "Передача изображения по Wi-Fi: телефон и ПК в одной сети",
            settings.mode == Mode.WIFI,
        ) { onSelect(Mode.WIFI) }
        Spacer(Modifier.height(14.dp))
        ModeCard(
            Icons.Filled.Usb, "USB-кабель",
            "Через ADB: минимальная задержка, Wi-Fi не нужен",
            settings.mode == Mode.USB,
        ) { onSelect(Mode.USB) }
        Spacer(Modifier.weight(1f))
        PrimaryButton("Далее", null, onNext)
    }
}

// ───────────────────────── Монитор активен ─────────────────────────

@Composable
fun ActiveScreen(settings: SettingsState, server: ServerState, onStop: () -> Unit, onOpen: () -> Unit) {
    val ips = remember(server.running) { localAddresses() }
    val usb = settings.mode == Mode.USB
    val ip = if (usb) "127.0.0.1" else (ips.firstOrNull() ?: "нет Wi-Fi")
    val allIps = ips.joinToString(", ")
    val (w, h) = Options.resolutions[settings.resIndex]
    val port = MonitorServer.PORT

    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(20.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(12.dp).background(if (server.connected) C.green else C.amber, CircleShape))
            Spacer(Modifier.width(10.dp))
            Text(
                "Монитор активен",
                color = if (server.connected) C.green else C.amber,
                fontWeight = FontWeight.SemiBold,
                fontSize = 20.sp,
                modifier = Modifier.weight(1f),
            )
            IconButton(onClick = onStop) { Icon(Icons.Filled.Stop, "Остановить") }
        }
        Spacer(Modifier.height(24.dp))
        Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
            Icon(
                if (server.connected) Icons.Filled.CheckCircle else if (usb) Icons.Filled.Usb else Icons.Filled.Wifi,
                null,
                tint = if (server.connected) C.green else C.blue,
                modifier = Modifier.size(110.dp),
            )
        }
        Spacer(Modifier.height(12.dp))
        Text(
            if (server.connected) "ПК подключён" else "Ожидание подключения ПК",
            fontSize = 22.sp,
            fontWeight = FontWeight.Bold,
            textAlign = TextAlign.Center,
            modifier = Modifier.fillMaxWidth(),
        )
        server.error?.let {
            Spacer(Modifier.height(8.dp))
            Text("Ошибка: $it", color = C.red, textAlign = TextAlign.Center, modifier = Modifier.fillMaxWidth())
        }
        Spacer(Modifier.height(20.dp))

        AppCard(padding = 0.dp) {
            InfoRow("Режим", if (usb) "USB (ADB)" else "Wi-Fi")
            HorizontalDivider(color = C.border)
            InfoRow("Разрешение", "$w × $h")
            HorizontalDivider(color = C.border)
            InfoRow("Частота обновления", "${settings.fps} Гц")
            HorizontalDivider(color = C.border)
            InfoRow("Адрес", "$ip:$port")
            if (server.connected) {
                HorizontalDivider(color = C.border)
                InfoRow("Поток", "${server.fps} FPS · ${server.frameW}×${server.frameH}")
            }
        }
        Spacer(Modifier.height(16.dp))

        if (server.connected) {
            PrimaryButton("Открыть экран", Icons.Filled.DesktopWindows, onOpen)
            Spacer(Modifier.height(12.dp))
        }

        AppCard {
            Text("Как подключиться", fontWeight = FontWeight.SemiBold)
            Spacer(Modifier.height(8.dp))
            if (usb) {
                Text("1. Включите на телефоне «Отладку по USB» и подключите кабель к ПК.", color = C.muted, fontSize = 13.sp)
                Spacer(Modifier.height(4.dp))
                Text("2. В программе «Виртуальный монитор» на ПК нажмите «USB (ADB)».", color = C.muted, fontSize = 13.sp)
            } else {
                Text("1. Телефон и ПК должны быть в одной Wi-Fi сети.", color = C.muted, fontSize = 13.sp)
                Spacer(Modifier.height(4.dp))
                Text(
                    "2. В программе «Виртуальный монитор» на ПК выберите этот телефон и нажмите «Расширить монитор».",
                    color = C.muted,
                    fontSize = 13.sp,
                )
            }
            Spacer(Modifier.height(4.dp))
            Text("3. Подтвердите запрос на телефоне.", color = C.muted, fontSize = 13.sp)
            Spacer(Modifier.height(8.dp))
            SelectionContainer {
                Text(
                    "Адрес для ручного ввода: $ip:$port" +
                        (if (ips.size > 1) "\nВсе адреса: $allIps" else ""),
                    fontFamily = FontFamily.Monospace, fontSize = 12.sp,
                )
            }
        }
        Spacer(Modifier.height(16.dp))
        OutlineButton("Остановить", Icons.Filled.Stop, onStop)
        Spacer(Modifier.height(12.dp))
        Text(
            if (settings.autostart) {
                "Монитор работает в фоне: приложение можно закрыть, оно откроется само при подключении."
            } else {
                "Не закрывайте приложение, пока монитор нужен. Чтобы выйти, нажмите «Остановить»."
            },
            color = C.muted,
            fontSize = 12.sp,
        )
    }
}

// ───────────────────────── Полноэкранное изображение ─────────────────────────

fun Context.findActivity(): Activity? {
    var c: Context = this
    while (c is ContextWrapper) {
        if (c is Activity) return c
        c = c.baseContext
    }
    return null
}

fun toNorm(off: Offset, box: IntSize, frame: ImageBitmap?): Pair<Float, Float>? {
    if (frame == null || box.width == 0 || box.height == 0) return null
    val fw = frame.width.toFloat()
    val fh = frame.height.toFloat()
    val scale = minOf(box.width / fw, box.height / fh)
    val dw = fw * scale
    val dh = fh * scale
    val ox = (box.width - dw) / 2f
    val oy = (box.height - dh) / 2f
    val x = (off.x - ox) / dw
    val y = (off.y - oy) / dh
    return if (x in 0f..1f && y in 0f..1f) Pair(x, y) else null
}

fun toNormClamp(off: Offset, box: IntSize, frame: ImageBitmap?): Pair<Float, Float>? {
    if (frame == null || box.width == 0 || box.height == 0) return null
    val fw = frame.width.toFloat()
    val fh = frame.height.toFloat()
    val scale = minOf(box.width / fw, box.height / fh)
    val dw = fw * scale
    val dh = fh * scale
    val ox = (box.width - dw) / 2f
    val oy = (box.height - dh) / 2f
    val x = ((off.x - ox) / dw).coerceIn(0f, 1f)
    val y = ((off.y - oy) / dh).coerceIn(0f, 1f)
    return Pair(x, y)
}

@Composable
fun VideoScreen(settings: SettingsState, server: ServerState) {
    val frame by MonitorServer.frame.collectAsState()
    val context = LocalContext.current
    val view = LocalView.current

    // Ориентация экрана следует за картинкой: книжная от телефона-источника, альбомная от ПК
    val landscape: Boolean? = frame?.let { it.width >= it.height }
    DisposableEffect(Unit) {
        val activity = context.findActivity()
        val oldOrientation = activity?.requestedOrientation
        val controller = activity?.window?.let { WindowCompat.getInsetsController(it, view) }
        controller?.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        controller?.hide(WindowInsetsCompat.Type.systemBars())
        onDispose {
            controller?.show(WindowInsetsCompat.Type.systemBars())
            if (oldOrientation != null) activity?.requestedOrientation = oldOrientation
        }
    }
    LaunchedEffect(landscape, settings.orientation) {
        val activity = context.findActivity()
        activity?.requestedOrientation = when (settings.orientation) {
            1 -> ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
            2 -> ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
            else -> when (landscape) {
                true -> ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
                false -> ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
                null -> ActivityInfo.SCREEN_ORIENTATION_FULL_SENSOR
            }
        }
    }

    Box(
        Modifier
            .fillMaxSize()
            .background(Color.Black)
            .pointerInput(settings.touchControl) {
                if (!settings.touchControl) return@pointerInput
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    val slop = viewConfiguration.touchSlop
                    // 0 = отпустили (тап), 1 = сдвинули (перетаскивание), null = держим долго (правый клик)
                    val first = withTimeoutOrNull(450L) {
                        var result = 0
                        while (true) {
                            val ev = awaitPointerEvent()
                            val ch = ev.changes.firstOrNull { it.id == down.id }
                            if (ch == null || !ch.pressed) {
                                result = 0
                                break
                            }
                            if ((ch.position - down.position).getDistance() > slop) {
                                result = 1
                                break
                            }
                        }
                        result
                    }
                    val frameNow = MonitorServer.frame.value
                    val start = toNorm(down.position, size, frameNow)
                    if (first == null) {
                        if (start != null) MonitorServer.sendTap(start.first, start.second, "right")
                        waitForUpOrCancellation()
                    } else if (first == 0) {
                        if (start != null) MonitorServer.sendTap(start.first, start.second, "left")
                    } else if (start != null) {
                        MonitorServer.sendPointer("down", start.first, start.second)
                        var last: Pair<Float, Float> = Pair(start.first, start.second)
                        while (true) {
                            val ev = awaitPointerEvent()
                            val ch = ev.changes.firstOrNull { it.id == down.id } ?: break
                            val p: Pair<Float, Float> = toNormClamp(ch.position, size, frameNow) ?: last
                            if (!ch.pressed) {
                                MonitorServer.sendPointer("up", p.first, p.second)
                                break
                            }
                            MonitorServer.sendPointer("move", p.first, p.second)
                            last = p
                            ch.consume()
                        }
                    }
                }
            },
    ) {
        val f = frame
        if (f != null) {
            Image(
                bitmap = f,
                contentDescription = null,
                contentScale = ContentScale.Fit,
                modifier = Modifier.fillMaxSize(),
            )
        } else {
            Text("Ожидание изображения…", color = C.muted, modifier = Modifier.align(Alignment.Center))
        }
        if (settings.showStats) {
            Text(
                "${server.fps} FPS · ${server.frameW}×${server.frameH}",
                color = C.green,
                fontSize = 12.sp,
                modifier = Modifier
                    .align(Alignment.TopStart)
                    .padding(8.dp)
                    .background(Color(0x99000000))
                    .padding(4.dp),
            )
        }
    }
}

// ───────────────────────── Настройки ─────────────────────────

@Composable
fun SettingsScreen(s: SettingsState, store: SettingsStore) {
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(20.dp)) {
        Text("Настройки", fontSize = 24.sp, fontWeight = FontWeight.Bold)

        SectionTitle("Режим работы")
        ModeCard(
            Icons.Filled.Wifi, "Беспроводной монитор", "Wi-Fi, одна сеть с ПК",
            s.mode == Mode.WIFI,
        ) { store.update { it.copy(mode = Mode.WIFI) } }
        Spacer(Modifier.height(10.dp))
        ModeCard(
            Icons.Filled.Usb, "USB-кабель", "Через ADB, без Wi-Fi",
            s.mode == Mode.USB,
        ) { store.update { it.copy(mode = Mode.USB) } }

        SectionTitle("Параметры экрана")
        AppCard(padding = 0.dp) {
            DropdownRow(
                Icons.Filled.DesktopWindows, "Разрешение",
                Options.resolutionNames, s.resIndex,
            ) { i -> store.update { it.copy(resIndex = i) } }
            HorizontalDivider(color = C.border)
            DropdownRow(
                Icons.Filled.Refresh, "Частота обновления",
                Options.fpsNames, Options.fpsList.indexOf(s.fps).coerceAtLeast(0),
            ) { i -> store.update { it.copy(fps = Options.fpsList[i]) } }
            HorizontalDivider(color = C.border)
            DropdownRow(
                Icons.Filled.Palette, "Качество картинки",
                Options.qualityNames, s.qualityIndex,
            ) { i -> store.update { it.copy(qualityIndex = i) } }
            HorizontalDivider(color = C.border)
            DropdownRow(
                Icons.Filled.ScreenRotation, "Ориентация монитора",
                Options.orientationNames, s.orientation,
            ) { i -> store.update { it.copy(orientation = i) } }
        }
        Spacer(Modifier.height(8.dp))
        Text(
            "Параметры применяются при следующем подключении ПК.",
            color = C.muted,
            fontSize = 12.sp,
        )

        SectionTitle("Дополнительно")
        AppCard(padding = 0.dp) {
            SwitchRow(Icons.Filled.TouchApp, "Управление касанием", s.touchControl) { v ->
                store.update { it.copy(touchControl = v) }
            }
            HorizontalDivider(color = C.border)
            SwitchRow(Icons.Filled.LightMode, "Не выключать экран", s.keepScreenOn) { v ->
                store.update { it.copy(keepScreenOn = v) }
            }
            HorizontalDivider(color = C.border)
            SwitchRow(Icons.Filled.Speed, "Показывать FPS", s.showStats) { v ->
                store.update { it.copy(showStats = v) }
            }
        }

        SectionTitle("Фоновая работа")
        val ctx = LocalContext.current
        AppCard(padding = 0.dp) {
            SwitchRow(Icons.Filled.PlayArrow, "Всегда ждать подключения в фоне", s.autostart) { v ->
                store.update { it.copy(autostart = v) }
                if (v) MonitorService.start(ctx) else MonitorService.stop(ctx)
            }
        }
        Spacer(Modifier.height(8.dp))
        Text(
            "Монитор работает как служба: ПК или другой телефон подключатся, даже если приложение закрыто, " +
                "а приложение откроется само. Служба стартует и после перезагрузки телефона.",
            color = C.muted, fontSize = 12.sp,
        )
        Spacer(Modifier.height(10.dp))
        OutlineButton("Разрешить открытие поверх других приложений") { openOverlaySettings(ctx) }
        Spacer(Modifier.height(8.dp))
        OutlineButton("Не ограничивать работу в фоне (батарея)") { openBatterySettings(ctx) }
        Spacer(Modifier.height(4.dp))
        Text(
            "Без этих двух разрешений Android может не открыть приложение сам или усыпить Wi-Fi: " +
                "тогда вместо автооткрытия придёт уведомление.",
            color = C.muted, fontSize = 12.sp,
        )

        SectionTitle("Безопасность")
        AppCard(padding = 0.dp) {
            Row(
                Modifier.fillMaxWidth().padding(start = 16.dp, end = 8.dp, top = 6.dp, bottom = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(Icons.Filled.VpnKey, null, tint = C.muted)
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f)) {
                    Text("Сопряжённые источники")
                    Text(
                        if (s.trusted.isEmpty()) "Нет: каждое подключение нужно подтверждать" else s.trusted.joinToString { it.name },
                        color = C.muted,
                        fontSize = 13.sp,
                    )
                }
                TextButton(onClick = { store.clearTrusted() }, enabled = s.trusted.isNotEmpty()) {
                    Text("Забыть", color = C.blue)
                }
            }
        }

        Spacer(Modifier.height(24.dp))
        OutlineButton("Сброс настроек", Icons.Filled.RestartAlt) { store.reset() }
    }
}

// ───────────────────────── О приложении ─────────────────────────

@Composable
fun AboutScreen() {
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(20.dp)) {
        Text("О приложении", fontSize = 24.sp, fontWeight = FontWeight.Bold)
        Spacer(Modifier.height(4.dp))
        Text("Виртуальный монитор 2.1", color = C.muted)

        SectionTitle("Как это работает")
        Text(
            "Запустите монитор на телефоне. В программе «Виртуальный монитор» на компьютере телефон " +
                "появится в списке: нажмите «Расширить монитор» и подтвердите запрос здесь. " +
                "Windows получит дополнительный экран, на который можно перетащить окна.",
        )
        Spacer(Modifier.height(10.dp))
        Text(
            "Касание — левый клик, долгое нажатие — правый клик, движение пальцем — перетаскивание.",
        )
        SectionTitle("Сопряжение и удалённый доступ")
        Text(
            "При первом подключении выберите «Запомнить»: устройства сопрягутся, и дальше подключение " +
                "идёт одним нажатием в разделе «Сопряжённые устройства». Для доступа не из дома задайте " +
                "в сопряжённом устройстве удалённый адрес (VPN вроде Tailscale или проброс порта 5555).",
        )

        SectionTitle("Ограничения")
        Text(
            "Android не умеет быть приёмником Miracast, а порт USB-C телефона не принимает видеосигнал, " +
                "поэтому «родное» беспроводное расширение Windows и эмуляция HDMI/VGA невозможны. " +
                "Вместо них работает собственный протокол по Wi-Fi или USB (ADB) и виртуальный дисплей на ПК.",
            color = C.muted,
        )
    }
}


// ───────────────────────── Выбор роли ─────────────────────────

@Composable
fun RoleCard(icon: ImageVector, title: String, text: String, onClick: () -> Unit) {
    AppCard(onClick = onClick) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(icon, null, tint = C.blue, modifier = Modifier.size(48.dp))
            Spacer(Modifier.width(16.dp))
            Column(Modifier.weight(1f)) {
                Text(title, fontWeight = FontWeight.Bold, fontSize = 20.sp)
                Spacer(Modifier.height(4.dp))
                Text(text, color = C.muted, fontSize = 13.sp)
            }
        }
    }
}

@Composable
fun RoleScreen(onMonitor: () -> Unit, onSource: () -> Unit) {
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(20.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Spacer(Modifier.height(24.dp))
        Box(Modifier.size(180.dp, 130.dp), contentAlignment = Alignment.Center) {
            Icon(
                Icons.Filled.DesktopWindows, null, tint = C.blue,
                modifier = Modifier.size(120.dp).align(Alignment.CenterStart),
            )
            Icon(
                Icons.Filled.PhoneAndroid, null, tint = C.cyan,
                modifier = Modifier.size(64.dp).align(Alignment.BottomEnd),
            )
        }
        Spacer(Modifier.height(12.dp))
        Text("Виртуальный монитор", fontSize = 28.sp, fontWeight = FontWeight.Bold, textAlign = TextAlign.Center)
        Spacer(Modifier.height(8.dp))
        Text("Что будет делать это устройство?", color = C.muted, textAlign = TextAlign.Center)
        Spacer(Modifier.height(24.dp))
        RoleCard(
            Icons.Filled.DesktopWindows, "Это монитор",
            "Принимать изображение с компьютера или другого телефона и показывать его на этом экране.",
            onMonitor,
        )
        Spacer(Modifier.height(14.dp))
        RoleCard(
            Icons.Filled.Cast, "Это экран",
            "Показывать экран этого телефона на другом мониторе (дублирование).",
            onSource,
        )
    }
}

// ───────────────────────── Роль «экран»: выбор монитора ─────────────────────────

/** План подключения: адреса по порядку + данные сопряжения. */
data class ConnectPlan(val targets: List<String>, val monitorId: String, val token: String)

fun openOverlaySettings(ctx: Context) {
    try {
        ctx.startActivity(
            android.content.Intent(
                android.provider.Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                android.net.Uri.parse("package:" + ctx.packageName),
            ).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK),
        )
    } catch (e: Exception) {
        // экран настроек недоступен на этом устройстве
    }
}

fun openBatterySettings(ctx: Context) {
    try {
        ctx.startActivity(
            android.content.Intent(
                android.provider.Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                android.net.Uri.parse("package:" + ctx.packageName),
            ).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK),
        )
    } catch (e: Exception) {
        try {
            ctx.startActivity(
                android.content.Intent(android.provider.Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
                    .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK),
            )
        } catch (e2: Exception) {
            // игнорируем
        }
    }
}

@Composable
fun SourceListScreen(
    found: List<FoundMonitor>,
    paired: List<PairedDevice>,
    onBack: () -> Unit,
    onConnect: (ConnectPlan) -> Unit,
    onForget: (String) -> Unit,
    onRemote: (String, String) -> Unit,
) {
    var manual by remember { mutableStateOf("") }
    var editRemote by remember { mutableStateOf<PairedDevice?>(null) }
    var remoteText by remember { mutableStateOf("") }
    val pairedIds = paired.map { it.id }.toSet()

    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(20.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Назад") }
            Spacer(Modifier.width(8.dp))
            Text("Это экран", fontSize = 22.sp, fontWeight = FontWeight.SemiBold)
        }

        SectionTitle("Сопряжённые устройства")
        if (paired.isEmpty()) {
            AppCard {
                Text(
                    "Пока пусто. Подключитесь к монитору ниже и в запросе на мониторе выберите «Запомнить» — " +
                        "он появится здесь, и дальше подключение будет в одно нажатие.",
                    color = C.muted, fontSize = 13.sp,
                )
            }
        }
        paired.forEach { p ->
            val live = found.firstOrNull { it.id == p.id }
            AppCard(modifier = Modifier.padding(vertical = 5.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(
                        if (p.type == "pc") Icons.Filled.DesktopWindows else Icons.Filled.PhoneAndroid,
                        null, tint = C.blue, modifier = Modifier.size(32.dp),
                    )
                    Spacer(Modifier.width(12.dp))
                    Column(Modifier.weight(1f)) {
                        Text(p.name, fontWeight = FontWeight.SemiBold)
                        Text(
                            if (live != null) "В сети · ${live.ip}"
                            else if (p.remote.isNotBlank()) "Не видно в сети · есть удалённый адрес"
                            else "Не видно в сети · ${p.lastIp}",
                            color = if (live != null) C.green else C.muted, fontSize = 12.sp,
                        )
                    }
                    Button(
                        onClick = { onConnect(ConnectPlan(targetsFor(p, found), p.id, p.token)) },
                        shape = RoundedCornerShape(14.dp),
                        colors = ButtonDefaults.buttonColors(containerColor = C.blue, contentColor = Color.White),
                    ) { Text("Подключить") }
                }
                Row {
                    TextButton(onClick = {
                        remoteText = p.remote
                        editRemote = p
                    }) { Text("Удалённый адрес", color = C.muted, fontSize = 12.sp) }
                    TextButton(onClick = { onForget(p.id) }) { Text("Забыть", color = C.red, fontSize = 12.sp) }
                }
            }
        }
        if (paired.isNotEmpty()) {
            Spacer(Modifier.height(4.dp))
            Text(
                "Если приложение на втором телефоне закрыто — оно откроется само (при включённой фоновой " +
                    "работе). На ПК должна быть запущена программа в роли монитора.",
                color = C.muted, fontSize = 12.sp,
            )
        }

        SectionTitle("Мониторы рядом")
        val nearby = found.filter { it.id.isEmpty() || it.id !in pairedIds }
        if (nearby.isEmpty()) {
            AppCard {
                Text("Пока никого нет. Устройства должны быть в одной Wi-Fi сети.", color = C.muted, fontSize = 13.sp)
            }
        }
        nearby.forEach { m ->
            AppCard(modifier = Modifier.padding(vertical = 5.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(
                        if (m.type == "pc") Icons.Filled.DesktopWindows else Icons.Filled.PhoneAndroid,
                        null, tint = C.blue, modifier = Modifier.size(32.dp),
                    )
                    Spacer(Modifier.width(12.dp))
                    Column(Modifier.weight(1f)) {
                        Text(m.name, fontWeight = FontWeight.SemiBold)
                        Text(
                            (if (m.type == "pc") "Компьютер" else "Телефон") + " · " + m.ip,
                            color = C.muted, fontSize = 12.sp,
                        )
                    }
                    Button(
                        onClick = { onConnect(ConnectPlan(listOf("${m.ip}:${m.port}"), m.id, "")) },
                        shape = RoundedCornerShape(14.dp),
                        colors = ButtonDefaults.buttonColors(containerColor = C.blue, contentColor = Color.White),
                    ) { Text("Дублировать") }
                }
            }
        }

        SectionTitle("Подключение вручную")
        OutlinedTextField(
            value = manual,
            onValueChange = { manual = it },
            label = { Text("IP монитора, например 192.168.1.50") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        Spacer(Modifier.height(10.dp))
        PrimaryButton("Дублировать по IP", Icons.Filled.Cast) {
            val text = manual.trim()
            if (text.isNotEmpty()) {
                val host = text.substringBefore(":")
                val port = text.substringAfter(":", "").toIntOrNull() ?: MonitorServer.PORT
                onConnect(ConnectPlan(listOf("$host:$port"), "", ""))
            }
        }
        Spacer(Modifier.height(16.dp))
        Text(
            "Телефон может только дублировать свой экран. Расширить рабочий стол (второй экран) можно " +
                "с компьютера Windows: запустите на нём программу «Виртуальный монитор» и выберите роль «Это экран».",
            color = C.muted,
            fontSize = 12.sp,
        )
    }

    editRemote?.let { p ->
        AlertDialog(
            onDismissRequest = { editRemote = null },
            containerColor = C.surface,
            titleContentColor = C.text,
            textContentColor = C.muted,
            title = { Text("Удалённый адрес: ${p.name}") },
            text = {
                Column {
                    Text(
                        "Адрес, по которому это устройство доступно не из домашней сети: IP из Tailscale/ZeroTier, " +
                            "DDNS-имя или внешний IP с пробросом порта ${p.port}. Пример: 100.64.0.5 или home.example.com:5555",
                        fontSize = 12.sp,
                    )
                    Spacer(Modifier.height(10.dp))
                    OutlinedTextField(
                        value = remoteText,
                        onValueChange = { remoteText = it },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    onRemote(p.id, remoteText)
                    editRemote = null
                }) { Text("Сохранить", color = C.blue) }
            },
            dismissButton = {
                TextButton(onClick = { editRemote = null }) { Text("Отмена", color = C.muted) }
            },
        )
    }
}

@Composable
fun SourceActiveScreen(ui: SourceUi, onStop: () -> Unit) {
    val done = ui.phase == SourcePhase.DENIED || ui.phase == SourcePhase.ERROR || ui.phase == SourcePhase.ENDED
    val color = when (ui.phase) {
        SourcePhase.STREAMING -> C.green
        SourcePhase.DENIED, SourcePhase.ERROR -> C.red
        else -> C.amber
    }
    val title = when (ui.phase) {
        SourcePhase.IDLE, SourcePhase.CONNECTING -> "Подключение…"
        SourcePhase.WAITING -> "Ждём подтверждения"
        SourcePhase.STREAMING -> "Экран показывается на мониторе"
        SourcePhase.DENIED -> "Подключение отклонено"
        SourcePhase.ERROR -> "Ошибка"
        SourcePhase.ENDED -> "Трансляция завершена"
    }
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(20.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Spacer(Modifier.height(40.dp))
        Icon(
            if (ui.phase == SourcePhase.STREAMING) Icons.Filled.CheckCircle else Icons.Filled.Cast,
            null, tint = color, modifier = Modifier.size(110.dp),
        )
        Spacer(Modifier.height(16.dp))
        Text(title, fontSize = 22.sp, fontWeight = FontWeight.Bold, textAlign = TextAlign.Center, color = color)
        Spacer(Modifier.height(8.dp))
        if (ui.message.isNotEmpty()) {
            Text(ui.message, color = C.muted, textAlign = TextAlign.Center)
        }
        if (ui.phase == SourcePhase.STREAMING) {
            Spacer(Modifier.height(8.dp))
            Text("${ui.fps} кадров/с", color = C.muted)
            Spacer(Modifier.height(16.dp))
            Text(
                "Приложение можно свернуть: трансляция продолжится. Остановить её можно здесь.",
                color = C.muted, fontSize = 12.sp, textAlign = TextAlign.Center,
            )
        }
        Spacer(Modifier.height(32.dp))
        PrimaryButton(if (done) "К списку мониторов" else "Остановить", if (done) null else Icons.Filled.Stop, onStop)
    }
}
