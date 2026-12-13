import groovy.json.JsonOutput
import groovy.json.JsonSlurper
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.Optional
import org.gradle.api.tasks.TaskAction
import java.io.File
import java.net.URI
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.time.Duration
import java.util.UUID

abstract class PublishUpdaterReleaseTask : DefaultTask() {
    @get:Input
    abstract val baseUrl: Property<String>

    @get:Input
    abstract val software: Property<String>

    @get:Internal
    abstract val publishToken: Property<String>

    @get:Input
    abstract val versionName: Property<String>

    @get:Input
    abstract val versionCode: Property<Long>

    @get:Input
    @get:Optional
    abstract val releaseFilePath: Property<String>

    @get:Input
    @get:Optional
    abstract val externalDownloadUrl: Property<String>

    @get:Input
    @get:Optional
    abstract val releaseTitle: Property<String>

    @get:Input
    @get:Optional
    abstract val distributionId: Property<String>

    @get:Input
    @get:Optional
    abstract val releaseNotes: Property<String>

    @get:Input
    @get:Optional
    abstract val releaseNotesFile: Property<String>

    @get:Input
    @get:Optional
    abstract val packageName: Property<String>

    @get:Input
    @get:Optional
    abstract val packageTypeOverride: Property<String>

    @get:Input
    @get:Optional
    abstract val targetOsOverride: Property<String>

    @get:Input
    @get:Optional
    abstract val targetArchOverride: Property<String>

    @get:Input
    abstract val dryRun: Property<Boolean>

    @get:Internal
    abstract val binariesDir: DirectoryProperty

    @get:Internal
    abstract val stateRootDir: DirectoryProperty

