package top.ntutn.floatclock

import top.ntutn.floatclock.storage.SavedWindowPosition
import java.awt.Insets
import java.awt.image.BufferedImage
import java.awt.image.MultiResolutionImage
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull

class WindowPlacementTest {
    @Test
    fun computeWorkAreaRespectsTaskbarOnAllEdges() {
        val bounds = ScreenRect(0, 0, 1920, 1080)

        assertEquals(
            ScreenRect(0, 0, 1920, 1032),
            computeWorkArea(bounds, Insets(0, 0, 48, 0)),
        )
        assertEquals(
            ScreenRect(0, 40, 1920, 1040),
            computeWorkArea(bounds, Insets(40, 0, 0, 0)),
        )
        assertEquals(
            ScreenRect(64, 0, 1856, 1080),
            computeWorkArea(bounds, Insets(0, 64, 0, 0)),
        )
        assertEquals(
            ScreenRect(0, 0, 1856, 1080),
            computeWorkArea(bounds, Insets(0, 0, 0, 64)),
        )
        // macOS: 顶部菜单栏 + 底部 Dock
        assertEquals(
            ScreenRect(0, 25, 1440, 805),
            computeWorkArea(ScreenRect(0, 0, 1440, 900), Insets(25, 0, 70, 0)),
        )
    }

    @Test
    fun computeWorkAreaFallsBackToX11NetWorkAreaWhenInsetsZeroOrCorrupt() {
        val bounds = ScreenRect(0, 0, 1920, 1080)
        // HiDPI 2x 下的物理像素 _NET_WORKAREA (3840x2064) 换算为逻辑像素 1920x1032
        val physicalWorkArea = ScreenRect(0, 0, 3840, 2064)

        assertEquals(
            ScreenRect(0, 0, 1920, 1032),
            computeWorkArea(
                bounds = bounds,
                insets = Insets(0, 0, 0, 0),
                fallbackPhysicalWorkArea = physicalWorkArea,
                scaleX = 2.0,
                scaleY = 2.0,
            ),
        )

        // 异常过大的 inset（例如多屏 strut 错算导致工作区不足 100px）时安全回退
        assertEquals(
            ScreenRect(0, 0, 1920, 1032),
            computeWorkArea(
                bounds = bounds,
                insets = Insets(0, 0, 1040, 0),
                fallbackPhysicalWorkArea = physicalWorkArea,
                scaleX = 2.0,
                scaleY = 2.0,
            ),
        )

        // 两者都异常时回退到完整 bounds，不产生非法尺寸
        assertEquals(
            bounds,
            computeWorkArea(bounds = bounds, insets = Insets(0, 0, 1080, 0)),
        )
    }

    @Test
    fun parseX11WorkAreaSelectsCurrentDesktopAndIgnoresMalformedLines() {
        val multiDesktopOutput = """
            _NET_CURRENT_DESKTOP(CARDINAL) = 1
            _NET_WORKAREA(CARDINAL) = 0, 0, 1920, 1040, 0, 32, 1920, 1008
        """.trimIndent()
        assertEquals(ScreenRect(0, 32, 1920, 1008), parseX11WorkArea(multiDesktopOutput))

        val missingCurrentDesktop = """
            _NET_CURRENT_DESKTOP:  not found.
            _NET_WORKAREA(CARDINAL) = 0, 0, 3840, 2064
        """.trimIndent()
        assertEquals(ScreenRect(0, 0, 3840, 2064), parseX11WorkArea(missingCurrentDesktop))

        assertNull(parseX11WorkArea("_NET_WORKAREA:  not found."))
    }

    @Test
    fun defaultPlacementDocksAtBottomEndAboveTaskbarAndTracksResize() {
        val display = DisplayInfo(
            id = "display-0",
            bounds = ScreenRect(0, 0, 1920, 1080),
            workArea = ScreenRect(0, 0, 1920, 1032),
            isDefault = true,
        )

        val compact = resolveWindowPlacement(
            displays = listOf(display),
            fallbackDisplayId = display.id,
            lockedDisplayId = null,
            savedPosition = null,
            windowWidth = 200,
            windowHeight = 70,
        )
        assertEquals(ResolvedWindowPlacement("display-0", WindowLocation(1720, 962)), compact)

        // 打开网速后窗口变大，未拖动过时应保持紧贴工作区右下角
        val expanded = resolveWindowPlacement(
            displays = listOf(display),
            fallbackDisplayId = display.id,
            lockedDisplayId = null,
            savedPosition = null,
            windowWidth = 260,
            windowHeight = 100,
        )
        assertEquals(ResolvedWindowPlacement("display-0", WindowLocation(1660, 932)), expanded)
    }

    @Test
    fun savedPositionIsRestoredAndClampedAgainstTaskbarOnResizeOrTaskbarChange() {
        val display = DisplayInfo(
            id = "display-0",
            bounds = ScreenRect(0, 0, 1920, 1080),
            workArea = ScreenRect(60, 40, 1860, 992), // 左/上/下均有任务栏留白
            isDefault = true,
        )

        // 正常区域保持用户位置
        val kept = resolveWindowPlacement(
            displays = listOf(display),
            fallbackDisplayId = display.id,
            lockedDisplayId = null,
            savedPosition = SavedWindowPosition(500, 300, "display-0"),
            windowWidth = 220,
            windowHeight = 80,
        )
        assertEquals(ResolvedWindowPlacement("display-0", WindowLocation(500, 300)), kept)

        // 保存的位置落入左上任务栏时裁剪到工作区起点
        val clampedTopLeft = resolveWindowPlacement(
            displays = listOf(display),
            fallbackDisplayId = display.id,
            lockedDisplayId = null,
            savedPosition = SavedWindowPosition(10, 10, "display-0"),
            windowWidth = 220,
            windowHeight = 80,
        )
        assertEquals(ResolvedWindowPlacement("display-0", WindowLocation(60, 40)), clampedTopLeft)

        // 窗口在底部边缘增高（例如开启网速）时向上避让底部任务栏，不盖住任务栏
        val clampedBottomRight = resolveWindowPlacement(
            displays = listOf(display),
            fallbackDisplayId = display.id,
            lockedDisplayId = null,
            savedPosition = SavedWindowPosition(1750, 980, "display-0"),
            windowWidth = 240,
            windowHeight = 110,
        )
        assertEquals(ResolvedWindowPlacement("display-0", WindowLocation(1680, 922)), clampedBottomRight)
    }

