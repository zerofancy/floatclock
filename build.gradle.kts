import dev.detekt.gradle.Detekt
import org.jetbrains.compose.desktop.application.dsl.TargetFormat
import org.jetbrains.compose.desktop.application.tasks.AbstractJPackageTask
import org.gradle.api.tasks.Exec
import java.util.Properties

val localProperties = Properties().apply {
    val file = rootProject.file("local.properties")
    if (file.isFile) {
        file.inputStream().use(::load)
    }
}

fun localOrGradleProperty(name: String, envName: String? = null): String {
    val fromGradle = providers.gradleProperty(name).orNull?.trim().orEmpty()
    if (fromGradle.isNotEmpty()) return fromGradle
    val fromLocal = localProperties.getProperty(name)?.trim().orEmpty()
    if (fromLocal.isNotEmpty()) return fromLocal
    if (envName != null) {
        val fromEnv = providers.environmentVariable(envName).orNull?.trim().orEmpty()
        if (fromEnv.isNotEmpty()) return fromEnv
    }
    return ""
}

fun String.toKotlinStringLiteral(): String = buildString(length + 2) {
    append('"')
    for (ch in this@toKotlinStringLiteral) {
        when (ch) {
            '\\' -> append("\\\\")
            '"' -> append("\\\"")
            '\n' -> append("\\n")
            '\r' -> append("\\r")
            '\t' -> append("\\t")
            '$' -> append("\\$")
            else -> append(ch)
        }
    }
    append('"')
}

val generatedMacOSResources = layout.buildDirectory.dir("generated/macosResources")
val macOSBridgeSource = layout.projectDirectory.file("src/desktopMain/native/macos/FloatClockMacOS.m")
val macOSNetworkSource = layout.projectDirectory.file("src/desktopMain/native/macos/FloatClockNetworkStats.m")
val macOSBridgeLibrary = generatedMacOSResources.map {
    it.file("native/macos/libfloatclock_macos.dylib")
}

val compileMacOSBridge by tasks.registering(Exec::class) {
    group = "build"
    description = "Compiles the macOS window and network statistics bridges."
    onlyIf { System.getProperty("os.name").startsWith("Mac", ignoreCase = true) }

    inputs.files(macOSBridgeSource, macOSNetworkSource)
    outputs.file(macOSBridgeLibrary)

    doFirst {
        val outputFile = macOSBridgeLibrary.get().asFile
        outputFile.parentFile.mkdirs()
        val javaHome = System.getProperty("java.home")
        commandLine(
            "xcrun", "clang",
            "-dynamiclib",
            "-fobjc-arc",
            "-fblocks",
            "-framework", "AppKit",
            "-framework", "ServiceManagement",
            "-I$javaHome/include",
            "-I$javaHome/include/darwin",
            macOSBridgeSource.asFile.absolutePath,
            macOSNetworkSource.asFile.absolutePath,
            "-o", outputFile.absolutePath,
        )
    }
}

val macOSNetworkTestSource = layout.projectDirectory.file("src/desktopTest/native/macos/FloatClockNetworkStatsTest.m")
val macOSNetworkTestBinary = layout.buildDirectory.file("bin/macos-tests/network-stats-test")

val compileMacOSNetworkStatsTest by tasks.registering(Exec::class) {
    onlyIf { System.getProperty("os.name").startsWith("Mac", ignoreCase = true) }
    inputs.files(macOSNetworkTestSource, macOSNetworkSource)
    outputs.file(macOSNetworkTestBinary)
    doFirst {
        val binary = macOSNetworkTestBinary.get().asFile
        binary.parentFile.mkdirs()
        val javaHome = System.getProperty("java.home")
        commandLine(
            "xcrun", "clang", "-fobjc-arc", "-fblocks", "-Wall", "-Wextra", "-Werror",
            "-framework", "Foundation",
            "-I$javaHome/include", "-I$javaHome/include/darwin",
            macOSNetworkTestSource.asFile.absolutePath,
            "-o", binary.absolutePath,
        )
    }
}

val testMacOSNetworkStats by tasks.registering(Exec::class) {
    group = "verification"
    description = "Checks native route filtering and query lifecycle with an in-process provider."
    dependsOn(compileMacOSNetworkStatsTest)
    onlyIf { System.getProperty("os.name").startsWith("Mac", ignoreCase = true) }
    commandLine(macOSNetworkTestBinary.get().asFile.absolutePath)
}

plugins {
    alias(libs.plugins.kotlinMultiplatform)
    alias(libs.plugins.composeCompiler)
    alias(libs.plugins.composeMultiplatform)
    alias(libs.plugins.buildconfig)
    alias(libs.plugins.kotlinx.serialization)
    alias(libs.plugins.keepkit)
    alias(libs.plugins.detekt)
}

group = "top.ntutn"
version = "2.1.1"
// 更新服务按正整数 versionCode 比较版本；每次对外发布新版本时手动递增。
val appVersionCode = 1L

val updaterBaseUrl = localOrGradleProperty("updater.baseUrl", "UPDATER_BASE_URL")
val updaterSoftware = localOrGradleProperty("updater.software", "UPDATER_SOFTWARE")
val updaterPackageType = localOrGradleProperty("updater.packageType", "UPDATER_PACKAGE_TYPE")

buildConfig {
    buildConfigField("String", "APP_NAME", project.name.toKotlinStringLiteral())
    buildConfigField("String", "APP_VERSION", version.toString().toKotlinStringLiteral())
    buildConfigField("long", "APP_VERSION_CODE", "${appVersionCode}L")
    buildConfigField("String", "UPDATER_BASE_URL", updaterBaseUrl.toKotlinStringLiteral())
    buildConfigField("String", "UPDATER_SOFTWARE", updaterSoftware.toKotlinStringLiteral())
    buildConfigField("String", "UPDATER_PACKAGE_TYPE", updaterPackageType.toKotlinStringLiteral())
}