    @TaskAction
    fun publish() {
        val normalizedBaseUrl = normalizeAndValidateBaseUrl(baseUrl.orNull.orEmpty())
        val normalizedSoftware = validateSoftware(software.orNull.orEmpty())
        val code = versionCode.get()
        if (code <= 0L) {
            throw GradleException("versionCode must be a positive integer, got: $code")
        }
        val verName = versionName.get().trim().ifEmpty { code.toString() }

        val targetOs = targetOsOverride.orNull?.trim().orEmpty().ifEmpty { detectUpdaterOs() }
        validateOs(targetOs)
        val targetArch = targetArchOverride.orNull?.trim().orEmpty().ifEmpty { detectUpdaterArch() }
        validateArch(targetArch)

        val externalUrl = externalDownloadUrl.orNull?.trim().orEmpty()
        val artifactFile = resolveArtifactFile(externalUrl.isEmpty(), targetOs, verName)
        val pkgType = resolvePackageType(
            override = packageTypeOverride.orNull?.trim().orEmpty(),
            artifactFile = artifactFile,
            targetOs = targetOs,
        )
        validatePackageType(pkgType)

        val pkgName = packageName.orNull?.trim().orEmpty().ifEmpty {
            "$targetOs $targetArch ${pkgType.uppercase()}"
        }
        val title = releaseTitle.orNull?.trim().orEmpty().ifEmpty {
            "FloatClock $verName"
        }
        val notes = resolveReleaseNotes()
        val sha256 = artifactFile?.let(::computeSha256Hex)
        val fileSize = artifactFile?.length()

        val explicitDistributionId = distributionId.orNull?.trim().orEmpty().takeIf { it.isNotEmpty() }
            ?.also(::validateDistributionId)
        val stateDir = stateRootDir.get().asFile.resolve(
            "$normalizedSoftware-$code-$targetOs-$targetArch-$pkgType",
        )

        if (dryRun.getOrElse(false)) {
            val previewSource = if (externalUrl.isNotEmpty()) {
                PackageSource.External(
                    downloadUrl = externalUrl,
                    packageSize = fileSize,
                    sha256 = sha256,
                )
            } else {
                PackageSource.R2(uploadId = "<pending-upload-id>")
            }
            val previewEndpoint = if (explicitDistributionId != null) {
                "$normalizedBaseUrl/api/v1/publish/$normalizedSoftware/distributions/$explicitDistributionId/packages"
            } else {
                "$normalizedBaseUrl/api/v1/publish/$normalizedSoftware/distributions"
            }
            val previewPayload = if (explicitDistributionId != null) {
                buildAppendPackagesPayload(
                    packageName = pkgName,
                    packageType = pkgType,
                    versionCode = code,
                    versionName = verName,
                    targetOs = targetOs,
                    targetArch = targetArch,
                    source = previewSource,
                )
            } else {
                buildDistributionPayload(
                    title = title,
                    notes = notes,
                    packageName = pkgName,
                    packageType = pkgType,
                    versionCode = code,
                    versionName = verName,
                    targetOs = targetOs,
                    targetArch = targetArch,
                    source = previewSource,
                )
            }
            logger.lifecycle("Dry run — no network requests sent.")
            logger.lifecycle("  Endpoint: $previewEndpoint")
            if (explicitDistributionId == null) {
                logger.lifecycle("  Mode:     create distribution (or append if title '{}' already exists)", title)
            } else {
                logger.lifecycle("  Mode:     append to distributionId={}", explicitDistributionId)
            }
            logger.lifecycle("  Target:   $targetOs / $targetArch ($pkgType)")
            if (artifactFile != null) {
                logger.lifecycle("  Artifact: ${artifactFile.absolutePath} ($fileSize bytes)")
                logger.lifecycle("  SHA-256:  $sha256")
            }
            logger.lifecycle("  Payload:\n${JsonOutput.prettyPrint(previewPayload)}")
            return
        }

        val token = publishToken.orNull?.trim().orEmpty()
        if (token.isEmpty()) {
            throw GradleException(
                "Missing updater.publishToken. Configure updater.publishToken in local.properties " +
                    "or pass PUBLISH_TOKEN via environment variable.",
            )
        }

        val publisher = UpdaterPublisherClient(
            baseUrl = normalizedBaseUrl,
            software = normalizedSoftware,
            token = token,
            stateDir = stateDir,
        )

        val source = if (externalUrl.isNotEmpty()) {
            PackageSource.External(
                downloadUrl = externalUrl,
                packageSize = fileSize,
                sha256 = sha256,
            )
        } else {
            val file = artifactFile ?: throw GradleException("Artifact file is required for R2 upload.")
            logger.lifecycle(
                "Uploading {} ({} bytes, sha256={}...) to update service...",
                file.name,
                fileSize,
                sha256!!.take(12),
            )
            val uploadId = publisher.uploadToR2(file = file, sha256 = sha256)
            PackageSource.R2(uploadId = uploadId)
        }

        val distributionJson = buildDistributionPayload(
            title = title,
            notes = notes,
            packageName = pkgName,
            packageType = pkgType,
            versionCode = code,
            versionName = verName,
            targetOs = targetOs,
            targetArch = targetArch,
            source = source,
        )
        val appendPackagesJson = buildAppendPackagesPayload(
            packageName = pkgName,
            packageType = pkgType,
            versionCode = code,
            versionName = verName,
            targetOs = targetOs,
            targetArch = targetArch,
            source = source,
        )
        val receipt = publisher.publishOrAppendPackage(
            title = title,
            explicitDistributionId = explicitDistributionId,
            distributionJson = distributionJson,
            appendPackagesJson = appendPackagesJson,
        )
        if (receipt.appended) {
            logger.lifecycle(
                "Appended to {} distributionId={} updatedAt={} (addedPackages={})",
                receipt.software,
                receipt.distributionId,
                receipt.updatedAt ?: receipt.publishedAt,
                receipt.packageCount,
            )
        } else {
            logger.lifecycle(
                "Published {} distributionId={} publishedAt={} (packages={})",
                receipt.software,
                receipt.distributionId,
                receipt.publishedAt,
                receipt.packageCount,
            )
        }
    }

