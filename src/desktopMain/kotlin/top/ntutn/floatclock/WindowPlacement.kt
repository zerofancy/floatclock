package top.ntutn.floatclock

import top.ntutn.floatclock.storage.SavedWindowPosition
import java.awt.Insets
import kotlin.math.ceil
import kotlin.math.floor

private const val MIN_USABLE_WORK_AREA_EXTENT = 100
private const val X11_WORKAREA_TUPLE_SIZE = 4

internal data class ScreenRect(
    val x: Int,
    val y: Int,
    val width: Int,
    val height: Int,
) {
    val right: Int get() = x + width
    val bottom: Int get() = y + height

    fun contains(px: Int, py: Int): Boolean =
        px in x until right && py in y until bottom

    fun intersect(other: ScreenRect): ScreenRect? {
        val left = maxOf(x, other.x)
        val top = maxOf(y, other.y)
        val rightEdge = minOf(right, other.right)
        val bottomEdge = minOf(bottom, other.bottom)
        val w = rightEdge - left
        val h = bottomEdge - top
        return if (w > 0 && h > 0) ScreenRect(left, top, w, h) else null
    }

    fun distanceSquaredTo(px: Int, py: Int): Long {
        val dx = when {
            px < x -> (x - px).toLong()
            px >= right -> (px - right + 1).toLong()
            else -> 0L
        }
        val dy = when {
            py < y -> (y - py).toLong()
            py >= bottom -> (py - bottom + 1).toLong()
            else -> 0L
        }
        return dx * dx + dy * dy
    }
}

internal data class DisplayInfo(
    val id: String,
    val bounds: ScreenRect,
    val workArea: ScreenRect,
    val isDefault: Boolean = false,
)

internal data class WindowLocation(
    val x: Int,
    val y: Int,
)

internal data class ResolvedWindowPlacement(
    val displayId: String,
    val location: WindowLocation,
)

/**
 * 根据屏幕区域与系统 insets 计算可用工作区（扣除任务栏 / Dock / 菜单栏）。
 * 当 AWT 返回全零或异常 insets（例如 Linux XWayland 或多屏 strut 错算）时，尝试回退到外部工作区。
 */
internal fun computeWorkArea(
    bounds: ScreenRect,
    insets: Insets?,
    fallbackPhysicalWorkArea: ScreenRect? = null,
    scaleX: Double = 1.0,
    scaleY: Double = 1.0,
): ScreenRect {
    val safeScaleX = if (scaleX > 0.0) scaleX else 1.0
    val safeScaleY = if (scaleY > 0.0) scaleY else 1.0

    val fromInsets = insets?.let { applyInsets(bounds, it) }
    val hasNonZeroInsets = insets != null &&
        (insets.top > 0 || insets.left > 0 || insets.bottom > 0 || insets.right > 0)

    if (hasNonZeroInsets && fromInsets != null && isUsableWorkArea(fromInsets, bounds)) {
        return fromInsets
    }

    if (fallbackPhysicalWorkArea != null) {
        val logicalFallback = scalePhysicalRect(fallbackPhysicalWorkArea, safeScaleX, safeScaleY)
        val intersected = bounds.intersect(logicalFallback)
        if (intersected != null && isUsableWorkArea(intersected, bounds)) {
            return intersected
        }
    }

    return if (fromInsets != null && isUsableWorkArea(fromInsets, bounds)) fromInsets else bounds
}

private fun applyInsets(bounds: ScreenRect, insets: Insets): ScreenRect? {
    val left = bounds.x + insets.left.coerceAtLeast(0)
    val top = bounds.y + insets.top.coerceAtLeast(0)
    val right = bounds.right - insets.right.coerceAtLeast(0)
    val bottom = bounds.bottom - insets.bottom.coerceAtLeast(0)
    val width = right - left
    val height = bottom - top
    return if (width > 0 && height > 0) ScreenRect(left, top, width, height) else null
}