repositories {
    google()
    mavenCentral()
    exclusiveContent {
        forRepository {
            maven("https://jitpack.io")
        }
        filter {
            includeGroup("com.github.zerofancy.kmp-updater")
        }
    }
}

kotlin {
    jvm("desktop")
    sourceSets {
        val desktopMain by getting
        desktopMain.resources.srcDir(generatedMacOSResources)
        commonMain.dependencies {
            implementation(compose.runtime)
            implementation(compose.foundation)
            implementation(compose.material)
            implementation(libs.compose.material3)
            implementation(compose.ui)
            implementation(compose.components.uiToolingPreview)
            implementation(compose.components.resources)
            api(libs.androidx.datastore.preferences.core)
            api(libs.androidx.datastore.core.okio)
            implementation(libs.kotlinx.serialization)
            implementation(libs.kmp.updater.compose)
        }

        desktopMain.dependencies {
            implementation(compose.desktop.currentOs)
            implementation(libs.kotlinx.coroutines.swing)
            implementation(libs.oshi.core)
            implementation(libs.flatlaf)
            implementation(libs.slf4j.api)
            runtimeOnly(libs.logback.classic)
        }

        val desktopTest by getting {
            dependencies {
                implementation(kotlin("test"))
            }
        }
    }
}

tasks.named("desktopProcessResources") {
    dependsOn(compileMacOSBridge)
}

tasks.named("desktopTest") {
    dependsOn(testMacOSNetworkStats)
}

tasks.withType<AbstractJPackageTask>().configureEach {
    if (targetFormat == TargetFormat.Dmg) {
        // Compose omits --icon when packaging an existing .app image;
        // jpackage also needs it here to customize the DMG volume icon.
        freeArgs.addAll("--icon", project.file("icon.icns").absolutePath)
    }
}

compose.desktop {
    application {
        mainClass = "top.ntutn.floatclock.FloatClock"
        nativeDistributions {
            // Logback's configuration initialization loads javax.naming.Context.
            // HTTPS update checks/downloads via OkHttp require jdk.crypto.ec in jlink images.
            modules("java.compiler", "java.instrument", "java.naming", "jdk.crypto.ec", "jdk.unsupported")
            targetFormats(TargetFormat.Dmg, TargetFormat.Msi, TargetFormat.Deb)
            packageName = "floatclock"
            packageVersion = version.toString()
            macOS {
                iconFile.set(project.file("icon.icns"))
            }
            linux {
                iconFile.set(project.file("src/desktopMain/composeResources/drawable/clock.png"))
            }
            windows {
                shortcut = true
                iconFile.set(project.file("icon.ico"))
                menu = true
                menuGroup = "ntutn"
            }
        }
        // KeepKit adds dependency rules; this file holds application and Compose compatibility rules.
        buildTypes.release.proguard {
            version.set("7.10.0")
            isEnabled.set(true)
            obfuscate.set(true)
            configurationFiles.from(project.file("compose-desktop.pro"))
        }
        args("--release")
        jvmArgs += listOf(
            "--add-opens=java.desktop/javax.swing=ALL-UNNAMED",
            // Hide the Dock icon on macOS (equivalent to Info.plist LSUIElement). Applied before
            // AWT/Toolkit init so no icon flashes. Ignored on other platforms.
            "-Dapple.awt.UIElement=true",
        )
    }
}

val updaterPublishToken = localOrGradleProperty("updater.publishToken", "PUBLISH_TOKEN")

tasks.register<PublishUpdaterReleaseTask>("publishReleaseToUpdater") {
    group = "publishing"
    description = "Uploads and publishes the built release package to the configured updater service."
    baseUrl.set(updaterBaseUrl)
    software.set(updaterSoftware)
    publishToken.set(updaterPublishToken)
    versionName.set(version.toString())
    versionCode.set(appVersionCode)
    releaseFilePath.set(providers.gradleProperty("updater.releaseFile").orElse(""))
    externalDownloadUrl.set(providers.gradleProperty("updater.externalUrl").orElse(""))
    releaseTitle.set(providers.gradleProperty("updater.releaseTitle").orElse(""))
    distributionId.set(providers.gradleProperty("updater.distributionId").orElse(""))
    releaseNotes.set(providers.gradleProperty("updater.releaseNotes").orElse(""))
    releaseNotesFile.set(providers.gradleProperty("updater.releaseNotesFile").orElse(""))
    packageName.set(providers.gradleProperty("updater.packageName").orElse(""))
    packageTypeOverride.set(updaterPackageType)
    targetOsOverride.set(providers.gradleProperty("updater.os").orElse(""))
    targetArchOverride.set(providers.gradleProperty("updater.arch").orElse(""))
    dryRun.set(providers.gradleProperty("updater.dryRun").map { it.equals("true", ignoreCase = true) }.orElse(false))
    binariesDir.set(layout.buildDirectory.dir("compose/binaries"))
    stateRootDir.set(layout.buildDirectory.dir("updater-publish"))
}

detekt {
    config.setFrom(files("config/detekt/detekt.yml"))
    buildUponDefaultConfig.set(false)
}

tasks.withType<Detekt>().configureEach {
    // Exclude Compose/BuildConfig generated sources; compiled classes are already on the Detekt classpath.
    exclude { it.file.toPath().startsWith(layout.buildDirectory.dir("generated").get().asFile.toPath()) }
}