    private fun resolveArtifactFile(required: Boolean, targetOs: String, currentVersionName: String): File? {
        val explicit = releaseFilePath.orNull?.trim().orEmpty()
        if (explicit.isNotEmpty()) {
            val file = project.file(explicit)
            if (!file.isFile) {
                throw GradleException("Specified updater.releaseFile does not exist: ${file.absolutePath}")
            }
            return file
        }
        val ext = defaultExtensionForOs(targetOs)
        val root = binariesDir.get().asFile
        val searchDirs = listOf(
            root.resolve("main-release/$ext"),
            root.resolve("main/$ext"),
        )
        val staleCandidates = mutableListOf<String>()
        for (dir in searchDirs) {
            if (!dir.isDirectory) continue
            val allExt = dir.listFiles { f -> f.isFile && f.extension.equals(ext, ignoreCase = true) }.orEmpty()
            val versionMatches = allExt.filter { it.name.contains(currentVersionName) }
            if (versionMatches.size == 1) return versionMatches.single()
            if (versionMatches.size > 1) {
                throw GradleException(
                    "Multiple .$ext artifacts matching version $currentVersionName found in ${dir.absolutePath}: " +
                        "${versionMatches.joinToString { it.name }}. Specify -Pupdater.releaseFile=<path> explicitly.",
                )
            }
            staleCandidates.addAll(allExt.map { it.name })
        }
        if (required) {
            val staleHint = if (staleCandidates.isNotEmpty()) {
                " Found only non-matching file(s): ${staleCandidates.joinToString()}."
            } else {
                ""
            }
            throw GradleException(
                "No .$ext package matching version $currentVersionName found under ${root.absolutePath}.$staleHint " +
                    "Build a release package first (e.g. ./gradlew packageRelease${ext.replaceFirstChar(Char::uppercase)}) " +
                    "or pass -Pupdater.releaseFile=<path>.",
            )
        }
        return null
    }

    private fun resolveReleaseNotes(): String? {
        val inline = releaseNotes.orNull?.trim().orEmpty()
        if (inline.isNotEmpty()) return inline
        val notesPath = releaseNotesFile.orNull?.trim().orEmpty()
        if (notesPath.isNotEmpty()) {
            val file = project.file(notesPath)
            if (!file.isFile) {
                throw GradleException("Specified updater.releaseNotesFile does not exist: ${file.absolutePath}")
            }
            return file.readText(StandardCharsets.UTF_8).trim().ifEmpty { null }
        }
        return null
    }
}

internal sealed interface PackageSource {
    data class R2(val uploadId: String) : PackageSource
    data class External(
        val downloadUrl: String,
        val packageSize: Long?,
        val sha256: String?,
    ) : PackageSource
}

internal data class PublishReceipt(
    val software: String,
    val distributionId: String,
    val publishedAt: String,
    val packageCount: Int,
    val updatedAt: String? = null,
    val appended: Boolean = false,
)