private fun scalePhysicalRect(rect: ScreenRect, scaleX: Double, scaleY: Double): ScreenRect {
    val left = ceil(rect.x / scaleX).toInt()
    val top = ceil(rect.y / scaleY).toInt()
    val right = floor(rect.right / scaleX).toInt()
    val bottom = floor(rect.bottom / scaleY).toInt()
    return ScreenRect(
        x = left,
        y = top,
        width = (right - left).coerceAtLeast(0),
        height = (bottom - top).coerceAtLeast(0),
    )
}

private fun isUsableWorkArea(workArea: ScreenRect, bounds: ScreenRect): Boolean {
    val minWidth = minOf(bounds.width, MIN_USABLE_WORK_AREA_EXTENT)
    val minHeight = minOf(bounds.height, MIN_USABLE_WORK_AREA_EXTENT)
    return workArea.width >= minWidth && workArea.height >= minHeight
}

/**
 * 解析 `xprop -root _NET_CURRENT_DESKTOP _NET_WORKAREA` 输出，返回当前虚拟桌面的物理像素工作区。
 */
internal fun parseX11WorkArea(xpropOutput: String): ScreenRect? {
    var currentDesktop = 0
    var workAreaValues: List<Int>? = null

    for (rawLine in xpropOutput.lineSequence()) {
        val line = rawLine.trim()
        when {
            line.startsWith("_NET_CURRENT_DESKTOP") && '=' in line -> {
                val value = line.substringAfter('=').trim().split(',', ' ')
                    .firstOrNull { it.isNotBlank() }
                    ?.toIntOrNull()
                if (value != null && value >= 0) {
                    currentDesktop = value
                }
            }
            line.startsWith("_NET_WORKAREA") && '=' in line -> {
                val values = line.substringAfter('=')
                    .split(',')
                    .mapNotNull { it.trim().toIntOrNull() }
                if (values.size >= X11_WORKAREA_TUPLE_SIZE) {
                    workAreaValues = values
                }
            }
        }
    }

    val values = workAreaValues ?: return null
    val baseIndex = if ((currentDesktop + 1) * X11_WORKAREA_TUPLE_SIZE <= values.size) {
        currentDesktop * X11_WORKAREA_TUPLE_SIZE
    } else {
        0
    }
    val x = values[baseIndex]
    val y = values[baseIndex + 1]
    val width = values[baseIndex + 2]
    val height = values[baseIndex + 3]
    return if (width > 0 && height > 0) ScreenRect(x, y, width, height) else null
}

internal fun bottomEndLocation(
    workArea: ScreenRect,
    windowWidth: Int,
    windowHeight: Int,
): WindowLocation {
    val safeWidth = windowWidth.coerceAtLeast(0)
    val safeHeight = windowHeight.coerceAtLeast(0)
    return WindowLocation(
        x = (workArea.right - safeWidth).coerceAtLeast(workArea.x),
        y = (workArea.bottom - safeHeight).coerceAtLeast(workArea.y),
    )
}

internal fun clampLocation(
    x: Int,
    y: Int,
    windowWidth: Int,
    windowHeight: Int,
    workArea: ScreenRect,
): WindowLocation {
    val safeWidth = windowWidth.coerceAtLeast(0)
    val safeHeight = windowHeight.coerceAtLeast(0)
    val maxX = (workArea.right - safeWidth).coerceAtLeast(workArea.x)
    val maxY = (workArea.bottom - safeHeight).coerceAtLeast(workArea.y)
    return WindowLocation(
        x = x.coerceIn(workArea.x, maxX),
        y = y.coerceIn(workArea.y, maxY),
    )
}

/**
 * 解析悬浮窗应放置的目标显示器与坐标：
 * - 有保存位置且原屏幕仍在线时，裁剪到该屏幕工作区内；
 * - 无保存位置或原屏幕已断开时，回退到目标屏幕工作区右下角。
 */
