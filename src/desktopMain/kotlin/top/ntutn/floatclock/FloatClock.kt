@file:JvmName("FloatClock")

package top.ntutn.floatclock

import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.application
import androidx.compose.ui.window.rememberWindowState
import com.formdev.flatlaf.FlatLightLaf
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.swing.Swing
import kotlinx.coroutines.withContext
import org.jetbrains.compose.resources.painterResource
import org.slf4j.LoggerFactory
import top.ntutn.floatclock.generated.resources.Res
import top.ntutn.floatclock.generated.resources.clock
import top.ntutn.floatclock.net.NetSpeedMonitor
import top.ntutn.floatclock.storage.DataStoreFactory
import top.ntutn.floatclock.storage.SavedWindowPosition
import top.ntutn.floatclock.updater.UpdateCheckWindow
import java.text.SimpleDateFormat
import javax.swing.SwingUtilities
import javax.swing.UIManager
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import androidx.compose.ui.text.platform.Font as PlatformFont
import androidx.compose.ui.window.Window as ComposeWindow

private val logger = LoggerFactory.getLogger("FloatClock")

private val SCREEN_POLL_INTERVAL = 1.seconds
private val isMacOS = System.getProperty("os.name").startsWith("Mac", ignoreCase = true)
private val isWindows = System.getProperty("os.name").startsWith("Windows", ignoreCase = true)
private val isAutoStartSupported: Boolean get() = AutoStart.isSupported()

private fun loadDigitalFontFamily(): FontFamily? {
    return runCatching {
        val stream = Thread.currentThread().contextClassLoader.getResourceAsStream("digital-7.ttf")
            ?: object {}::class.java.classLoader.getResourceAsStream("digital-7.ttf")
            ?: return@runCatching null
        val bytes = stream.use { it.readBytes() }
        val font: Font = PlatformFont(
            identity = "digital-7",
            data = bytes,
            weight = FontWeight.Normal,
            style = FontStyle.Normal,
        )
        FontFamily(font)
    }.getOrNull()
}

private fun initWindowsLookAndFeel() {
    // Windows 默认 Swing 上下文菜单外观不佳，尤其子菜单箭头过于贴近右边界，
    // 因此使用 FlatLaf 改善菜单样式和留白；Linux/macOS 表现正常，保留原有 L&F。
    // 必须在创建任何 Swing 控件之前安装主题。
    SwingUtilities.invokeAndWait {
        try {
            UIManager.setLookAndFeel(FlatLightLaf())
            logger.debug("Windows Swing look and feel initialized: {}", UIManager.getLookAndFeel().name)
        } catch (exception: Exception) {
            logger.warn("Failed to initialize FlatLaf on Windows; keeping the default look and feel", exception)
        }
    }
}