internal class UpdaterPublisherClient(
    private val baseUrl: String,
    private val software: String,
    private val token: String,
    private val stateDir: File,
    private val httpClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(Duration.ofSeconds(15))
        .readTimeout(Duration.ofSeconds(60))
        .writeTimeout(Duration.ofMinutes(15))
        .followRedirects(false)
        .followSslRedirects(false)
        .fastFallback(true)
        .build(),
    private val sleepMillis: (Long) -> Unit = Thread::sleep,
) {
    private data class SimpleHttpResponse(
        val statusCode: Int,
        val body: String,
        val retryAfterHeader: String?,
    )

    fun uploadToR2(file: File, sha256: String): String {
        val uploadPayload = JsonOutput.toJson(
            linkedMapOf(
                "filename" to file.name,
                "size" to file.length().toString(),
                "checksumAlgorithm" to "sha256",
                "checksumValue" to sha256,
            ),
        )
        var uploadKey = loadOrCreateIdempotencyKey(stateDir, "upload", uploadPayload)
        var grantResponse = postJson(
            url = "$baseUrl/api/v1/publish/$software/uploads",
            body = uploadPayload,
            idempotencyKey = uploadKey,
        )
        if (grantResponse.statusCode == 410) {
            // Previous upload grant expired; clear cached key and register a fresh upload once.
            clearIdempotencyRecord(stateDir, "upload")
            uploadKey = loadOrCreateIdempotencyKey(stateDir, "upload", uploadPayload)
            grantResponse = postJson(
                url = "$baseUrl/api/v1/publish/$software/uploads",
                body = uploadPayload,
                idempotencyKey = uploadKey,
            )
        }
        if (grantResponse.statusCode !in setOf(200, 201)) {
            throw GradleException(
                "Failed to register R2 upload (HTTP ${grantResponse.statusCode}): " +
                    summarizeError(grantResponse.body),
            )
        }

        val grant = parseJsonObject(grantResponse.body)
        val uploadId = grant["uploadId"]?.toString()?.takeIf { it.isNotBlank() }
            ?: throw GradleException("Upload registration response missing uploadId")
        val status = grant["status"]?.toString().orEmpty()

        if (status == "ISSUED") {
            val uploadUrl = grant["uploadUrl"]?.toString()?.takeIf { it.isNotBlank() }
                ?: throw GradleException("Upload registration response missing uploadUrl")
            @Suppress("UNCHECKED_CAST")
            val headers = grant["headers"] as? Map<String, Any?> ?: emptyMap()
            val contentType = headers["Content-Type"]?.toString()?.takeIf { it.isNotBlank() }
                ?: "application/octet-stream"

            // Never send Authorization header to presigned R2 URL and never follow redirects.
            val putRequest = Request.Builder()
                .url(uploadUrl)
                .put(file.asRequestBody(contentType.toMediaType()))
                .build()
            val putCode = httpClient.newCall(putRequest).execute().use { it.code }
            if (putCode !in 200..299) {
                throw GradleException("Direct PUT to R2 failed with HTTP $putCode")
            }
        }

        return completeAndAwaitReady(uploadId)
    }

    private fun completeAndAwaitReady(uploadId: String): String {
        val completeUrl = "$baseUrl/api/v1/publish/$software/uploads/$uploadId/complete"
        val statusUrl = "$baseUrl/api/v1/publish/$software/uploads/$uploadId"

        val completeResponse = postJson(url = completeUrl, body = "{}", idempotencyKey = null)
        when (completeResponse.statusCode) {
            200 -> {
                val obj = parseJsonObject(completeResponse.body)
                val status = obj["status"]?.toString().orEmpty()
                if (status == "READY" || status == "ATTACHED") return uploadId
                throw GradleException("Upload $uploadId did not become READY after complete (status=$status)")
            }
            202 -> {
                var retryAfterSeconds = parseRetryAfterSeconds(completeResponse.retryAfterHeader)
                repeat(MAX_VERIFY_POLLS) { attempt ->
                    sleepMillis(retryAfterSeconds * 1000L)
                    val pollResponse = getJson(statusUrl)
                    if (pollResponse.statusCode != 200) {
                        throw GradleException(
                            "Failed to poll upload status (HTTP ${pollResponse.statusCode}): " +
                                summarizeError(pollResponse.body),
                        )
                    }
                    val obj = parseJsonObject(pollResponse.body)
                    when (val status = obj["status"]?.toString().orEmpty()) {
                        "READY", "ATTACHED" -> return uploadId
                        "VERIFYING" -> {
                            retryAfterSeconds = parseRetryAfterSeconds(pollResponse.retryAfterHeader)
                            if (attempt == MAX_VERIFY_POLLS / 2) {
                                // Trigger recovery complete once if verification appears stalled.
                                postJson(url = completeUrl, body = "{}", idempotencyKey = null)
                            }
                        }
                        else -> throw GradleException("Upload $uploadId entered terminal status=$status")
                    }
                }
                throw GradleException("Timed out waiting for upload $uploadId verification to become READY")
            }
            else -> throw GradleException(
                "Failed to complete upload $uploadId (HTTP ${completeResponse.statusCode}): " +
                    summarizeError(completeResponse.body),
            )
        }
    }

    fun findDistributionIdByTitle(title: String): String? {
        val response = getJson("$baseUrl/api/v1/publish/$software/distributions")
        if (response.statusCode != 200) {
            throw GradleException(
                "Failed to list existing distributions (HTTP ${response.statusCode}): " +
                    summarizeError(response.body),
            )
        }
        val body = parseJsonObject(response.body)
        @Suppress("UNCHECKED_CAST")
        val distributions = body["distributions"] as? List<Map<String, Any?>> ?: emptyList()
        val match = distributions.firstOrNull { it["title"]?.toString() == title } ?: return null
        val id = match["distributionId"]?.toString()?.trim().orEmpty()
        if (id.isEmpty()) {
            throw GradleException("Distribution matching title '$title' is missing distributionId")
        }
        validateDistributionId(id)
        return id
    }

    fun publishOrAppendPackage(
        title: String,
        explicitDistributionId: String? = null,
        distributionJson: String,
        appendPackagesJson: String,
    ): PublishReceipt {
        if (explicitDistributionId != null) {
            return appendPackages(explicitDistributionId, appendPackagesJson)
        }
        val existingId = findDistributionIdByTitle(title)
        if (existingId != null) {
            return appendPackages(existingId, appendPackagesJson)
        }
        val releaseKey = loadOrCreateIdempotencyKey(stateDir, "release", distributionJson)
        val response = postJson(
            url = "$baseUrl/api/v1/publish/$software/distributions",
            body = distributionJson,
            idempotencyKey = releaseKey,
        )
        if (response.statusCode == 409 && extractErrorCode(response.body) == "DISTRIBUTION_TITLE_CONFLICT") {
            val concurrentId = findDistributionIdByTitle(title)
            if (concurrentId != null) {
                return appendPackages(concurrentId, appendPackagesJson)
            }
        }
        return parsePublishReceipt(response, appended = false)
    }

    fun publishDistribution(distributionJson: String): PublishReceipt {
        val releaseKey = loadOrCreateIdempotencyKey(stateDir, "release", distributionJson)
        val response = postJson(
            url = "$baseUrl/api/v1/publish/$software/distributions",
            body = distributionJson,
            idempotencyKey = releaseKey,
        )
        return parsePublishReceipt(response, appended = false)
    }

    fun appendPackages(distributionId: String, appendPackagesJson: String): PublishReceipt {
        validateDistributionId(distributionId)
        val appendKey = loadOrCreateIdempotencyKey(stateDir, "append-$distributionId", appendPackagesJson)
        val response = postJson(
            url = "$baseUrl/api/v1/publish/$software/distributions/$distributionId/packages",
            body = appendPackagesJson,
            idempotencyKey = appendKey,
        )
        return parsePublishReceipt(response, appended = true)
    }

    private fun parsePublishReceipt(response: SimpleHttpResponse, appended: Boolean): PublishReceipt {
        if (response.statusCode !in setOf(200, 201)) {
            val action = if (appended) "append packages to distribution" else "publish distribution"
            throw GradleException(
                "Failed to $action (HTTP ${response.statusCode}): " +
                    summarizeError(response.body),
            )
        }
        val body = parseJsonObject(response.body)
        val packages = body["packages"] as? List<*> ?: emptyList<Any?>()
        return PublishReceipt(
            software = body["software"]?.toString() ?: software,
            distributionId = body["distributionId"]?.toString().orEmpty(),
            publishedAt = body["publishedAt"]?.toString().orEmpty(),
            packageCount = packages.size,
            updatedAt = body["updatedAt"]?.toString()?.takeIf { it.isNotBlank() },
            appended = appended,
        )
    }

    private fun postJson(url: String, body: String, idempotencyKey: String?): SimpleHttpResponse {
        val builder = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer $token")
            .post(body.toRequestBody(JSON_MEDIA_TYPE))
        if (idempotencyKey != null) {
            builder.header("Idempotency-Key", idempotencyKey)
        }
        return execute(builder.build())
    }

    private fun getJson(url: String): SimpleHttpResponse {
        val request = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer $token")
            .get()
            .build()
        return execute(request)
    }

    private fun execute(request: Request): SimpleHttpResponse =
        httpClient.newCall(request).execute().use { response: Response ->
            SimpleHttpResponse(
                statusCode = response.code,
                body = response.body.string(),
                retryAfterHeader = response.header("Retry-After"),
            )
        }

    private companion object {
        val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
        const val MAX_VERIFY_POLLS = 20
    }
}

