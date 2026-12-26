package top.ntutn.floatclock.linux

import java.awt.image.BufferedImage
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals

class DBusWireTest {
    @Test
    fun resolveSessionBusPathParsesEnvAndPercentEncoding() {
        assertEquals(
            Path.of("/run/user/1000/bus"),
            resolveSessionBusPath(envAddress = "unix:path=/run/user/1000/bus", xdgRuntimeDir = null),
        )
        assertEquals(
            Path.of("/tmp/my bus/socket"),
            resolveSessionBusPath(
                envAddress = "unix:abstract=/tmp/ignored;unix:path=/tmp/my%20bus/socket,guid=abc",
                xdgRuntimeDir = null,
            ),
        )
    }

    @Test
    fun dbusWriterAlignsEmptyStructArrayToEightBytes() {
        val writer = DBusWriter().apply {
            writeByte(1) // offset 1
            writeArray(elementAlignment = 8) {
                // empty a(iiay): 4-byte length (at offset 4..8) + pad to 8 (already 8)
            }
            writeByte(2) // offset 8
            writeArray(elementAlignment = 8) {
                // empty a(iiay): 4-byte length (at offset 12..16) + pad to 8 (already 16)
            }
            writeUInt32(0x11223344) // offset 16..20
            writeArray(elementAlignment = 8) {
                // empty a(iiay): 4-byte length (at offset 20..24) + pad to 8 (already 24)
            }
        }
        val bytes = writer.toByteArray()
        assertEquals(24, bytes.size)

        // 当数组长度写完落在 8n+4 时，空数组也必须补齐 4 字节到 8n+8
        val padded = DBusWriter().apply {
            writeArray(elementAlignment = 8) {}
        }.toByteArray()
        assertEquals(8, padded.size)
        assertContentEquals(byteArrayOf(0, 0, 0, 0, 0, 0, 0, 0), padded)
    }

    @Test
    fun encodeDBusMessageProducesEightByteAlignedHeader() {
        val body = DBusWriter().apply { writeString("/StatusNotifierItem") }.toByteArray()
        val encoded = encodeDBusMessage(
            DBusMessage(
                type = DBUS_TYPE_METHOD_CALL,
                flags = 0,
                serial = 7,
                path = "/StatusNotifierWatcher",
                interfaceName = "org.kde.StatusNotifierWatcher",
                member = "RegisterStatusNotifierItem",
                destination = "org.kde.StatusNotifierWatcher",
                signature = "s",
                body = body,
            ),
        )
        // Header length (excluding body) must be a multiple of 8 bytes
        val headerLength = encoded.size - body.size
        assertEquals(0, headerLength % 8)
        assertEquals('l'.code.toByte(), encoded[0])
        assertEquals(DBUS_TYPE_METHOD_CALL, encoded[1])
    }

    @Test
    fun bufferedImageToSniPixmapEncodesNetworkOrderArgbWithAlpha() {
        val image = BufferedImage(2, 1, BufferedImage.TYPE_INT_ARGB)
        // Pixel (0, 0): fully transparent
        image.setRGB(0, 0, 0x00000000)
        // Pixel (1, 0): semi-transparent purple (A=0x80, R=0x9C, G=0x9B, B=0xA3)
        image.setRGB(1, 0, 0x809C9BA3.toInt())

        val pixmap = bufferedImageToSniPixmap(image)
        assertEquals(2, pixmap.width)
        assertEquals(1, pixmap.height)
        assertContentEquals(
            byteArrayOf(
                0x00, 0x00, 0x00, 0x00,
                0x80.toByte(), 0x9C.toByte(), 0x9B.toByte(), 0xA3.toByte(),
            ),
            pixmap.argbNetworkBytes,
        )
    }
}
