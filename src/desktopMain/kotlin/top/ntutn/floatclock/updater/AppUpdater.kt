package top.ntutn.floatclock.updater

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.rememberWindowState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.jetbrains.compose.resources.painterResource
import org.jetbrains.skiko.hostOs
import org.slf4j.LoggerFactory
import top.ntutn.floatclock.BuildConfig
import top.ntutn.floatclock.generated.resources.Res
import top.ntutn.floatclock.generated.resources.clock
import top.ntutn.updater.DownloadOptions
import top.ntutn.updater.TargetDetection
import top.ntutn.updater.UpdateOs
import top.ntutn.updater.UpdateVersion
import top.ntutn.updater.UpdaterConfig
import top.ntutn.updater.compose.CheckTrigger
import top.ntutn.updater.compose.CompletedDownloadAction
import top.ntutn.updater.compose.DownloadStrings
import top.ntutn.updater.compose.UpdateHost
import top.ntutn.updater.compose.UpdateStrings
import top.ntutn.updater.compose.UpdateUiState
import top.ntutn.updater.compose.rememberUpdateController
import top.ntutn.updater.createDesktopBrowserOpener
import top.ntutn.updater.createDesktopUpdateDownloader
import top.ntutn.updater.createUpdateChecker
import top.ntutn.updater.detectUpdateTarget
import java.awt.Desktop
import java.io.File
import java.net.URI
import java.util.concurrent.TimeUnit

private val logger = LoggerFactory.getLogger("AppUpdater")

internal sealed interface UpdaterAvailability {
    data class Ready(val config: UpdaterConfig) : UpdaterAvailability
    data object NotConfigured : UpdaterAvailability
    data object UnsupportedPlatform : UpdaterAvailability
    data class InvalidConfig(val reason: String) : UpdaterAvailability
}

internal fun defaultPackageTypeFor(os: UpdateOs): String = when (os) {
    UpdateOs.MacOS -> "dmg"
    UpdateOs.Windows -> "msi"
    UpdateOs.Linux -> "deb"
    UpdateOs.Android -> ""
}

internal fun isLoopbackHttpUrl(url: String): Boolean {
    val uri = runCatching { URI(url) }.getOrNull() ?: return false
    if (!uri.scheme.equals("http", ignoreCase = true)) return false
    val host = uri.host?.lowercase() ?: return false
    return host == "localhost" || host == "127.0.0.1" || host == "::1" || host == "[::1]"
}

internal fun resolveUpdaterAvailability(
    baseUrl: String = BuildConfig.UPDATER_BASE_URL,
    software: String = BuildConfig.UPDATER_SOFTWARE,
    versionCode: Long = BuildConfig.APP_VERSION_CODE,
    versionName: String = BuildConfig.APP_VERSION,
    packageTypeOverride: String = BuildConfig.UPDATER_PACKAGE_TYPE,
    targetDetection: TargetDetection = detectUpdateTarget(),
): UpdaterAvailability {
    val trimmedUrl = baseUrl.trim()
    val trimmedSoftware = software.trim()
    if (trimmedUrl.isEmpty() || trimmedSoftware.isEmpty()) {
        return UpdaterAvailability.NotConfigured
    }
    val target = when (targetDetection) {
        is TargetDetection.Supported -> targetDetection.target
        TargetDetection.UnsupportedPlatform -> return UpdaterAvailability.UnsupportedPlatform
    }
    val packageType = packageTypeOverride.trim().ifEmpty { defaultPackageTypeFor(target.os) }
    if (packageType.isEmpty()) {
        return UpdaterAvailability.UnsupportedPlatform
    }
    return try {
        val config = UpdaterConfig(
            baseUrl = trimmedUrl,
            software = trimmedSoftware,
            currentVersion = UpdateVersion(versionCode, versionName),
            target = target,
            packageType = packageType,
            allowInsecureHttp = isLoopbackHttpUrl(trimmedUrl),
        )
        UpdaterAvailability.Ready(config)
    } catch (exception: IllegalArgumentException) {
        logger.warn("Invalid updater configuration for software={}", trimmedSoftware, exception)
        UpdaterAvailability.InvalidConfig(exception.message ?: "更新服务配置无效")
    }
}

internal fun platformUpdateDownloadDir(): File {
    val appLower = BuildConfig.APP_NAME.lowercase()
    val baseDir = when {
        hostOs.isWindows -> {
            val localAppData = System.getenv("LOCALAPPDATA")
                ?: System.getenv("APPDATA")
                ?: System.getProperty("user.home")
            File(localAppData, BuildConfig.APP_NAME)
        }
        hostOs.isMacOS -> File(System.getProperty("user.home"), "Library/Caches/$appLower")
        hostOs.isLinux -> {
            val cacheHome = System.getenv("XDG_CACHE_HOME")
                ?: File(System.getProperty("user.home"), ".cache").path
            File(cacheHome, appLower)
        }
        else -> File(System.getProperty("user.home"), ".$appLower")
    }
    return File(baseDir, "updates").apply { mkdirs() }
}