    @Test
    fun disconnectedDisplayFallsBackToCurrentDisplayBottomEnd() {
        val primary = DisplayInfo(
            id = "display-0",
            bounds = ScreenRect(0, 0, 1920, 1080),
            workArea = ScreenRect(0, 0, 1920, 1032),
            isDefault = true,
        )
        val external = DisplayInfo(
            id = "display-1",
            bounds = ScreenRect(-1920, 0, 1920, 1080),
            workArea = ScreenRect(-1920, 0, 1920, 1040),
            isDefault = false,
        )
        val savedOnExternal = SavedWindowPosition(-1800, 200, "display-1")

        // 外接屏在线时准确恢复到负坐标外接屏
        val restored = resolveWindowPlacement(
            displays = listOf(primary, external),
            fallbackDisplayId = primary.id,
            lockedDisplayId = null,
            savedPosition = savedOnExternal,
            windowWidth = 200,
            windowHeight = 80,
        )
        assertEquals(ResolvedWindowPlacement("display-1", WindowLocation(-1800, 200)), restored)

        // 外接屏断开后回退到当前屏幕工作区右下角
        val fallback = resolveWindowPlacement(
            displays = listOf(primary),
            fallbackDisplayId = primary.id,
            lockedDisplayId = null,
            savedPosition = savedOnExternal,
            windowWidth = 200,
            windowHeight = 80,
        )
        assertEquals(ResolvedWindowPlacement("display-0", WindowLocation(1720, 952)), fallback)
    }

    @Test
    fun dragPlacementCrossesDisplaysWhenUnlockedAndStaysInsideLockedDisplay() {
        val left = DisplayInfo(
            id = "display-left",
            bounds = ScreenRect(0, 0, 1920, 1080),
            workArea = ScreenRect(0, 0, 1920, 1032),
            isDefault = true,
        )
        val right = DisplayInfo(
            id = "display-right",
            bounds = ScreenRect(1920, 0, 2560, 1440),
            workArea = ScreenRect(1920, 32, 2560, 1360),
            isDefault = false,
        )

        // Windows/Linux（不锁屏）：指针跨入右屏后切换到右屏并避开右屏任务栏
        val crossed = resolveDragPlacement(
            displays = listOf(left, right),
            lockedDisplayId = null,
            pointerX = 2050,
            pointerY = 10,
            rawX = 1980,
            rawY = 5,
            windowWidth = 200,
            windowHeight = 80,
        )
        assertEquals(ResolvedWindowPlacement("display-right", WindowLocation(1980, 32)), crossed)

        // macOS（锁定单屏）：即便指针移出本屏，窗口仍留在锁定屏幕的工作区内
        val locked = resolveDragPlacement(
            displays = listOf(left, right),
            lockedDisplayId = "display-left",
            pointerX = 2050,
            pointerY = 1070,
            rawX = 1980,
            rawY = 1050,
            windowWidth = 200,
            windowHeight = 80,
        )
        assertEquals(ResolvedWindowPlacement("display-left", WindowLocation(1720, 952)), locked)
    }

    @Test
    fun computePopupLocationFlipsAndClampsForTrayAndCornerClicks() {
        // Windows / KDE 右下角托盘：向上向左翻转，紧贴任务栏上方
        assertEquals(
            WindowLocation(1670, 712),
            computePopupLocation(
                clickX = 1850,
                clickY = 1055,
                menuWidth = 180,
                menuHeight = 320,
                workArea = ScreenRect(0, 0, 1920, 1032),
            ),
        )

        // macOS / GNOME 右上角菜单栏托盘：向左翻转并贴近菜单栏下方
        assertEquals(
            WindowLocation(1200, 25),
            computePopupLocation(
                clickX = 1380,
                clickY = 12,
                menuWidth = 180,
                menuHeight = 320,
                workArea = ScreenRect(0, 25, 1440, 875),
            ),
        )

        // 屏幕中央右键：保持在点击点右下方
        assertEquals(
            WindowLocation(800, 400),
            computePopupLocation(
                clickX = 800,
                clickY = 400,
                menuWidth = 180,
                menuHeight = 320,
                workArea = ScreenRect(0, 0, 1920, 1032),
            ),
        )
    }

    @Test
    fun buildMultiResolutionTrayImageProducesCrispVariants() {
        val source = BufferedImage(256, 256, BufferedImage.TYPE_INT_ARGB)
        val raw = buildMultiResolutionTrayImage(source, baseSize = 24, preferredSizes = listOf(16, 24, 48, 24))
        val image = assertIs<MultiResolutionImage>(raw)
        assertEquals(listOf(16, 24, 48), image.resolutionVariants.map { it.getWidth(null) })
        assertEquals(listOf(16, 24, 48), image.resolutionVariants.map { it.getHeight(null) })
        assertEquals(24, raw.getWidth(null))
        assertEquals(24, raw.getHeight(null))
    }
}
