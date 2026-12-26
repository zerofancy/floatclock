package top.ntutn.floatclock

import org.slf4j.LoggerFactory
import java.awt.GraphicsConfiguration
import java.awt.GraphicsDevice
import java.awt.GraphicsEnvironment
import java.awt.MouseInfo
import java.awt.Toolkit
import java.io.IOException
import java.util.concurrent.TimeUnit

private val logger = LoggerFactory.getLogger("ScreenWorkspace")
private val isLinux = System.getProperty("os.name").startsWith("Linux", ignoreCase = true)
private const val XPROP_TIMEOUT_MS = 300L

@Volatile
private var xpropAvailable = true

@Volatile
private var cachedLinuxWorkArea: ScreenRect? = null

internal data class DisplaySnapshot(
    val info: DisplayInfo,
    val graphicsConfiguration: GraphicsConfiguration,
)

/**
 * 在后台线程刷新 Linux X11/XWayland 的 `_NET_WORKAREA` 兜底值。
 * 若非 Linux、无 DISPLAY 或系统未安装 `xprop`，直接返回 null。
 */
internal fun refreshLinuxNetWorkArea(): ScreenRect? {
    if (!isLinux || !xpropAvailable) return null
    if (System.getenv("DISPLAY").isNullOrBlank()) {
        cachedLinuxWorkArea = null
        return null
    }

    val parsed = runCatching {
        val process = ProcessBuilder("xprop", "-root", "_NET_CURRENT_DESKTOP", "_NET_WORKAREA")
            .redirectErrorStream(true)
            .start()
        val finished = process.waitFor(XPROP_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        if (!finished) {
            process.destroyForcibly()
            logger.debug("xprop timed out while querying _NET_WORKAREA")
            return@runCatching null
        }
        if (process.exitValue() != 0) {
            return@runCatching null
        }
        val output = process.inputStream.bufferedReader().use { it.readText() }
        parseX11WorkArea(output)
    }.onFailure { exception ->
        if (exception is IOException) {
            xpropAvailable = false
            logger.debug("xprop is unavailable; disabling Linux _NET_WORKAREA fallback", exception)
        } else {
            logger.debug("Failed to query Linux _NET_WORKAREA", exception)
        }
    }.getOrNull()

    cachedLinuxWorkArea = parsed
    return parsed
}

/**
 * 查询当前所有显示器的实时几何与工作区快照。应在 EDT 上调用。
 */
internal fun queryDisplaySnapshots(linuxWorkArea: ScreenRect? = cachedLinuxWorkArea): List<DisplaySnapshot> {
    val graphicsEnvironment = GraphicsEnvironment.getLocalGraphicsEnvironment()
    val defaultDevice = runCatching { graphicsEnvironment.defaultScreenDevice }.getOrNull()
    val toolkit = Toolkit.getDefaultToolkit()

    return graphicsEnvironment.screenDevices.mapIndexed { index, device ->
        val gc = device.defaultConfiguration
        val bounds = gc.bounds
        val screenRect = ScreenRect(bounds.x, bounds.y, bounds.width, bounds.height)
        val insets = runCatching { toolkit.getScreenInsets(gc) }
            .onFailure { logger.debug("Failed to query screen insets for {}", stableDeviceId(device, index), it) }
            .getOrNull()
        val transform = runCatching { gc.defaultTransform }.getOrNull()
        val workArea = computeWorkArea(
            bounds = screenRect,
            insets = insets,
            fallbackPhysicalWorkArea = if (isLinux) linuxWorkArea else null,
            scaleX = transform?.scaleX ?: 1.0,
            scaleY = transform?.scaleY ?: 1.0,
        )
        DisplaySnapshot(
            info = DisplayInfo(
                id = stableDeviceId(device, index),
                bounds = screenRect,
                workArea = workArea,
                isDefault = device == defaultDevice,
            ),
            graphicsConfiguration = gc,
        )
    }
}

internal fun currentPointerDisplayId(snapshots: List<DisplaySnapshot>): String? {
    val pointer = runCatching { MouseInfo.getPointerInfo() }.getOrNull() ?: return null
    val pointerDevice = pointer.device
    if (pointerDevice != null) {
        val deviceId = runCatching { pointerDevice.iDstring }.getOrNull()
        if (!deviceId.isNullOrBlank()) {
            snapshots.firstOrNull { it.info.id == deviceId }?.let { return it.info.id }
        }
    }
    val loc = pointer.location ?: return null
    return snapshots.firstOrNull { it.info.bounds.contains(loc.x, loc.y) }?.info?.id
}

internal fun stableDeviceId(device: GraphicsDevice, fallbackIndex: Int): String =
    runCatching { device.iDstring }.getOrNull()?.takeIf { it.isNotBlank() }
        ?: "screen-$fallbackIndex"
