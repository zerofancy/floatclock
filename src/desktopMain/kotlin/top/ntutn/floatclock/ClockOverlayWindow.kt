package top.ntutn.floatclock

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.window.WindowDraggableArea
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.awt.ComposeDialog
import androidx.compose.ui.awt.SwingDialog
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.isPrimaryPressed
import androidx.compose.ui.input.pointer.isSecondaryPressed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.constrainHeight
import androidx.compose.ui.unit.constrainWidth
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.DialogWindowScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.swing.Swing
import kotlinx.coroutines.withContext
import org.slf4j.LoggerFactory
import top.ntutn.floatclock.macos.MacOSWindowBridge
import top.ntutn.floatclock.net.NetSpeed
import top.ntutn.floatclock.net.humanBps
import java.awt.Dimension
import java.awt.GraphicsConfiguration
import java.awt.GraphicsDevice
import java.awt.GraphicsEnvironment
import java.awt.MouseInfo
import java.awt.Point
import java.awt.Toolkit
import java.awt.Window
import javax.swing.JDialog
import kotlin.math.ceil
import kotlin.time.Duration.Companion.milliseconds

private val logger = LoggerFactory.getLogger("ClockOverlayWindow")

private const val OVERLAY_WINDOW_TITLE_PREFIX = "__floatclock_overlay__"
private val REPOSITION_DELAYS = listOf(150.milliseconds, 500.milliseconds, 1200.milliseconds)
private val isMacOS = System.getProperty("os.name").startsWith("Mac", ignoreCase = true)

// 双击判定窗口，取系统（AWT）的双击间隔，缺省 300ms。
// 用 lazy 延迟取值，避免类初始化阶段初始化 AWT Toolkit（macOS 上需先设置 apple.awt.UIElement）。
private val DOUBLE_CLICK_INTERVAL_MS: Long by lazy {
    (Toolkit.getDefaultToolkit().getDesktopProperty("awt.multiClickInterval") as? Number)?.toLong() ?: 300L
}

internal data class OverlayTarget(
    val id: String,
    val graphicsConfiguration: GraphicsConfiguration,
)

@Composable
internal fun OverlayWindow(
    target: OverlayTarget,
    screenRevision: Int,
    text: String,
    appearance: ClockAppearance,
    digitalFontFamily: FontFamily?,
    netSpeed: NetSpeed?,
    onOpenContextMenu: (Point) -> Unit,
    onRandomColor: () -> Unit,
) {
    val graphicsConfiguration = target.graphicsConfiguration
    val windowTitle = "$OVERLAY_WINDOW_TITLE_PREFIX${target.id.hashCode().toUInt()}"

    // Content is measured independently of this provisional window size.
    var desiredWindowHeight by remember { mutableStateOf(180) }
    var desiredWindowWidth by remember { mutableStateOf(260) }

    SwingDialog(
        create = {
            ComposeDialog(graphicsConfiguration = graphicsConfiguration).apply {
                // POPUP is created as a non-activating NSPanel by OpenJDK on macOS.
                type = Window.Type.POPUP
                title = windowTitle
                isUndecorated = true
                isTransparent = true
                isResizable = false
                focusableWindowState = false
                isAutoRequestFocus = false
                isAlwaysOnTop = true
                defaultCloseOperation = JDialog.DISPOSE_ON_CLOSE

                // Ensure the native peer is created only after all immutable window
                // properties (especially type) have been applied.
                preferredSize = Dimension(desiredWindowWidth, desiredWindowHeight)
                pack()
                preferredSize = null
                setSize(desiredWindowWidth, desiredWindowHeight)
                moveToScreenBottomEnd(this, graphicsConfiguration)
            }
        },
        dispose = ComposeDialog::dispose,
        update = { dialog ->
            dialog.isAlwaysOnTop = true
            if (dialog.height != desiredWindowHeight || dialog.width != desiredWindowWidth) {
                logger.debug("Resizing overlay window to width={}, height={}", desiredWindowWidth, desiredWindowHeight)
                dialog.setSize(desiredWindowWidth, desiredWindowHeight)
                moveToScreenBottomEnd(dialog, graphicsConfiguration)
            }
        },
    ) {
        // 屏幕拓扑变化后，AWT 的 GraphicsConfiguration 几何信息可能滞后刷新，
        // 分几次延迟重新定位，确保窗口落回各自的屏幕。
        LaunchedEffect(screenRevision) {
            if (screenRevision == 0) return@LaunchedEffect
            REPOSITION_DELAYS.forEach { repositionDelay ->
                delay(repositionDelay)
                withContext(Dispatchers.Swing) {
                    moveToScreenBottomEnd(window, graphicsConfiguration)
                }
            }
        }

        FloatClockContent(
            windowTitle = windowTitle,
            text = text,
            appearance = appearance,
            digitalFontFamily = digitalFontFamily,
            netSpeed = netSpeed,
            onOpenContextMenu = onOpenContextMenu,
            onRandomColor = onRandomColor,
            onContentSizeChanged = { w, h ->
                if (w > 0 && h > 0) {
                    desiredWindowWidth = w
                    desiredWindowHeight = h
                }
            },
        )
    }
}

