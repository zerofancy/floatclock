package top.ntutn.floatclock

import org.slf4j.LoggerFactory
import top.ntutn.floatclock.storage.SavedWindowPosition
import java.awt.MouseInfo
import java.awt.Point
import java.awt.Window
import java.awt.event.InputEvent
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.awt.event.MouseMotionAdapter
import kotlin.math.abs

private val logger = LoggerFactory.getLogger("WindowDragController")
private const val DRAG_THRESHOLD_PX = 3

/**
 * 悬浮窗拖动控制器：在拖动时实时按目标屏幕工作区裁剪，避免拖入任务栏/Dock/菜单栏，
 * 并在松手后提交一次持久化位置。所有方法均应在 EDT 上调用。
 */
internal class WindowDragController(
    private val lockedDisplayId: String?,
    private val onPositionCommitted: (SavedWindowPosition) -> Unit,
) {
    var isDragging: Boolean = false
        private set

    private var activeWindow: Window? = null
    private var dragStartPointer: Point? = null
    private var dragStartWindow: Point? = null
    private var dragDisplays: List<DisplayInfo> = emptyList()
    private var hasMoved: Boolean = false
    private var lastPlacement: ResolvedWindowPlacement? = null
    private var onDragStarted: (() -> Unit)? = null

    private val motionListener = object : MouseMotionAdapter() {
        override fun mouseDragged(e: MouseEvent?) {
            if (e != null && (e.modifiersEx and InputEvent.BUTTON1_DOWN_MASK) == 0) {
                finish(commit = true)
                return
            }
            handleDrag()
        }
    }

    private val releaseListener = object : MouseAdapter() {
        override fun mouseReleased(e: MouseEvent?) {
            finish(commit = true)
        }
    }

    fun start(window: Window, onDragStarted: () -> Unit) {
        finish(commit = false)
        val pointer = runCatching { MouseInfo.getPointerInfo()?.location }.getOrNull() ?: return
        activeWindow = window
        dragStartPointer = pointer
        dragStartWindow = window.location
        dragDisplays = queryDisplaySnapshots().map { it.info }
        hasMoved = false
        lastPlacement = null
        this.onDragStarted = onDragStarted
        isDragging = true
        window.addMouseMotionListener(motionListener)
        window.addMouseListener(releaseListener)
    }

    fun cancel() {
        finish(commit = false)
    }

    private fun handleDrag() {
        val window = activeWindow ?: return
        val startPointer = dragStartPointer ?: return
        val startWindow = dragStartWindow ?: return
        val pointer = runCatching { MouseInfo.getPointerInfo()?.location }.getOrNull() ?: return

        val dx = pointer.x - startPointer.x
        val dy = pointer.y - startPointer.y
        if (!hasMoved) {
            if (abs(dx) < DRAG_THRESHOLD_PX && abs(dy) < DRAG_THRESHOLD_PX) return
            hasMoved = true
            onDragStarted?.invoke()
        }

        val placement = resolveDragPlacement(
            displays = dragDisplays,
            lockedDisplayId = lockedDisplayId,
            pointerX = pointer.x,
            pointerY = pointer.y,
            rawX = startWindow.x + dx,
            rawY = startWindow.y + dy,
            windowWidth = window.width,
            windowHeight = window.height,
        ) ?: return

        lastPlacement = placement
        if (window.x != placement.location.x || window.y != placement.location.y) {
            window.setLocation(placement.location.x, placement.location.y)
        }
    }

    private fun finish(commit: Boolean) {
        val window = activeWindow
        if (window != null) {
            window.removeMouseMotionListener(motionListener)
            window.removeMouseListener(releaseListener)
        }
        val committed = if (commit && hasMoved) lastPlacement else null
        activeWindow = null
        dragStartPointer = null
        dragStartWindow = null
        dragDisplays = emptyList()
        hasMoved = false
        lastPlacement = null
        onDragStarted = null
        isDragging = false

        if (committed != null) {
            logger.debug(
                "Committed overlay position: display={}, x={}, y={}",
                committed.displayId,
                committed.location.x,
                committed.location.y,
            )
            onPositionCommitted(
                SavedWindowPosition(
                    x = committed.location.x,
                    y = committed.location.y,
                    displayId = committed.displayId,
                ),
            )
        }
    }
}