internal fun buildDistributionPayload(
    title: String,
    notes: String?,
    packageName: String,
    packageType: String,
    versionCode: Long,
    versionName: String,
    targetOs: String,
    targetArch: String,
    source: PackageSource,
): String {
    val pkg = buildPackageEntry(
        packageName = packageName,
        packageType = packageType,
        versionCode = versionCode,
        versionName = versionName,
        targetOs = targetOs,
        targetArch = targetArch,
        source = source,
    )
    val payload = linkedMapOf<String, Any?>(
        "title" to title,
        "packages" to listOf(pkg),
    )
    if (!notes.isNullOrBlank()) {
        payload["descriptionMarkdown"] = notes
        payload["descriptionPlainText"] = notes
    }
    return JsonOutput.toJson(payload)
}

internal fun buildAppendPackagesPayload(
    packageName: String,
    packageType: String,
    versionCode: Long,
    versionName: String,
    targetOs: String,
    targetArch: String,
    source: PackageSource,
): String {
    val pkg = buildPackageEntry(
        packageName = packageName,
        packageType = packageType,
        versionCode = versionCode,
        versionName = versionName,
        targetOs = targetOs,
        targetArch = targetArch,
        source = source,
    )
    return JsonOutput.toJson(linkedMapOf("packages" to listOf(pkg)))
}

