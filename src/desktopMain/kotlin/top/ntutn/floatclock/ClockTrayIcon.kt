package top.ntutn.floatclock

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.swing.Swing
import kotlinx.coroutines.withContext
import org.slf4j.LoggerFactory
import top.ntutn.floatclock.linux.LinuxStatusNotifierTray
import java.awt.Image
import java.awt.MouseInfo
import java.awt.Point
import java.awt.RenderingHints
import java.awt.SystemTray
import java.awt.TrayIcon
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.awt.image.BaseMultiResolutionImage
import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import javax.imageio.ImageIO
import javax.swing.SwingUtilities

private val logger = LoggerFactory.getLogger("ClockTrayIcon")
private val isLinux = System.getProperty("os.name").startsWith("Linux", ignoreCase = true)
private val TRAY_ICON_SIZES = listOf(16, 20, 24, 32, 48, 64)

/**
 * 封装系统托盘图标的生命周期，复用现有的 Swing 右键菜单：
 * - Linux 优先使用原生 D-Bus `StatusNotifierItem`（全透明高清图标，支持 KDE/GNOME/deepin/XFCE 与 Wayland）；
 * - Windows / macOS 或无 SNI 宿主的 Linux 回退到 AWT `SystemTray`。
 */
internal class ClockTrayIcon private constructor(
    private val onRemove: () -> Unit,
) {
    fun remove() {
        onRemove()
    }

    companion object {
        suspend fun install(
            iconBytes: ByteArray?,
            tooltip: String,
            onToggleMenu: (Point) -> Unit,
        ): ClockTrayIcon? {
            val sourceImage = withContext(Dispatchers.Default) {
                decodeIconImage(iconBytes)
            }
            if (sourceImage == null) {
                logger.warn("Unable to decode tray icon image; skipping tray icon installation")
                return null
            }

            if (isLinux) {
                val sniTray = withContext(Dispatchers.Default) {
                    LinuxStatusNotifierTray.install(
                        sourceImage = sourceImage,
                        title = tooltip,
                        scaleDown = ::scaleDownCrisply,
                        onToggleMenu = onToggleMenu,
                    )
                }
                if (sniTray != null) {
                    return ClockTrayIcon { sniTray.close() }
                }
            }

            return withContext(Dispatchers.Swing) {
                installAwtTray(sourceImage, tooltip, onToggleMenu)
            }
        }

        private fun installAwtTray(
            sourceImage: BufferedImage,
            tooltip: String,
            onToggleMenu: (Point) -> Unit,
        ): ClockTrayIcon? {
            if (!SystemTray.isSupported()) {
                logger.info("System tray is not supported on this platform")
                return null
            }

            return runCatching {
                val systemTray = SystemTray.getSystemTray()
                val traySize = systemTray.trayIconSize
                val baseSize = maxOf(traySize.width, traySize.height).takeIf { it > 0 } ?: 24
                val iconImage = if (isLinux) {
                    // XEmbed 托盘下直接使用精确尺寸的单分辨率位图，避免 MultiResolution 缩放裁剪异常。
                    scaleDownCrisply(sourceImage, baseSize, baseSize)
                } else {
                    buildMultiResolutionTrayImage(
                        source = sourceImage,
                        baseSize = baseSize,
                        preferredSizes = TRAY_ICON_SIZES + listOf(baseSize, baseSize * 2),
                    )
                }
                val trayIcon = TrayIcon(iconImage, tooltip).apply {
                    isImageAutoSize = true
                    addMouseListener(createTrayMouseListener(onToggleMenu))
                }
                systemTray.add(trayIcon)
                logger.info("Installed AWT system tray icon (traySize={}x{})", traySize.width, traySize.height)
                ClockTrayIcon {
                    val removeTask = {
                        runCatching {
                            systemTray.remove(trayIcon)
                            logger.debug("Removed AWT system tray icon")
                        }.onFailure { exception ->
                            logger.warn("Failed to remove AWT system tray icon", exception)
                        }
                    }
                    if (SwingUtilities.isEventDispatchThread()) {
                        removeTask()
                    } else {
                        SwingUtilities.invokeLater { removeTask() }
                    }
                }
            }.onFailure { exception ->
                logger.warn("Failed to install AWT system tray icon", exception)
            }.getOrNull()
        }
    }
}

private fun decodeIconImage(iconBytes: ByteArray?): BufferedImage? {
    if (iconBytes == null || iconBytes.isEmpty()) return null
    return runCatching {
        ImageIO.read(ByteArrayInputStream(iconBytes))
    }.onFailure { exception ->
        logger.warn("Failed to decode tray icon bytes", exception)
    }.getOrNull()
}

internal fun buildMultiResolutionTrayImage(
    source: BufferedImage,
    baseSize: Int = 24,
    preferredSizes: List<Int> = TRAY_ICON_SIZES,
): Image {
    val sizes = (preferredSizes + baseSize).filter { it > 0 }.distinct().sorted()
    val variants = sizes.map { size -> scaleDownCrisply(source, size, size) }
    val baseIndex = sizes.indexOf(baseSize).coerceAtLeast(0)
    return if (variants.size > 1) {
        BaseMultiResolutionImage(baseIndex, *variants.toTypedArray())
    } else {
        variants.firstOrNull() ?: source
    }
}

/**
 * 分步双三次下采样，避免直接将 256px 图标压到 16/24px 时出现锯齿或发糊。
 */
internal fun scaleDownCrisply(source: BufferedImage, targetWidth: Int, targetHeight: Int): BufferedImage {
    var current = source
    var currentWidth = source.width
    var currentHeight = source.height

    while (currentWidth / 2 >= targetWidth && currentHeight / 2 >= targetHeight) {
        currentWidth /= 2
        currentHeight /= 2
        current = drawScaled(current, currentWidth, currentHeight)
    }

    return if (currentWidth == targetWidth && currentHeight == targetHeight) {
        current
    } else {
        drawScaled(current, targetWidth, targetHeight)
    }
}

private fun drawScaled(source: BufferedImage, width: Int, height: Int): BufferedImage {
    val result = BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB)
    val g2 = result.createGraphics()
    try {
        g2.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC)
        g2.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY)
        g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
        g2.drawImage(source, 0, 0, width, height, null)
    } finally {
        g2.dispose()
    }
    return result
}

private fun createTrayMouseListener(onToggleMenu: (Point) -> Unit): MouseAdapter {
    return object : MouseAdapter() {
        override fun mouseReleased(e: MouseEvent) {
            // 在松手时打开/切换菜单，避免按钮释放事件与 Swing 弹出菜单的鼠标抓取竞争。
            if (e.isPopupTrigger || SwingUtilities.isLeftMouseButton(e) || SwingUtilities.isRightMouseButton(e)) {
                onToggleMenu(resolveEventScreenPoint(e))
            }
        }
    }
}

private fun resolveEventScreenPoint(e: MouseEvent): Point =
    runCatching { MouseInfo.getPointerInfo()?.location }.getOrNull()
        ?: Point(e.xOnScreen, e.yOnScreen)
