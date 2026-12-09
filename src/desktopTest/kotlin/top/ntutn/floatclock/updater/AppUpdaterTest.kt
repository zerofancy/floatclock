package top.ntutn.floatclock.updater

import top.ntutn.updater.TargetDetection
import top.ntutn.updater.UpdateArch
import top.ntutn.updater.UpdateOs
import top.ntutn.updater.UpdateTarget
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class AppUpdaterTest {
    @Test
    fun resolvesDefaultPackageTypePerDesktopOs() {
        assertEquals("dmg", defaultPackageTypeFor(UpdateOs.MacOS))
        assertEquals("msi", defaultPackageTypeFor(UpdateOs.Windows))
        assertEquals("deb", defaultPackageTypeFor(UpdateOs.Linux))
        assertEquals("", defaultPackageTypeFor(UpdateOs.Android))
    }

    @Test
    fun loopbackHttpDetectionAllowsOnlyLocalLoopbackHosts() {
        assertTrue(isLoopbackHttpUrl("http://127.0.0.1:18082"))
        assertTrue(isLoopbackHttpUrl("http://localhost:8080"))
        assertTrue(isLoopbackHttpUrl("http://[::1]:8080"))
        assertFalse(isLoopbackHttpUrl("https://zp.ntutn.top"))
        assertFalse(isLoopbackHttpUrl("http://zp.ntutn.top"))
        assertFalse(isLoopbackHttpUrl("not a url"))
    }

    @Test
    fun returnsNotConfiguredWhenBaseUrlOrSoftwareIsBlank() {
        assertEquals(
            UpdaterAvailability.NotConfigured,
            resolveUpdaterAvailability(
                baseUrl = "",
                software = "floatclock",
                versionCode = 1L,
                versionName = "2.1.1",
                packageTypeOverride = "",
                targetDetection = TargetDetection.Supported(UpdateTarget(UpdateOs.MacOS, UpdateArch.ARM64)),
            ),
        )
        assertEquals(
            UpdaterAvailability.NotConfigured,
            resolveUpdaterAvailability(
                baseUrl = "https://zp.ntutn.top",
                software = "  ",
                versionCode = 1L,
                versionName = "2.1.1",
                packageTypeOverride = "",
                targetDetection = TargetDetection.Supported(UpdateTarget(UpdateOs.MacOS, UpdateArch.ARM64)),
            ),
        )
    }

    @Test
    fun returnsUnsupportedPlatformWhenTargetUnsupported() {
        assertEquals(
            UpdaterAvailability.UnsupportedPlatform,
            resolveUpdaterAvailability(
                baseUrl = "https://zp.ntutn.top",
                software = "floatclock",
                versionCode = 1L,
                versionName = "2.1.1",
                packageTypeOverride = "",
                targetDetection = TargetDetection.UnsupportedPlatform,
            ),
        )
    }

    @Test
    fun buildsValidConfigAndHonorsPackageTypeOverride() {
        val mac = assertIs<UpdaterAvailability.Ready>(
            resolveUpdaterAvailability(
                baseUrl = "https://zp.ntutn.top",
                software = "floatclock",
                versionCode = 2L,
                versionName = "2.1.1",
                packageTypeOverride = "",
                targetDetection = TargetDetection.Supported(UpdateTarget(UpdateOs.MacOS, UpdateArch.ARM64)),
            ),
        )
        assertEquals("https://zp.ntutn.top", mac.config.baseUrl)
        assertEquals("floatclock", mac.config.software)
        assertEquals(2L, mac.config.currentVersion.code)
        assertEquals("2.1.1", mac.config.currentVersion.name)
        assertEquals("dmg", mac.config.packageType)
        assertFalse(mac.config.allowInsecureHttp)

        val customLinux = assertIs<UpdaterAvailability.Ready>(
            resolveUpdaterAvailability(
                baseUrl = "http://127.0.0.1:18082",
                software = "floatclock",
                versionCode = 3L,
                versionName = "2.2.0",
                packageTypeOverride = "appimage",
                targetDetection = TargetDetection.Supported(UpdateTarget(UpdateOs.Linux, UpdateArch.X86_64)),
            ),
        )
        assertEquals("appimage", customLinux.config.packageType)
        assertTrue(customLinux.config.allowInsecureHttp)
    }

    @Test
    fun rejectsNonHttpsRemoteBaseUrlAsInvalidConfig() {
        assertIs<UpdaterAvailability.InvalidConfig>(
            resolveUpdaterAvailability(
                baseUrl = "http://zp.ntutn.top",
                software = "floatclock",
                versionCode = 1L,
                versionName = "2.1.1",
                packageTypeOverride = "",
                targetDetection = TargetDetection.Supported(UpdateTarget(UpdateOs.Windows, UpdateArch.X86_64)),
            ),
        )
    }
}