internal fun resolveWindowPlacement(
    displays: List<DisplayInfo>,
    fallbackDisplayId: String?,
    lockedDisplayId: String?,
    savedPosition: SavedWindowPosition?,
    windowWidth: Int,
    windowHeight: Int,
): ResolvedWindowPlacement? {
    if (displays.isEmpty()) return null

    val fallbackDisplay = displays.firstOrNull { it.id == lockedDisplayId }
        ?: displays.firstOrNull { it.id == fallbackDisplayId }
        ?: displays.firstOrNull { it.isDefault }
        ?: displays.first()

    if (savedPosition == null) {
        return ResolvedWindowPlacement(
            displayId = fallbackDisplay.id,
            location = bottomEndLocation(fallbackDisplay.workArea, windowWidth, windowHeight),
        )
    }

    val targetDisplay = when {
        lockedDisplayId != null -> displays.firstOrNull { it.id == lockedDisplayId }
        savedPosition.displayId != null -> displays.firstOrNull { it.id == savedPosition.displayId }
        else -> displays.firstOrNull {
            it.bounds.contains(
                savedPosition.x + windowWidth / 2,
                savedPosition.y + windowHeight / 2,
            )
        }
    }

    if (targetDisplay == null) {
        return ResolvedWindowPlacement(
            displayId = fallbackDisplay.id,
            location = bottomEndLocation(fallbackDisplay.workArea, windowWidth, windowHeight),
        )
    }

    return ResolvedWindowPlacement(
        displayId = targetDisplay.id,
        location = clampLocation(
            x = savedPosition.x,
            y = savedPosition.y,
            windowWidth = windowWidth,
            windowHeight = windowHeight,
            workArea = targetDisplay.workArea,
        ),
    )
}

/**
 * 拖动过程中的目标屏幕判定与工作区裁剪：
 * - 若锁定屏幕（macOS 每屏独立悬浮窗），始终裁剪在锁定屏幕的工作区内；
 * - 否则跟随指针所在屏幕（指针离开所有屏幕时取最近屏幕），支持跨屏拖动并实时避让任务栏。
 */
internal fun resolveDragPlacement(
    displays: List<DisplayInfo>,
    lockedDisplayId: String?,
    pointerX: Int,
    pointerY: Int,
    rawX: Int,
    rawY: Int,
    windowWidth: Int,
    windowHeight: Int,
): ResolvedWindowPlacement? {
    if (displays.isEmpty()) return null

    val targetDisplay = if (lockedDisplayId != null) {
        displays.firstOrNull { it.id == lockedDisplayId } ?: displays.first()
    } else {
        findDisplayForPoint(displays, pointerX, pointerY)
    }

    return ResolvedWindowPlacement(
        displayId = targetDisplay.id,
        location = clampLocation(
            x = rawX,
            y = rawY,
            windowWidth = windowWidth,
            windowHeight = windowHeight,
            workArea = targetDisplay.workArea,
        ),
    )
}

internal fun findDisplayForPoint(displays: List<DisplayInfo>, px: Int, py: Int): DisplayInfo {
    return displays.firstOrNull { it.bounds.contains(px, py) }
        ?: displays.minBy { it.bounds.distanceSquaredTo(px, py) }
}

/**
 * 计算右键菜单或托盘菜单的弹出位置：
 * 默认在点击点右下方展开；空间不足时自动向左/向上翻转，并裁剪到所在屏幕工作区内。
 */
internal fun computePopupLocation(
    clickX: Int,
    clickY: Int,
    menuWidth: Int,
    menuHeight: Int,
    workArea: ScreenRect,
): WindowLocation {
    val safeWidth = menuWidth.coerceAtLeast(0)
    val safeHeight = menuHeight.coerceAtLeast(0)
    val preferredX = if (clickX + safeWidth <= workArea.right) {
        clickX
    } else {
        clickX - safeWidth
    }
    val preferredY = if (clickY + safeHeight <= workArea.bottom) {
        clickY
    } else {
        clickY - safeHeight
    }
    return clampLocation(
        x = preferredX,
        y = preferredY,
        windowWidth = safeWidth,
        windowHeight = safeHeight,
        workArea = workArea,
    )
}
