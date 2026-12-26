package top.ntutn.floatclock

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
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
import top.ntutn.floatclock.storage.SavedWindowPosition
import java.awt.Dimension
import java.awt.GraphicsConfiguration
import java.awt.MouseInfo
import java.awt.Point
import java.awt.Toolkit
import java.awt.Window
import javax.swing.JDialog
import kotlin.math.ceil
import kotlin.time.Duration.Companion.milliseconds

private val logger = LoggerFactory.getLogger("ClockOverlayWindow")

internal const val MAIN_OVERLAY_ID = "main"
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
    val lockedDisplayId: String?,
    val fallbackDisplayId: String?,
    val graphicsConfiguration: GraphicsConfiguration,
)

private data class PlacementRequest(
    val displays: List<DisplayInfo>,
    val fallbackDisplayId: String?,
    val savedPosition: SavedWindowPosition?,
    val width: Int,
    val height: Int,
    val resetRevision: Int,
)

@Composable
internal fun OverlayWindow(
    target: OverlayTarget,
    displays: List<DisplayInfo>,
    screenRevision: Int,
    resetRevision: Int,
    savedPosition: SavedWindowPosition?,
    text: String,
    appearance: ClockAppearance,
    digitalFontFamily: FontFamily?,
    netSpeed: NetSpeed?,
    onOpenContextMenu: (targetId: String, location: Point) -> Unit,
    onPositionCommitted: (targetId: String, position: SavedWindowPosition) -> Unit,
    onRandomColor: () -> Unit,
) {
    val windowTitle = "$OVERLAY_WINDOW_TITLE_PREFIX${target.id.hashCode().toUInt()}"

    // Content is measured independently of this provisional window size.
    var desiredWindowHeight by remember { mutableStateOf(180) }
    var desiredWindowWidth by remember { mutableStateOf(260) }

    val latestTarget by rememberUpdatedState(target)
    val latestSavedPosition by rememberUpdatedState(savedPosition)
    val latestWidth by rememberUpdatedState(desiredWindowWidth)
    val latestHeight by rememberUpdatedState(desiredWindowHeight)
    val latestOnPositionCommitted by rememberUpdatedState(onPositionCommitted)

    val dragController = remember(target.id) {
        WindowDragController(
            lockedDisplayId = target.lockedDisplayId,
            onPositionCommitted = { position -> latestOnPositionCommitted(target.id, position) },
        )
    }
    var lastAppliedPlacement by remember { mutableStateOf<PlacementRequest?>(null) }

    SwingDialog(
        create = {
            ComposeDialog(graphicsConfiguration = target.graphicsConfiguration).apply {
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
                applyWindowPlacement(
                    window = this,
                    displays = displays,
                    target = target,
                    savedPosition = savedPosition,
                    windowWidth = desiredWindowWidth,
                    windowHeight = desiredWindowHeight,
                )
            }
        },
        dispose = { dialog ->
            dragController.cancel()
            dialog.dispose()
        },
        update = { dialog ->
            dialog.isAlwaysOnTop = true
            val sizeChanged = dialog.height != desiredWindowHeight || dialog.width != desiredWindowWidth
            if (sizeChanged) {
                logger.debug("Resizing overlay window to width={}, height={}", desiredWindowWidth, desiredWindowHeight)
                dialog.setSize(desiredWindowWidth, desiredWindowHeight)
            }

            val placementRequest = PlacementRequest(
                displays = displays,
                fallbackDisplayId = target.fallbackDisplayId,
                savedPosition = savedPosition,
                width = desiredWindowWidth,
                height = desiredWindowHeight,
                resetRevision = resetRevision,
            )
            if (!dragController.isDragging && (sizeChanged || lastAppliedPlacement != placementRequest)) {
                applyWindowPlacement(
                    window = dialog,
                    displays = displays,
                    target = target,
                    savedPosition = savedPosition,
                    windowWidth = desiredWindowWidth,
                    windowHeight = desiredWindowHeight,
                )
                lastAppliedPlacement = placementRequest
            }
        },
    ) {
        DisposableEffect(window, dragController) {
            onDispose { dragController.cancel() }
        }

        // 屏幕拓扑或任务栏变化后，AWT 的 GraphicsConfiguration / insets 可能滞后刷新，
        // 分几次延迟重新查询工作区并应用定位，确保窗口始终避开任务栏并落在目标屏幕上。
        LaunchedEffect(screenRevision) {
            if (screenRevision == 0) return@LaunchedEffect
            REPOSITION_DELAYS.forEach { repositionDelay ->
                delay(repositionDelay)
                val linuxWorkArea = withContext(Dispatchers.Default) { refreshLinuxNetWorkArea() }
                withContext(Dispatchers.Swing) {
                    if (!dragController.isDragging) {
                        val freshDisplays = queryDisplaySnapshots(linuxWorkArea).map { it.info }
                        applyWindowPlacement(
                            window = window,
                            displays = freshDisplays,
                            target = latestTarget,
                            savedPosition = latestSavedPosition,
                            windowWidth = latestWidth,
                            windowHeight = latestHeight,
                        )
                    }
                }
            }
        }

        FloatClockContent(
            targetId = target.id,
            windowTitle = windowTitle,
            dragController = dragController,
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
    targetId: String,
    windowTitle: String,
    dragController: WindowDragController,
    text: String,
    appearance: ClockAppearance,
    digitalFontFamily: FontFamily?,
    netSpeed: NetSpeed?,
    onOpenContextMenu: (targetId: String, location: Point) -> Unit,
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
            .pointerInput(targetId, dialog, dragController) {
                var lastPrimaryClickAt = 0L
                awaitPointerEventScope {
                    while (true) {
                        val event = awaitPointerEvent()
                        if (event.type == PointerEventType.Press && event.buttons.isSecondaryPressed) {
                            event.changes.forEach { it.consume() }
                            MouseInfo.getPointerInfo()?.location?.let { onOpenContextMenu(targetId, it) }
                        } else if (event.type == PointerEventType.Press && event.buttons.isPrimaryPressed) {
                            val now = System.currentTimeMillis()
                            if (now - lastPrimaryClickAt <= DOUBLE_CLICK_INTERVAL_MS) {
                                lastPrimaryClickAt = 0L
                                dragController.cancel()
                                onRandomColor()
                            } else {
                                lastPrimaryClickAt = now
                                dragController.start(dialog) {
                                    // 发生实际拖动后取消双击计时，避免拖完紧接点击误触换色。
                                    lastPrimaryClickAt = 0L
                                }
                            }
                        }
                    }
                }
            },
        contentAlignment = Alignment.Center,
    ) {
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

internal fun currentOverlayTargets(
    snapshots: List<DisplaySnapshot>,
    savedPositions: Map<String, SavedWindowPosition>,
): List<OverlayTarget> {
    if (snapshots.isEmpty()) return emptyList()
    if (isMacOS) {
        // A window has one physical screen position. Create one NSPanel per display so that
        // every display's independent full-screen Space has its own overlay instance.
        return snapshots.map { snapshot ->
            OverlayTarget(
                id = snapshot.info.id,
                lockedDisplayId = snapshot.info.id,
                fallbackDisplayId = snapshot.info.id,
                graphicsConfiguration = snapshot.graphicsConfiguration,
            )
        }
    }

    val savedDisplayId = savedPositions[MAIN_OVERLAY_ID]?.displayId
    val pointerDisplayId = currentPointerDisplayId(snapshots)
    val fallbackSnapshot = snapshots.firstOrNull { it.info.id == pointerDisplayId }
        ?: snapshots.firstOrNull { it.info.isDefault }
        ?: snapshots.first()
    val initialSnapshot = savedDisplayId?.let { id -> snapshots.firstOrNull { it.info.id == id } }
        ?: fallbackSnapshot

    return listOf(
        OverlayTarget(
            id = MAIN_OVERLAY_ID,
            lockedDisplayId = null,
            fallbackDisplayId = fallbackSnapshot.info.id,
            graphicsConfiguration = initialSnapshot.graphicsConfiguration,
        ),
    )
}

private fun applyWindowPlacement(
    window: Window,
    displays: List<DisplayInfo>,
    target: OverlayTarget,
    savedPosition: SavedWindowPosition?,
    windowWidth: Int,
    windowHeight: Int,
) {
    val placement = resolveWindowPlacement(
        displays = displays,
        fallbackDisplayId = target.fallbackDisplayId,
        lockedDisplayId = target.lockedDisplayId,
        savedPosition = savedPosition,
        windowWidth = windowWidth,
        windowHeight = windowHeight,
    ) ?: return

    if (window.x != placement.location.x || window.y != placement.location.y) {
        logger.debug(
            "Positioning overlay window ({}) on display={} to x={}, y={}, size={}x{}",
            target.id,
            placement.displayId,
            placement.location.x,
            placement.location.y,
            windowWidth,
            windowHeight,
        )
        window.setLocation(placement.location.x, placement.location.y)
    }
}