@OptIn(ExperimentalComposeUiApi::class)
fun main() {
    // Hide the Dock icon on macOS. Must be set before AWT/Toolkit initializes so no icon flashes.
    // Complements the same flag in build.gradle.kts jvmArgs for launches that bypass Gradle
    // (e.g. running main() directly from an IDE). No-op on other platforms.
    if (isMacOS) {
        System.setProperty("apple.awt.UIElement", "true")
    }

    // Single-instance guard: prevent launching a second copy of FloatClock.
    val instanceLock = SingleInstanceChecker.acquire()
    if (instanceLock == null) {
        logger.info("Another instance is already running. Exiting.")
        return
    }
    if (isWindows) {
        initWindowsLookAndFeel()
    }

    application {
        var displaySnapshots by remember { mutableStateOf(queryDisplaySnapshots()) }
        var screenRevision by remember { mutableStateOf(0) }
        var resetRevision by remember { mutableStateOf(0) }
        var text by remember { mutableStateOf("00:00") }
        var aboutVisible by remember { mutableStateOf(false) }
        var updateCheckVisible by remember { mutableStateOf(false) }
        val themeDataStore = remember { DataStoreFactory().createThemeDataStore() }
        val settings = remember(themeDataStore) { ClockSettings(themeDataStore) }
        val appearance = settings.model.appearance()
        val displays = remember(displaySnapshots) { displaySnapshots.map { it.info } }
        val overlayTargets = remember(displaySnapshots, settings.ready, resetRevision) {
            currentOverlayTargets(displaySnapshots, settings.model.windowPositions)
        }
        val netSpeedMonitor = remember { NetSpeedMonitor() }
        val netSpeed by netSpeedMonitor.speed.collectAsState()
        val scope = rememberCoroutineScope()
        val digitalFontFamily = remember { loadDigitalFontFamily() }

        val onResetPosition: (String?) -> Unit = remember(settings) {
            { targetId ->
                if (targetId == null) {
                    if (settings.model.windowPositions.isNotEmpty()) {
                        settings.update { current -> current.copy(windowPositions = emptyMap()) }
                    }
                } else if (targetId in settings.model.windowPositions) {
                    settings.update { current ->
                        current.copy(windowPositions = current.windowPositions - targetId)
                    }
                }
                val latest = queryDisplaySnapshots()
                displaySnapshots = latest
                resetRevision++
            }
        }
        val onPositionCommitted: (String, SavedWindowPosition) -> Unit = remember(settings) {
            { targetId, position ->
                settings.update { current ->
                    current.copy(windowPositions = current.windowPositions + (targetId to position))
                }
            }
        }

        val contextMenu = remember(settings) {
            ClockContextMenu(
                settings = settings,
                scope = scope,
                autoStartSupported = isAutoStartSupported,
                onResetPosition = onResetPosition,
                onCheckUpdate = { updateCheckVisible = true },
                onShowAbout = { aboutVisible = true },
                onExit = ::exitApplication,
            )
        }
        val applyRandomColor: () -> Unit = remember(contextMenu) { { contextMenu.applyRandomColor() } }
        val openContextMenu = remember(contextMenu) { contextMenu::showAt }

        LaunchedEffect(settings) { settings.run() }
        LaunchedEffect(settings.ready, appearance.showNetSpeed) {
            if (settings.ready && appearance.showNetSpeed) netSpeedMonitor.run()
        }

        LaunchedEffect(Unit) {
            val dateFormat = SimpleDateFormat("HH:mm")
            while (true) {
                text = dateFormat.format(System.currentTimeMillis())
                delay(500.milliseconds)
            }
        }

        // 监听显示器热插拔及任务栏/Dock/工作区变化：
        // AWT 无完整显示器与工作区变更事件，故定期刷新并在几何或工作区变化时重定位/裁剪。
        LaunchedEffect(Unit) {
            val initialLinuxWorkArea = withContext(Dispatchers.Default) { refreshLinuxNetWorkArea() }
            if (initialLinuxWorkArea != null) {
                val refreshed = withContext(Dispatchers.Swing) { queryDisplaySnapshots(initialLinuxWorkArea) }
                if (refreshed.map { it.info } != displaySnapshots.map { it.info }) {
                    displaySnapshots = refreshed
                    screenRevision++
                }
            }
            while (true) {
                delay(SCREEN_POLL_INTERVAL)
                val linuxWorkArea = withContext(Dispatchers.Default) { refreshLinuxNetWorkArea() }
                val latest = withContext(Dispatchers.Swing) { queryDisplaySnapshots(linuxWorkArea) }
                if (latest.map { it.info } != displaySnapshots.map { it.info }) {
                    logger.debug("Display workspace changed: {}", latest.map { it.info })
                    displaySnapshots = latest
                    screenRevision++
                }
            }
        }

        LaunchedEffect(appearance, settings.ready) {
            withContext(Dispatchers.Swing) {
                contextMenu.syncAppearance(appearance, settings.ready)
            }
        }

        // 安装系统托盘图标并复用现有右键菜单；应用退出时自动清理托盘图标。
        LaunchedEffect(contextMenu) {
            val iconBytes = withContext(Dispatchers.Default) {
                try {
                    Res.readBytes("drawable/clock.png")
                } catch (exception: CancellationException) {
                    throw exception
                } catch (exception: Exception) {
                    logger.warn("Failed to load tray icon resource", exception)
                    null
                }
            }
            val trayIcon = ClockTrayIcon.install(
                iconBytes = iconBytes,
                tooltip = BuildConfig.APP_NAME,
                onToggleMenu = { location -> contextMenu.toggleAt(targetId = null, location = location) },
            ) ?: return@LaunchedEffect
            try {
                awaitCancellation()
            } finally {
                trayIcon.remove()
            }
        }

        // 检测当前是否已设置开机启动，同步复选项状态
        LaunchedEffect(Unit) {
            if (isAutoStartSupported) {
                val enabled = withContext(Dispatchers.Default) {
                    AutoStart.isEnabled()
                }
                logger.debug("Initial autostart state: enabled={}", enabled)
                withContext(Dispatchers.Swing) {
                    contextMenu.syncAutoStart(enabled)
                }
            }
        }

        if (aboutVisible) {
            ComposeWindow(
                onCloseRequest = { aboutVisible = false },
                title = "关于 ${BuildConfig.APP_NAME}",
                icon = painterResource(Res.drawable.clock),
                state = rememberWindowState(width = 460.dp, height = 560.dp),
                resizable = false,
                alwaysOnTop = true,
            ) {
                AboutContent()
            }
        }

        if (updateCheckVisible) {
            UpdateCheckWindow(onCloseRequest = { updateCheckVisible = false })
        }

        if (settings.ready) overlayTargets.forEach { target ->
            key(target.id) {
                OverlayWindow(
                    target = target,
                    displays = displays,
                    screenRevision = screenRevision,
                    resetRevision = resetRevision,
                    savedPosition = settings.model.windowPositions[target.id],
                    text = text,
                    appearance = appearance,
                    digitalFontFamily = digitalFontFamily,
                    netSpeed = netSpeed,
                    onOpenContextMenu = openContextMenu,
                    onPositionCommitted = onPositionCommitted,
                    onRandomColor = applyRandomColor,
                )
            }
        }
    }
}