@Composable
private fun DialogWindowScope.FloatClockContent(
    windowTitle: String,
    text: String,
    appearance: ClockAppearance,
    digitalFontFamily: FontFamily?,
    netSpeed: NetSpeed?,
    onOpenContextMenu: (Point) -> Unit,
    onRandomColor: () -> Unit,
    onContentSizeChanged: (width: Int, height: Int) -> Unit = { _, _ -> },
) {
    val dialog = window
    val density = LocalDensity.current
    val contentSize = remember(appearance.style, appearance.showNetSpeed, appearance.showOutline, density) {
        ClockContentSize()
    }
    val fontFamily = if (appearance.style == "digital" && digitalFontFamily != null) digitalFontFamily else null

    Box(
        modifier = Modifier
            .fillMaxSize()
            .pointerInput(Unit) {
                var lastPrimaryClickAt = 0L
                awaitPointerEventScope {
                    while (true) {
                        val event = awaitPointerEvent()
                        if (event.type == PointerEventType.Press && event.buttons.isSecondaryPressed) {
                            event.changes.forEach { it.consume() }
                            MouseInfo.getPointerInfo()?.location?.let(onOpenContextMenu)
                        } else if (event.type == PointerEventType.Press && event.buttons.isPrimaryPressed) {
                            // 双击随机切换前景色。不 consume 事件，避免干扰 WindowDraggableArea 的拖动。
                            val now = System.currentTimeMillis()
                            if (now - lastPrimaryClickAt <= DOUBLE_CLICK_INTERVAL_MS) {
                                lastPrimaryClickAt = 0L
                                onRandomColor()
                            } else {
                                lastPrimaryClickAt = now
                            }
                        }
                    }
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        WindowDraggableArea {
            Box(
                modifier = Modifier
                    .layout { measurable, constraints ->
                        // Measure natural content before applying the current window constraints.
                        val placeable = measurable.measure(Constraints())
                        val size = contentSize.include(
                            ceil(placeable.width / density.density).toInt(),
                            ceil(placeable.height / density.density).toInt(),
                        )
                        onContentSizeChanged(size.width, size.height)
                        val width = constraints.constrainWidth(placeable.width)
                        val height = constraints.constrainHeight(placeable.height)
                        layout(width, height) {
                            placeable.placeRelative((width - placeable.width) / 2, (height - placeable.height) / 2)
                        }
                    }
                    .background(appearance.background)
                    .padding(horizontal = 10.dp, vertical = 6.dp),
                contentAlignment = Alignment.Center,
            ) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    OutlinedClockText(
                        text,
                        fontSize = 48.sp,
                        color = appearance.foreground,
                        fontFamily = fontFamily,
                        showOutline = appearance.showOutline,
                        outlineColor = appearance.outlineColor,
                        outlineOutsideWidth = 1.dp,
                    )
                    if (appearance.showNetSpeed) {
                        Spacer(Modifier.height(if (appearance.style == "digital") 8.dp else 2.dp))
                        OutlinedClockText(
                            text = "↓ ${netSpeed?.downBytesPerSec?.humanBps() ?: "--"}   ↑ ${netSpeed?.upBytesPerSec?.humanBps() ?: "--"}",
                            fontSize = 14.sp,
                            color = appearance.foreground,
                            fontFamily = fontFamily,
                            showOutline = appearance.showOutline,
                            outlineColor = appearance.outlineColor,
                            outlineOutsideWidth = 0.5.dp,
                        )
                    }
                }
            }
        }
    }

    if (isMacOS) {
        LaunchedEffect(dialog, windowTitle) {
            repeat(20) {
                val configured = withContext(Dispatchers.Default) {
                    MacOSWindowBridge.applyOverlayBehavior(windowTitle)
                }
                if (configured) {
                    return@LaunchedEffect
                }
                delay(50.milliseconds)
            }
            logger.warn("Unable to find the FloatClock NSWindow to configure: {}", windowTitle)
        }
    }
}

internal fun currentOverlayTargets(): List<OverlayTarget> {
    val graphicsEnvironment = GraphicsEnvironment.getLocalGraphicsEnvironment()
    if (isMacOS) {
        // A window has one physical screen position. Create one NSPanel per display so that
        // every display's independent full-screen Space has its own overlay instance.
        return graphicsEnvironment.screenDevices.mapIndexed { index, device ->
            OverlayTarget(stableDeviceId(device, index), device.defaultConfiguration)
        }
    }

    val currentDevice = runCatching { MouseInfo.getPointerInfo()?.device }.getOrNull()
    val device = currentDevice ?: graphicsEnvironment.defaultScreenDevice
    return listOf(OverlayTarget("main", device.defaultConfiguration))
}

private fun stableDeviceId(device: GraphicsDevice, fallbackIndex: Int): String =
    runCatching { device.iDstring }.getOrNull()?.takeIf { it.isNotBlank() }
        ?: "screen-$fallbackIndex"

private fun moveToScreenBottomEnd(window: Window, graphicsConfiguration: GraphicsConfiguration) {
    val screenBounds = graphicsConfiguration.bounds
    val screenInsets = Toolkit.getDefaultToolkit().getScreenInsets(graphicsConfiguration)
    val x = screenBounds.x + screenBounds.width - screenInsets.right - window.width
    val y = screenBounds.y + screenBounds.height - screenInsets.bottom - window.height
    window.setLocation(x, y)
}
