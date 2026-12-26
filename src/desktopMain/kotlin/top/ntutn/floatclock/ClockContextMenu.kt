package top.ntutn.floatclock

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.swing.Swing
import kotlinx.coroutines.withContext
import java.awt.MouseInfo
import java.awt.Point
import java.awt.Window
import javax.swing.ButtonGroup
import javax.swing.JCheckBoxMenuItem
import javax.swing.JMenu
import javax.swing.JMenuItem
import javax.swing.JPopupMenu
import javax.swing.JRadioButtonMenuItem
import javax.swing.SwingUtilities
import javax.swing.event.PopupMenuEvent
import javax.swing.event.PopupMenuListener
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TimeMark
import kotlin.time.TimeSource

private val MENU_DISMISS_TIMEOUT = 1200.milliseconds
private val TRAY_MENU_INITIAL_GRACE = 2500.milliseconds
private val MENU_DISMISS_POLL_INTERVAL = 100.milliseconds

private val BACKGROUND_LABELS = linkedMapOf(
    "transparent" to "透明",
    "black" to "黑色",
    "white" to "白色",
)

internal fun createBackgroundMenuItems(): Map<String, JCheckBoxMenuItem> =
    BackgroundColors.mapValues { (name, color) ->
        JCheckBoxMenuItem(BACKGROUND_LABELS.getValue(name)).applyColorSwatch(color)
    }

internal fun createOutlineMenuItems(): Map<String, JRadioButtonMenuItem> =
    OutlineColors.mapValues { (name, color) ->
        JRadioButtonMenuItem(BACKGROUND_LABELS.getValue(name)).applyColorSwatch(color)
    }

internal fun populateOutlineMenu(
    outlineMenu: JMenu,
    showOutlineMenuItem: JCheckBoxMenuItem,
    outlineMenuItems: Map<String, JRadioButtonMenuItem>,
    onToggleOutline: (Boolean) -> Unit,
    onSelectOutlineColor: (String) -> Unit,
) {
    showOutlineMenuItem.addActionListener {
        onToggleOutline(showOutlineMenuItem.isSelected)
    }
    outlineMenu.add(showOutlineMenuItem)
    outlineMenu.addSeparator()
    val outlineGroup = ButtonGroup()
    outlineMenuItems.forEach { (name, item) ->
        outlineGroup.add(item)
        item.addActionListener { onSelectOutlineColor(name) }
        outlineMenu.add(item)
    }
}

internal fun syncOutlineMenuState(
    outlineMenu: JMenu,
    showOutlineMenuItem: JCheckBoxMenuItem,
    outlineMenuItems: Map<String, JRadioButtonMenuItem>,
    appearance: ClockAppearance,
    ready: Boolean,
) {
    showOutlineMenuItem.isSelected = appearance.showOutline
    showOutlineMenuItem.isEnabled = ready
    outlineMenu.isEnabled = ready
    outlineMenuItems.forEach { (name, item) ->
        item.isSelected = name == appearance.outlineName
        item.isEnabled = ready && appearance.showOutline
    }
}

private fun <T : JMenuItem> T.applyColorSwatch(color: Color): T = apply {
    if (color.alpha > 0f) {
        val swatchIcon = ColorSwatchIcon(color.toArgb())
        icon = swatchIcon
        disabledIcon = swatchIcon
    }
}

/**
 * 悬浮窗共享的 Swing 右键上下文菜单。所有 UI 状态变更应在 EDT 上执行。
 */