private fun openDownloadedFileLocation(file: File): Boolean {
    if (!file.exists()) {
        logger.warn("Downloaded update file no longer exists: {}", file.name)
        return false
    }
    val desktop = if (Desktop.isDesktopSupported()) Desktop.getDesktop() else null
    if (desktop != null && desktop.isSupported(Desktop.Action.BROWSE_FILE_DIR)) {
        val browsed = runCatching { desktop.browseFileDirectory(file) }
            .onFailure { logger.warn("Failed to browse file directory for {}", file.name, it) }
            .isSuccess
        if (browsed) return true
    }
    if (hostOs.isMacOS) {
        val revealed = runCatching {
            val process = ProcessBuilder("open", "-R", file.absolutePath).start()
            process.waitFor(5, TimeUnit.SECONDS) && process.exitValue() == 0
        }.onFailure {
            logger.warn("Failed to reveal downloaded file in Finder: {}", file.name, it)
        }.getOrDefault(false)
        if (revealed) return true
    }
    val parent = file.parentFile ?: return false
    if (desktop != null && desktop.isSupported(Desktop.Action.OPEN)) {
        return runCatching { desktop.open(parent) }
            .onFailure { logger.warn("Failed to open update download directory", it) }
            .isSuccess
    }
    return false
}

@Composable
internal fun UpdateCheckWindow(onCloseRequest: () -> Unit) {
    val availability = remember { resolveUpdaterAvailability() }
    Window(
        onCloseRequest = onCloseRequest,
        title = "检查更新 - ${BuildConfig.APP_NAME}",
        icon = painterResource(Res.drawable.clock),
        state = rememberWindowState(width = 480.dp, height = 440.dp),
        resizable = false,
        alwaysOnTop = true,
    ) {
        MaterialTheme {
            Surface(modifier = Modifier.fillMaxSize()) {
                when (availability) {
                    is UpdaterAvailability.Ready -> ReadyUpdateContent(
                        config = availability.config,
                        onDismissed = onCloseRequest,
                    )
                    UpdaterAvailability.NotConfigured -> StatusMessageContent(
                        title = "未配置更新服务",
                        message = "当前构建未配置更新服务地址或软件标识，请在 local.properties 中设置 updater.baseUrl 与 updater.software 后重新构建。",
                        onClose = onCloseRequest,
                    )
                    UpdaterAvailability.UnsupportedPlatform -> StatusMessageContent(
                        title = "暂不支持当前平台",
                        message = "当前运行平台或架构暂不支持自动更新检测。",
                        onClose = onCloseRequest,
                    )
                    is UpdaterAvailability.InvalidConfig -> StatusMessageContent(
                        title = "更新配置无效",
                        message = availability.reason,
                        onClose = onCloseRequest,
                    )
                }
            }
        }
    }
}

@Composable
private fun ReadyUpdateContent(
    config: UpdaterConfig,
    onDismissed: () -> Unit,
) {
    val checker = remember(config) { createUpdateChecker(config) }
    val browserOpener = remember(config) {
        createDesktopBrowserOpener(allowInsecureHttp = config.allowInsecureHttp)
    }
    val downloadDir = remember { platformUpdateDownloadDir() }
    val downloader = remember(config, downloadDir) {
        createDesktopUpdateDownloader(
            downloadDir,
            DownloadOptions(allowInsecureHttp = config.allowInsecureHttp),
        )
    }
    DisposableEffect(checker, downloader) {
        onDispose {
            downloader.close()
            checker.close()
        }
    }

    val controller = rememberUpdateController(checker, browserOpener, downloader)
    val state by controller.state.collectAsState()
    var hasStarted by remember(controller) { mutableStateOf(false) }

    LaunchedEffect(controller) {
        logger.info(
            "Checking updates for software={}, os={}, arch={}, packageType={}, currentVersionCode={}",
            config.software,
            config.target.os,
            config.target.arch,
            config.packageType,
            config.currentVersion.code,
        )
        controller.check(CheckTrigger.Manual)
    }

    LaunchedEffect(state) {
        if (state !is UpdateUiState.Idle) {
            hasStarted = true
        } else if (hasStarted) {
            onDismissed()
        }
    }

    val completedAction = remember {
        CompletedDownloadAction("打开下载目录") { file ->
            withContext(Dispatchers.IO) {
                openDownloadedFileLocation(File(file.localPath))
            }
        }
    }

    Box(
        modifier = Modifier.fillMaxSize().padding(24.dp),
        contentAlignment = Alignment.Center,
    ) {
        UpdateHost(
            controller = controller,
            strings = UpdateStrings.Chinese,
            downloadStrings = DownloadStrings.Chinese,
            completedAction = completedAction,
        )
    }
}

@Composable
private fun StatusMessageContent(
    title: String,
    message: String,
    onClose: () -> Unit,
) {
    Column(
        modifier = Modifier.fillMaxSize().padding(24.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterVertically),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(title, style = MaterialTheme.typography.titleMedium)
        Text(message, style = MaterialTheme.typography.bodyMedium)
        Button(onClick = onClose) {
            Text("关闭")
        }
    }
}
