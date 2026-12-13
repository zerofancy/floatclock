import com.sun.net.httpserver.HttpServer
import groovy.json.JsonSlurper
import org.gradle.api.GradleException
import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PublishUpdaterReleaseTaskTest {
    @Test
    fun validatesBaseUrlSoftwareOsArchAndPackageType() {
        assertEquals("https://zp.ntutn.top", normalizeAndValidateBaseUrl("https://zp.ntutn.top/"))
        assertEquals("http://127.0.0.1:18082", normalizeAndValidateBaseUrl("http://127.0.0.1:18082"))
        assertFailsWith<GradleException> { normalizeAndValidateBaseUrl("http://zp.ntutn.top") }
        assertFailsWith<GradleException> { normalizeAndValidateBaseUrl("https://zp.ntutn.top/api") }

        assertEquals("floatclock", validateSoftware("floatclock"))
        assertFailsWith<GradleException> { validateSoftware("FloatClock") }

        assertEquals("MacOS", detectUpdaterOs("Mac OS X"))
        assertEquals("Windows", detectUpdaterOs("Windows 11"))
        assertEquals("Linux", detectUpdaterOs("Linux"))

        assertEquals("ARM64", detectUpdaterArch("aarch64"))
        assertEquals("X86_64", detectUpdaterArch("amd64"))
        assertFailsWith<GradleException> { detectUpdaterArch("x86") }
    }

    @Test
    fun r2PayloadOmitsExternalOnlyFieldsAndExternalPayloadIncludesChecksum() {
        val r2Json = buildDistributionPayload(
            title = "FloatClock 2.1.1",
            notes = "- bug fixes",
            packageName = "MacOS ARM64 DMG",
            packageType = "dmg",
            versionCode = 1L,
            versionName = "2.1.1",
            targetOs = "MacOS",
            targetArch = "ARM64",
            source = PackageSource.R2("00000000-0000-4000-8000-000000000001"),
        )
        @Suppress("UNCHECKED_CAST")
        val r2Obj = JsonSlurper().parseText(r2Json) as Map<String, Any?>
        @Suppress("UNCHECKED_CAST")
        val r2Pkg = (r2Obj["packages"] as List<Map<String, Any?>>).single()
        assertEquals("r2", r2Pkg["source"])
        assertEquals("00000000-0000-4000-8000-000000000001", r2Pkg["uploadId"])
        assertEquals("1", r2Pkg["versionCode"])
        assertFalse("downloadUrl" in r2Pkg)
        assertFalse("packageSize" in r2Pkg)
        assertFalse("checksumAlgorithm" in r2Pkg)
        assertFalse("checksumValue" in r2Pkg)

        val extJson = buildDistributionPayload(
            title = "FloatClock 2.1.1",
            notes = null,
            packageName = "Linux X86_64 DEB",
            packageType = "deb",
            versionCode = 2L,
            versionName = "2.1.1",
            targetOs = "Linux",
            targetArch = "X86_64",
            source = PackageSource.External("https://example.com/floatclock.deb", 1024L, "a".repeat(64)),
        )
        @Suppress("UNCHECKED_CAST")
        val extObj = JsonSlurper().parseText(extJson) as Map<String, Any?>
        assertFalse("descriptionMarkdown" in extObj)
        @Suppress("UNCHECKED_CAST")
        val extPkg = (extObj["packages"] as List<Map<String, Any?>>).single()
        assertEquals("external", extPkg["source"])
        assertEquals("https://example.com/floatclock.deb", extPkg["downloadUrl"])
        assertEquals("1024", extPkg["packageSize"])
        assertEquals("sha256", extPkg["checksumAlgorithm"])
        assertEquals("a".repeat(64), extPkg["checksumValue"])
    }

    @Test
    fun idempotencyKeyReusesKeyForIdenticalPayloadAndRotatesOnChange() {
        val tempDir = Files.createTempDirectory("updater-idempotency-test").toFile()
        try {
            val k1 = loadOrCreateIdempotencyKey(tempDir, "release", """{"title":"A"}""")
            val k2 = loadOrCreateIdempotencyKey(tempDir, "release", """{"title":"A"}""")
            val k3 = loadOrCreateIdempotencyKey(tempDir, "release", """{"title":"B"}""")
            assertEquals(k1, k2)
            assertNotEquals(k1, k3)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun r2UploadFlowSendsNoAuthToPresignedUrlPolls202AndPublishesDistribution() {
        val tempDir = Files.createTempDirectory("updater-client-test").toFile()
        val artifact = tempDir.resolve("floatclock-2.1.1.dmg").apply {
            writeBytes("fake-dmg-payload".toByteArray(StandardCharsets.UTF_8))
        }
        val expectedSha = computeSha256Hex(artifact)
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val port = server.address.port
        val uploadId = "00000000-0000-4000-8000-000000000042"
        val putAuthHeader = arrayOfNulls<String>(1)
        val putBody = arrayOfNulls<ByteArray>(1)
        val pollCount = AtomicInteger(0)

        server.createContext("/api/v1/publish/floatclock/uploads") { exchange ->
            val path = exchange.requestURI.path
            when {
                exchange.requestMethod == "POST" && path == "/api/v1/publish/floatclock/uploads" -> {
                    assertEquals("Bearer secret-token", exchange.requestHeaders.getFirst("Authorization"))
                    assertTrue(!exchange.requestHeaders.getFirst("Idempotency-Key").isNullOrBlank())
                    val response = """{
                        "uploadId": "$uploadId",
                        "status": "ISSUED",
                        "filename": "floatclock-2.1.1.dmg",
                        "uploadUrl": "http://127.0.0.1:$port/r2-presigned/object",
                        "method": "PUT",
                        "headers": {"Content-Type": "application/octet-stream"}
                    }""".toByteArray(StandardCharsets.UTF_8)
                    exchange.sendResponseHeaders(201, response.size.toLong())
                    exchange.responseBody.use { it.write(response) }
                }
                exchange.requestMethod == "POST" && path == "/api/v1/publish/floatclock/uploads/$uploadId/complete" -> {
                    assertEquals("Bearer secret-token", exchange.requestHeaders.getFirst("Authorization"))
                    exchange.responseHeaders.add("Retry-After", "1")
                    val response = """{"uploadId":"$uploadId","status":"VERIFYING"}""".toByteArray(StandardCharsets.UTF_8)
                    exchange.sendResponseHeaders(202, response.size.toLong())
                    exchange.responseBody.use { it.write(response) }
                }
                exchange.requestMethod == "GET" && path == "/api/v1/publish/floatclock/uploads/$uploadId" -> {
                    assertEquals("Bearer secret-token", exchange.requestHeaders.getFirst("Authorization"))
                    val status = if (pollCount.incrementAndGet() == 1) "VERIFYING" else "READY"
                    val response = """{"uploadId":"$uploadId","status":"$status"}""".toByteArray(StandardCharsets.UTF_8)
                    exchange.sendResponseHeaders(200, response.size.toLong())
                    exchange.responseBody.use { it.write(response) }
                }
                else -> exchange.sendResponseHeaders(404, -1)
            }
        }

        server.createContext("/r2-presigned/object") { exchange ->
            assertEquals("PUT", exchange.requestMethod)
            putAuthHeader[0] = exchange.requestHeaders.getFirst("Authorization")
            assertEquals("application/octet-stream", exchange.requestHeaders.getFirst("Content-Type"))
            putBody[0] = exchange.requestBody.readBytes()
            exchange.sendResponseHeaders(200, -1)
            exchange.close()
        }

        server.createContext("/api/v1/publish/floatclock/distributions") { exchange ->
            assertEquals("POST", exchange.requestMethod)
            assertEquals("Bearer secret-token", exchange.requestHeaders.getFirst("Authorization"))
            assertTrue(!exchange.requestHeaders.getFirst("Idempotency-Key").isNullOrBlank())
            val reqBody = exchange.requestBody.readBytes().toString(StandardCharsets.UTF_8)
            assertTrue(reqBody.contains(uploadId))
            val response = """{
                "software": "floatclock",
                "distributionId": "99",
                "publishedAt": "2026-12-09T06:00:00Z",
                "packages": [{"packageId": "100", "name": "MacOS ARM64 DMG"}]
            }""".toByteArray(StandardCharsets.UTF_8)
            exchange.sendResponseHeaders(201, response.size.toLong())
            exchange.responseBody.use { it.write(response) }
        }

        server.start()
        try {
            val client = UpdaterPublisherClient(
                baseUrl = "http://127.0.0.1:$port",
                software = "floatclock",
                token = "secret-token",
                stateDir = tempDir.resolve("state"),
                sleepMillis = {},
            )
            val returnedId = client.uploadToR2(artifact, expectedSha)
            assertEquals(uploadId, returnedId)
            assertNull(putAuthHeader[0], "Authorization header must never be sent to presigned R2 URL")
            assertEquals("fake-dmg-payload", putBody[0]?.toString(StandardCharsets.UTF_8))
            assertEquals(2, pollCount.get())

            val payload = buildDistributionPayload(
                title = "FloatClock 2.1.1",
                notes = "Release notes",
                packageName = "MacOS ARM64 DMG",
                packageType = "dmg",
                versionCode = 1L,
                versionName = "2.1.1",
                targetOs = "MacOS",
                targetArch = "ARM64",
                source = PackageSource.R2(returnedId),
            )
            val receipt = client.publishDistribution(payload)
            assertEquals("floatclock", receipt.software)
            assertEquals("99", receipt.distributionId)
            assertEquals(1, receipt.packageCount)
        } finally {
            server.stop(0)
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun appendPayloadOmitsDistributionMetadataAndValidatesDistributionId() {
        val appendJson = buildAppendPackagesPayload(
            packageName = "Linux X86_64 DEB",
            packageType = "deb",
            versionCode = 1L,
            versionName = "2.1.1",
            targetOs = "Linux",
            targetArch = "X86_64",
            source = PackageSource.R2("00000000-0000-4000-8000-000000000002"),
        )
        @Suppress("UNCHECKED_CAST")
        val obj = JsonSlurper().parseText(appendJson) as Map<String, Any?>
        assertEquals(setOf("packages"), obj.keys)
        @Suppress("UNCHECKED_CAST")
        val pkg = (obj["packages"] as List<Map<String, Any?>>).single()
        assertEquals("Linux X86_64 DEB", pkg["name"])
        assertEquals("r2", pkg["source"])
        assertEquals("00000000-0000-4000-8000-000000000002", pkg["uploadId"])

        validateDistributionId("29")
        assertFailsWith<GradleException> { validateDistributionId("../29") }
        assertFailsWith<GradleException> { validateDistributionId("") }
    }

    @Test
    fun publishOrAppendFindsExistingDistributionByTitleAndAppendsPackage() {
        val tempDir = Files.createTempDirectory("updater-append-test").toFile()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val port = server.address.port
        val postCreateCount = AtomicInteger(0)
        val appendCalls = AtomicInteger(0)
        val capturedAppendBody = arrayOfNulls<String>(1)

        server.createContext("/api/v1/publish/floatclock/distributions") { exchange ->
            val path = exchange.requestURI.path
            when {
                exchange.requestMethod == "GET" && path == "/api/v1/publish/floatclock/distributions" -> {
                    assertEquals("Bearer secret-token", exchange.requestHeaders.getFirst("Authorization"))
                    val response = """{
                        "software": "floatclock",
                        "distributions": [
                            {"distributionId": "29", "title": "FloatClock 2.1.1", "publishedAt": "2026-12-09T06:24:44Z", "packageCount": "1"}
                        ]
                    }""".toByteArray(StandardCharsets.UTF_8)
                    exchange.sendResponseHeaders(200, response.size.toLong())
                    exchange.responseBody.use { it.write(response) }
                }
                exchange.requestMethod == "POST" && path == "/api/v1/publish/floatclock/distributions" -> {
                    postCreateCount.incrementAndGet()
                    exchange.sendResponseHeaders(409, -1)
                }
                exchange.requestMethod == "POST" && path == "/api/v1/publish/floatclock/distributions/29/packages" -> {
                    appendCalls.incrementAndGet()
                    assertEquals("Bearer secret-token", exchange.requestHeaders.getFirst("Authorization"))
                    assertTrue(!exchange.requestHeaders.getFirst("Idempotency-Key").isNullOrBlank())
                    capturedAppendBody[0] = exchange.requestBody.readBytes().toString(StandardCharsets.UTF_8)
                    val response = """{
                        "software": "floatclock",
                        "distributionId": "29",
                        "publishedAt": "2026-12-09T06:24:44Z",
                        "updatedAt": "2026-12-13T03:15:00Z",
                        "packages": [{"packageId": "38", "name": "Linux X86_64 DEB"}]
                    }""".toByteArray(StandardCharsets.UTF_8)
                    exchange.sendResponseHeaders(201, response.size.toLong())
                    exchange.responseBody.use { it.write(response) }
                }
                else -> exchange.sendResponseHeaders(404, -1)
            }
        }

        server.start()
        try {
            val client = UpdaterPublisherClient(
                baseUrl = "http://127.0.0.1:$port",
                software = "floatclock",
                token = "secret-token",
                stateDir = tempDir.resolve("state"),
                sleepMillis = {},
            )
            val source = PackageSource.R2("00000000-0000-4000-8000-000000000099")
            val receipt = client.publishOrAppendPackage(
                title = "FloatClock 2.1.1",
                distributionJson = buildDistributionPayload(
                    title = "FloatClock 2.1.1",
                    notes = null,
                    packageName = "Linux X86_64 DEB",
                    packageType = "deb",
                    versionCode = 1L,
                    versionName = "2.1.1",
                    targetOs = "Linux",
                    targetArch = "X86_64",
                    source = source,
                ),
                appendPackagesJson = buildAppendPackagesPayload(
                    packageName = "Linux X86_64 DEB",
                    packageType = "deb",
                    versionCode = 1L,
                    versionName = "2.1.1",
                    targetOs = "Linux",
                    targetArch = "X86_64",
                    source = source,
                ),
            )
            assertEquals(0, postCreateCount.get())
            assertEquals(1, appendCalls.get())
            assertTrue(receipt.appended)
            assertEquals("29", receipt.distributionId)
            assertEquals("2026-12-13T03:15:00Z", receipt.updatedAt)
            assertEquals(1, receipt.packageCount)
            assertFalse(capturedAppendBody[0]!!.contains("\"title\""))
        } finally {
            server.stop(0)
            tempDir.deleteRecursively()
        }
    }
}