private fun buildPackageEntry(
    packageName: String,
    packageType: String,
    versionCode: Long,
    versionName: String,
    targetOs: String,
    targetArch: String,
    source: PackageSource,
): Map<String, Any?> {
    val pkg = linkedMapOf<String, Any?>(
        "name" to packageName,
        "packageType" to packageType,
        "versionCode" to versionCode.toString(),
        "versionName" to versionName,
        "targets" to listOf(linkedMapOf("os" to targetOs, "arch" to targetArch)),
    )
    when (source) {
        is PackageSource.R2 -> {
            pkg["source"] = "r2"
            pkg["uploadId"] = source.uploadId
        }
        is PackageSource.External -> {
            pkg["source"] = "external"
            pkg["downloadUrl"] = source.downloadUrl
            if (source.packageSize != null) {
                pkg["packageSize"] = source.packageSize.toString()
            }
            if (!source.sha256.isNullOrBlank()) {
                pkg["checksumAlgorithm"] = "sha256"
                pkg["checksumValue"] = source.sha256
            }
        }
    }
    return pkg
}

internal fun loadOrCreateIdempotencyKey(stateDir: File, prefix: String, payloadJson: String): String {
    stateDir.mkdirs()
    val payloadFile = stateDir.resolve("$prefix.json")
    val keyFile = stateDir.resolve("$prefix.key")
    val expectedBytes = payloadJson.toByteArray(StandardCharsets.UTF_8)
    if (payloadFile.isFile && keyFile.isFile && payloadFile.readBytes().contentEquals(expectedBytes)) {
        val existingKey = keyFile.readText(StandardCharsets.UTF_8).trim()
        if (existingKey.isNotEmpty()) return existingKey
    }
    val newKey = UUID.randomUUID().toString()
    payloadFile.writeBytes(expectedBytes)
    keyFile.writeText(newKey, StandardCharsets.UTF_8)
    return newKey
}

internal fun clearIdempotencyRecord(stateDir: File, prefix: String) {
    stateDir.resolve("$prefix.json").delete()
    stateDir.resolve("$prefix.key").delete()
}

internal fun computeSha256Hex(file: File): String {
    val digest = MessageDigest.getInstance("SHA-256")
    file.inputStream().use { input ->
        val buffer = ByteArray(8192)
        while (true) {
            val read = input.read(buffer)
            if (read <= 0) break
            digest.update(buffer, 0, read)
        }
    }
    return digest.digest().joinToString("") { "%02x".format(it) }
}

internal fun normalizeAndValidateBaseUrl(raw: String): String {
    val trimmed = raw.trim().trimEnd('/')
    if (trimmed.isEmpty()) {
        throw GradleException("Missing updater.baseUrl. Set updater.baseUrl in local.properties.")
    }
    val uri = runCatching { URI(trimmed) }.getOrNull()
        ?: throw GradleException("Invalid updater.baseUrl: $trimmed")
    val scheme = uri.scheme?.lowercase()
    val host = uri.host?.lowercase()
    val isLoopback = host == "localhost" || host == "127.0.0.1" || host == "::1" || host == "[::1]"
    if (scheme != "https" && !(scheme == "http" && isLoopback)) {
        throw GradleException("updater.baseUrl must use HTTPS (or loopback HTTP for local testing): $trimmed")
    }
    if (!uri.path.isNullOrEmpty() || uri.query != null || uri.fragment != null || uri.userInfo != null) {
        throw GradleException("updater.baseUrl must be an origin without path, query, fragment, or credentials: $trimmed")
    }
    return trimmed
}