internal class ClockContextMenu(
    private val settings: ClockSettings,
    private val scope: CoroutineScope,
    private val autoStartSupported: Boolean,
    private val onResetPosition: (String?) -> Unit,
    private val onCheckUpdate: () -> Unit,
    private val onShowAbout: () -> Unit,
    private val onExit: () -> Unit,
) {
    private val foregroundMenu = ForegroundColorMenu(ForegroundPalette.load(), settings)
    private val styleMenuDigitalItem = JCheckBoxMenuItem("数码管样式")
    private val styleMenuNormalItem = JCheckBoxMenuItem("普通样式")
    private val showNetSpeedMenuItem = JCheckBoxMenuItem("显示网速")
    private val resetPositionMenuItem = JMenuItem("重置位置")
    private val showOutlineMenuItem = JCheckBoxMenuItem("显示描边")
    private val outlineMenu = JMenu("描边颜色")
    private val backgroundMenu = JMenu("背景色")
    private val outlineMenuItems = createOutlineMenuItems()
    private val backgroundMenuItems = createBackgroundMenuItems()
    private val loginItemMenuItem = JCheckBoxMenuItem("开机启动")
    private var activeTargetId: String? = MAIN_OVERLAY_ID

    val popupMenu: JPopupMenu = JPopupMenu().apply {
        add(buildStyleMenu())
        addSeparator()
        add(foregroundMenu.menu)
        add(buildBackgroundMenu())
        populateOutlineMenu(
            outlineMenu = outlineMenu,
            showOutlineMenuItem = showOutlineMenuItem,
            outlineMenuItems = outlineMenuItems,
            onToggleOutline = { selected -> settings.update { it.copy(showOutline = selected) } },
            onSelectOutlineColor = { name -> settings.update { it.copy(outlineColor = name) } },
        )
        add(outlineMenu)
        addSeparator()
        showNetSpeedMenuItem.addActionListener {
            val selected = showNetSpeedMenuItem.isSelected
            settings.update { it.copy(showNetSpeed = selected) }
        }
        add(showNetSpeedMenuItem)
        resetPositionMenuItem.addActionListener {
            onResetPosition(activeTargetId)
        }
        add(resetPositionMenuItem)
        if (autoStartSupported) {
            addSeparator()
            loginItemMenuItem.addActionListener {
                // JCheckBoxMenuItem auto-toggles on click; isSelected is now the NEW desired state.
                val target = loginItemMenuItem.isSelected
                scope.launch {
                    val success = withContext(Dispatchers.Default) {
                        AutoStart.setEnabled(target)
                    }
                    if (!success) {
                        // Revert the auto-toggle if the operation failed.
                        withContext(Dispatchers.Swing) {
                            loginItemMenuItem.isSelected = !target
                        }
                    }
                }
            }
            add(loginItemMenuItem)
        }
        addSeparator()
        add("检查更新").addActionListener { onCheckUpdate() }
        add("关于").addActionListener { onShowAbout() }
        add("退出").addActionListener { onExit() }
        installAutoDismiss(this)
    }

    fun syncAppearance(appearance: ClockAppearance, ready: Boolean) {
        foregroundMenu.refresh()
        styleMenuDigitalItem.isSelected = appearance.style == "digital"
        styleMenuNormalItem.isSelected = appearance.style == "normal"
        showNetSpeedMenuItem.isSelected = appearance.showNetSpeed
        resetPositionMenuItem.isEnabled = ready
        syncOutlineMenuState(outlineMenu, showOutlineMenuItem, outlineMenuItems, appearance, ready)
        backgroundMenu.isEnabled = ready && !appearance.showOutline
        backgroundMenu.text = if (appearance.showOutline) "背景色（描边时固定透明）" else "背景色"
        backgroundMenuItems.forEach { (name, item) ->
            item.isSelected = BackgroundColors.getValue(name) == appearance.background
        }
    }

    fun syncAutoStart(enabled: Boolean) {
        loginItemMenuItem.isSelected = enabled
    }

    fun applyRandomColor() {
        foregroundMenu.applyRandomColor()
    }

    fun showAt(targetId: String?, location: Point) {
        SwingUtilities.invokeLater {
            showMenuOnEdt(targetId, location)
        }
    }

    fun toggleAt(targetId: String?, location: Point) {
        SwingUtilities.invokeLater {
            if (popupMenu.isVisible) {
                popupMenu.isVisible = false
            } else {
                showMenuOnEdt(targetId, location)
            }
        }
    }

    private fun showMenuOnEdt(targetId: String?, location: Point) {
        activeTargetId = targetId
        if (popupMenu.isVisible) {
            popupMenu.isVisible = false
        }
        val size = popupMenu.preferredSize
        val displays = queryDisplaySnapshots().map { it.info }
        val adjusted = if (displays.isNotEmpty()) {
            val display = findDisplayForPoint(displays, location.x, location.y)
            val loc = computePopupLocation(location.x, location.y, size.width, size.height, display.workArea)
            Point(loc.x, loc.y)
        } else {
            location
        }
        popupMenu.location = adjusted
        popupMenu.invoker = popupMenu
        popupMenu.isVisible = true
        SwingUtilities.getWindowAncestor(popupMenu)?.toFront()
    }

    private fun buildStyleMenu(): JMenu = JMenu("时钟样式").apply {
        styleMenuDigitalItem.addActionListener {
            styleMenuDigitalItem.isSelected = true
            settings.update { it.copy(theme = "digital") }
        }
        styleMenuNormalItem.addActionListener {
            styleMenuNormalItem.isSelected = true
            settings.update { it.copy(theme = "normal") }
        }
        add(styleMenuDigitalItem)
        add(styleMenuNormalItem)
    }

    private fun buildBackgroundMenu(): JMenu = backgroundMenu.apply {
        backgroundMenuItems.forEach { (name, item) ->
            item.addActionListener {
                item.isSelected = true
                if (!settings.model.showOutline) {
                    settings.update { it.copy(backgroundColor = name) }
                }
            }
            add(item)
        }
    }

    // 鼠标移出悬浮窗与菜单区域超过 1.2s 后自动关闭上下文菜单。
    // 应用为 LSUIElement 且悬浮窗 focusableWindowState=false，
    // 无法通过焦点丢失事件检测外部点击，故采用位置超时方案。
    private fun installAutoDismiss(menu: JPopupMenu) {
        var dismissJob: Job? = null
        menu.addPopupMenuListener(object : PopupMenuListener {
            override fun popupMenuWillBecomeVisible(e: PopupMenuEvent?) {
                val openedFromTray = activeTargetId == null
                dismissJob = scope.launch {
                    var enteredAppWindow = false
                    var outsideSince: TimeMark? = null
                    while (menu.isVisible) {
                        delay(MENU_DISMISS_POLL_INTERVAL)
                        val inSafeZone = withContext(Dispatchers.Swing) {
                            isPointerInAnyAppWindow()
                        }
                        if (inSafeZone) {
                            enteredAppWindow = true
                            outsideSince = null
                        } else if (outsideSince == null) {
                            outsideSince = TimeSource.Monotonic.markNow()
                        } else {
                            val timeout = if (openedFromTray && !enteredAppWindow) {
                                TRAY_MENU_INITIAL_GRACE
                            } else {
                                MENU_DISMISS_TIMEOUT
                            }
                            if (outsideSince.elapsedNow() >= timeout) {
                                withContext(Dispatchers.Swing) {
                                    if (menu.isVisible) menu.isVisible = false
                                }
                                break
                            }
                        }
                    }
                }
            }

            override fun popupMenuWillBecomeInvisible(e: PopupMenuEvent?) {
                dismissJob?.cancel()
                dismissJob = null
            }

            override fun popupMenuCanceled(e: PopupMenuEvent?) {}
        })
    }
}

/**
 * 鼠标指针是否落在本应用任一可见窗口内（悬浮窗、上下文菜单及其子菜单等）。
 * 用于判断鼠标是否离开了菜单交互区域。必须在 EDT 上调用。
 */
private fun isPointerInAnyAppWindow(): Boolean {
    val pointerLoc = MouseInfo.getPointerInfo()?.location ?: return false
    return Window.getWindows().any { it.isShowing && it.bounds.contains(pointerLoc) }
}