internal fun validateSoftware(raw: String): String {
    val trimmed = raw.trim()
    if (!Regex("^[a-z0-9][a-z0-9._-]{0,99}$").matches(trimmed)) {
        throw GradleException("Invalid updater.software '$trimmed'; expected [a-z0-9][a-z0-9._-]{0,99}.")
    }
    return trimmed
}

internal fun validateOs(os: String) {
    if (os !in setOf("Windows", "Linux", "MacOS", "Android")) {
        throw GradleException("Invalid updater.os '$os'; expected Windows, Linux, MacOS, or Android.")
    }
}

internal fun validateArch(arch: String) {
    if (arch !in setOf("X86_64", "ARM64")) {
        throw GradleException("Invalid updater.arch '$arch'; expected X86_64 or ARM64.")
    }
}

internal fun validatePackageType(packageType: String) {
    if (!Regex("^[a-z0-9][a-z0-9-]{0,31}$").matches(packageType)) {
        throw GradleException("Invalid updater.packageType '$packageType'; expected [a-z0-9][a-z0-9-]{0,31}.")
    }
}

internal fun validateDistributionId(distributionId: String) {
    if (!Regex("^[A-Za-z0-9_-]{1,64}$").matches(distributionId)) {
        throw GradleException("Invalid updater.distributionId '$distributionId'.")
    }
}

internal fun detectUpdaterOs(osName: String = System.getProperty("os.name").orEmpty()): String = when {
    osName.startsWith("Mac", ignoreCase = true) -> "MacOS"
    osName.startsWith("Windows", ignoreCase = true) -> "Windows"
    osName.startsWith("Linux", ignoreCase = true) -> "Linux"
    else -> throw GradleException("Unsupported host OS for updater publishing: $osName")
}

internal fun detectUpdaterArch(osArch: String = System.getProperty("os.arch").orEmpty()): String =
    when (osArch.lowercase()) {
        "aarch64", "arm64" -> "ARM64"
        "x86_64", "amd64" -> "X86_64"
        else -> throw GradleException("Unsupported host arch for updater publishing: $osArch")
    }

internal fun defaultExtensionForOs(targetOs: String): String = when (targetOs) {
    "MacOS" -> "dmg"
    "Windows" -> "msi"
    "Linux" -> "deb"
    else -> throw GradleException("No default desktop package extension for OS: $targetOs")
}

internal fun resolvePackageType(override: String, artifactFile: File?, targetOs: String): String {
    if (override.isNotEmpty()) return override
    val ext = artifactFile?.extension?.lowercase().orEmpty()
    if (ext.isNotEmpty()) return ext
    return defaultExtensionForOs(targetOs)
}

@Suppress("UNCHECKED_CAST")
private fun parseJsonObject(body: String): Map<String, Any?> =
    JsonSlurper().parseText(body) as? Map<String, Any?>
        ?: throw GradleException("Expected JSON object response")

private fun extractErrorCode(body: String): String? {
    val parsed = runCatching { parseJsonObject(body) }.getOrNull()
    @Suppress("UNCHECKED_CAST")
    val error = parsed?.get("error") as? Map<String, Any?>
    return error?.get("code")?.toString()?.takeIf { it.isNotBlank() }
}

private fun summarizeError(body: String): String {
    val parsed = runCatching { parseJsonObject(body) }.getOrNull()
    @Suppress("UNCHECKED_CAST")
    val error = parsed?.get("error") as? Map<String, Any?>
    if (error != null) {
        val code = error["code"]?.toString().orEmpty()
        val message = error["message"]?.toString().orEmpty()
        return "$code: $message".trim(':', ' ')
    }
    return body.take(300)
}

private fun parseRetryAfterSeconds(rawHeader: String?): Long {
    val header = rawHeader?.trim().orEmpty()
    return header.toLongOrNull()?.coerceIn(1L, 30L) ?: 2L
}
