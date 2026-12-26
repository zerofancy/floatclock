package top.ntutn.floatclock.linux

import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.IOException
import java.net.UnixDomainSocketAddress
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.SocketChannel
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path

internal const val DBUS_TYPE_METHOD_CALL: Byte = 1
internal const val DBUS_TYPE_METHOD_RETURN: Byte = 2
internal const val DBUS_TYPE_ERROR: Byte = 3
internal const val DBUS_TYPE_SIGNAL: Byte = 4

private const val DBUS_HEADER_FIELD_PATH: Byte = 1
private const val DBUS_HEADER_FIELD_INTERFACE: Byte = 2
private const val DBUS_HEADER_FIELD_MEMBER: Byte = 3
private const val DBUS_HEADER_FIELD_ERROR_NAME: Byte = 4
private const val DBUS_HEADER_FIELD_REPLY_SERIAL: Byte = 5
private const val DBUS_HEADER_FIELD_DESTINATION: Byte = 6
private const val DBUS_HEADER_FIELD_SENDER: Byte = 7
private const val DBUS_HEADER_FIELD_SIGNATURE: Byte = 8

private const val DBUS_ENDIAN_LITTLE: Byte = 'l'.code.toByte()
private const val DBUS_ENDIAN_BIG: Byte = 'B'.code.toByte()
private const val DBUS_PROTOCOL_VERSION: Byte = 1
private const val DBUS_FIXED_HEADER_SIZE = 16
private const val DBUS_HEADER_ALIGNMENT = 8
private const val MAX_DBUS_MESSAGE_BYTES = 16 * 1024 * 1024

internal data class DBusMessage(
    val type: Byte,
    val flags: Byte,
    val serial: Int,
    val path: String? = null,
    val interfaceName: String? = null,
    val member: String? = null,
    val errorName: String? = null,
    val replySerial: Int? = null,
    val destination: String? = null,
    val sender: String? = null,
    val signature: String = "",
    val body: ByteArray = ByteArray(0),
    val littleEndian: Boolean = true,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is DBusMessage) return false
        return type == other.type &&
            flags == other.flags &&
            serial == other.serial &&
            path == other.path &&
            interfaceName == other.interfaceName &&
            member == other.member &&
            errorName == other.errorName &&
            replySerial == other.replySerial &&
            destination == other.destination &&
            sender == other.sender &&
            signature == other.signature &&
            littleEndian == other.littleEndian &&
            body.contentEquals(other.body)
    }

    override fun hashCode(): Int {
        var result = type.toInt()
        result = 31 * result + flags.toInt()
        result = 31 * result + serial
        result = 31 * result + (path?.hashCode() ?: 0)
        result = 31 * result + (interfaceName?.hashCode() ?: 0)
        result = 31 * result + (member?.hashCode() ?: 0)
        result = 31 * result + (errorName?.hashCode() ?: 0)
        result = 31 * result + (replySerial ?: 0)
        result = 31 * result + (destination?.hashCode() ?: 0)
        result = 31 * result + (sender?.hashCode() ?: 0)
        result = 31 * result + signature.hashCode()
        result = 31 * result + littleEndian.hashCode()
        result = 31 * result + body.contentHashCode()
        return result
    }
}

/**
 * 小端序 D-Bus 二进制编码器，严格遵循 D-Bus 对齐规则（含空数组后的元素对齐）。
 */
internal class DBusWriter {
    private val out = ByteArrayOutputStream()

    val size: Int get() = out.size()

    fun align(boundary: Int) {
        if (boundary <= 1) return
        val remainder = out.size() % boundary
        if (remainder != 0) {
            repeat(boundary - remainder) { out.write(0) }
        }
    }

    fun writeByte(value: Byte) {
        out.write(value.toInt() and 0xFF)
    }

    fun writeBoolean(value: Boolean) {
        writeUInt32(if (value) 1 else 0)
    }

    fun writeInt32(value: Int) {
        writeUInt32(value)
    }

    fun writeUInt32(value: Int) {
        align(4)
        out.write(value and 0xFF)
        out.write((value ushr 8) and 0xFF)
        out.write((value ushr 16) and 0xFF)
        out.write((value ushr 24) and 0xFF)
    }

    fun writeString(value: String) {
        val bytes = value.toByteArray(StandardCharsets.UTF_8)
        writeUInt32(bytes.size)
        out.write(bytes)
        out.write(0)
    }

    fun writeObjectPath(value: String) {
        writeString(value)
    }

    fun writeSignature(value: String) {
        val bytes = value.toByteArray(StandardCharsets.US_ASCII)
        require(bytes.size <= 255) { "D-Bus signature exceeds 255 bytes" }
        out.write(bytes.size)
        out.write(bytes)
        out.write(0)
    }

    fun writeByteArray(bytes: ByteArray) {
        writeUInt32(bytes.size)
        out.write(bytes)
    }

    fun writeStruct(block: DBusWriter.() -> Unit) {
        align(8)
        block()
    }

    fun writeVariant(signature: String, block: DBusWriter.() -> Unit) {
        writeSignature(signature)
        block()
    }

    fun writeArray(elementAlignment: Int, block: DBusWriter.() -> Unit) {
        val inner = DBusWriter()
        inner.block()
        val elementBytes = inner.toByteArray()
        writeUInt32(elementBytes.size)
        align(elementAlignment)
        out.write(elementBytes)
    }

    fun writeRawBytes(bytes: ByteArray) {
        out.write(bytes)
    }

    fun toByteArray(): ByteArray = out.toByteArray()
}

internal class DBusReader(
    private val data: ByteArray,
    private val littleEndian: Boolean = true,
) {
    private var pos: Int = 0

    fun align(boundary: Int) {
        if (boundary <= 1) return
        val remainder = pos % boundary
        if (remainder != 0) {
            pos += boundary - remainder
        }
    }

    fun readByte(): Byte {
        ensureRemaining(1)
        return data[pos++]
    }

    fun readInt32(): Int = readUInt32()

    fun readUInt32(): Int {
        align(4)
        ensureRemaining(4)
        val b0 = data[pos++].toInt() and 0xFF
        val b1 = data[pos++].toInt() and 0xFF
        val b2 = data[pos++].toInt() and 0xFF
        val b3 = data[pos++].toInt() and 0xFF
        return if (littleEndian) {
            b0 or (b1 shl 8) or (b2 shl 16) or (b3 shl 24)
        } else {
            (b0 shl 24) or (b1 shl 16) or (b2 shl 8) or b3
        }
    }

    fun readString(): String {
        val length = readUInt32()
        if (length < 0) throw IOException("Negative D-Bus string length: $length")
        ensureRemaining(length + 1)
        val result = String(data, pos, length, StandardCharsets.UTF_8)
        pos += length + 1 // skip NUL terminator
        return result
    }

    fun readSignature(): String {
        val length = readByte().toInt() and 0xFF
        ensureRemaining(length + 1)
        val result = String(data, pos, length, StandardCharsets.US_ASCII)
        pos += length + 1
        return result
    }

    fun hasRemaining(): Boolean = pos < data.size

    private fun ensureRemaining(needed: Int) {
        if (pos + needed > data.size) {
            throw EOFException("Unexpected end of D-Bus payload (pos=$pos, needed=$needed, size=${data.size})")
        }
    }
}

internal fun encodeDBusMessage(message: DBusMessage): ByteArray {
    val headerFields = DBusWriter().apply {
        message.path?.let { writeHeaderField(DBUS_HEADER_FIELD_PATH, "o") { writeObjectPath(it) } }
        message.interfaceName?.let { writeHeaderField(DBUS_HEADER_FIELD_INTERFACE, "s") { writeString(it) } }
        message.member?.let { writeHeaderField(DBUS_HEADER_FIELD_MEMBER, "s") { writeString(it) } }
        message.errorName?.let { writeHeaderField(DBUS_HEADER_FIELD_ERROR_NAME, "s") { writeString(it) } }
        message.replySerial?.let { writeHeaderField(DBUS_HEADER_FIELD_REPLY_SERIAL, "u") { writeUInt32(it) } }
        message.destination?.let { writeHeaderField(DBUS_HEADER_FIELD_DESTINATION, "s") { writeString(it) } }
        message.sender?.let { writeHeaderField(DBUS_HEADER_FIELD_SENDER, "s") { writeString(it) } }
        if (message.signature.isNotEmpty()) {
            writeHeaderField(DBUS_HEADER_FIELD_SIGNATURE, "g") { writeSignature(message.signature) }
        }
    }.toByteArray()

    return DBusWriter().apply {
        writeByte(DBUS_ENDIAN_LITTLE)
        writeByte(message.type)
        writeByte(message.flags)
        writeByte(DBUS_PROTOCOL_VERSION)
        writeUInt32(message.body.size)
        writeUInt32(message.serial)
        writeUInt32(headerFields.size)
        writeRawBytes(headerFields)
        align(DBUS_HEADER_ALIGNMENT)
        writeRawBytes(message.body)
    }.toByteArray()
}

private fun DBusWriter.writeHeaderField(code: Byte, sig: String, valueBlock: DBusWriter.() -> Unit) {
    writeStruct {
        writeByte(code)
        writeVariant(sig, valueBlock)
    }
}

internal fun readDBusMessage(channel: SocketChannel): DBusMessage {
    val fixedHeader = readExact(channel, DBUS_FIXED_HEADER_SIZE)
    val littleEndian = when (fixedHeader[0]) {
        DBUS_ENDIAN_LITTLE -> true
        DBUS_ENDIAN_BIG -> false
        else -> throw IOException("Unsupported D-Bus endian byte: ${fixedHeader[0]}")
    }
    val headerBuf = ByteBuffer.wrap(fixedHeader).order(
        if (littleEndian) ByteOrder.LITTLE_ENDIAN else ByteOrder.BIG_ENDIAN,
    )
    val type = fixedHeader[1]
    val flags = fixedHeader[2]
    val bodyLength = headerBuf.getInt(4)
    val serial = headerBuf.getInt(8)
    val fieldsLength = headerBuf.getInt(12)

    if (bodyLength < 0 || fieldsLength < 0 || bodyLength + fieldsLength > MAX_DBUS_MESSAGE_BYTES) {
        throw IOException("Invalid D-Bus message lengths: body=$bodyLength, fields=$fieldsLength")
    }

    val headerPadding = (DBUS_HEADER_ALIGNMENT - ((DBUS_FIXED_HEADER_SIZE + fieldsLength) % DBUS_HEADER_ALIGNMENT)) %
        DBUS_HEADER_ALIGNMENT
    val fieldsAndPadding = readExact(channel, fieldsLength + headerPadding)
    val fieldsBytes = fieldsAndPadding.copyOf(fieldsLength)
    val body = if (bodyLength > 0) readExact(channel, bodyLength) else ByteArray(0)

    var path: String? = null
    var interfaceName: String? = null
    var member: String? = null
    var errorName: String? = null
    var replySerial: Int? = null
    var destination: String? = null
    var sender: String? = null
    var signature = ""

    val reader = DBusReader(fieldsBytes, littleEndian)
    while (reader.hasRemaining()) {
        reader.align(8)
        if (!reader.hasRemaining()) break
        val fieldCode = reader.readByte()
        val fieldSig = reader.readSignature()
        when (fieldCode) {
            DBUS_HEADER_FIELD_PATH -> path = reader.readString()
            DBUS_HEADER_FIELD_INTERFACE -> interfaceName = reader.readString()
            DBUS_HEADER_FIELD_MEMBER -> member = reader.readString()
            DBUS_HEADER_FIELD_ERROR_NAME -> errorName = reader.readString()
            DBUS_HEADER_FIELD_REPLY_SERIAL -> replySerial = reader.readUInt32()
            DBUS_HEADER_FIELD_DESTINATION -> destination = reader.readString()
            DBUS_HEADER_FIELD_SENDER -> sender = reader.readString()
            DBUS_HEADER_FIELD_SIGNATURE -> signature = reader.readSignature()
            else -> skipSimpleHeaderValue(reader, fieldSig)
        }
    }

    return DBusMessage(
        type = type,
        flags = flags,
        serial = serial,
        path = path,
        interfaceName = interfaceName,
        member = member,
        errorName = errorName,
        replySerial = replySerial,
        destination = destination,
        sender = sender,
        signature = signature,
        body = body,
        littleEndian = littleEndian,
    )
}

private fun skipSimpleHeaderValue(reader: DBusReader, sig: String) {
    when (sig) {
        "u", "i", "h", "b" -> reader.readUInt32()
        "s", "o" -> reader.readString()
        "g" -> reader.readSignature()
        "y" -> reader.readByte()
        else -> throw IOException("Unsupported unknown D-Bus header variant signature: $sig")
    }
}

internal fun resolveSessionBusPath(
    envAddress: String? = System.getenv("DBUS_SESSION_BUS_ADDRESS"),
    xdgRuntimeDir: String? = System.getenv("XDG_RUNTIME_DIR"),
): Path? {
    if (!envAddress.isNullOrBlank()) {
        for (entry in envAddress.split(';')) {
            val trimmed = entry.trim()
            if (!trimmed.startsWith("unix:")) continue
            val params = trimmed.removePrefix("unix:").split(',')
            for (param in params) {
                if (param.startsWith("path=")) {
                    val decoded = percentDecode(param.removePrefix("path="))
                    if (decoded.isNotEmpty()) return Path.of(decoded)
                }
            }
        }
    }
    if (!xdgRuntimeDir.isNullOrBlank()) {
        val candidate = Path.of(xdgRuntimeDir, "bus")
        if (Files.exists(candidate)) return candidate
    }
    return null
}

private fun percentDecode(raw: String): String {
    if ('%' !in raw) return raw
    val bytes = ByteArrayOutputStream(raw.length)
    var i = 0
    while (i < raw.length) {
        if (raw[i] == '%' && i + 2 < raw.length) {
            val value = raw.substring(i + 1, i + 3).toIntOrNull(16)
            if (value != null) {
                bytes.write(value)
                i += 3
                continue
            }
        }
        bytes.write(raw[i].code)
        i++
    }
    return bytes.toString(StandardCharsets.UTF_8)
}

internal fun openAuthenticatedSessionBus(): SocketChannel? {
    val socketPath = resolveSessionBusPath() ?: return null
    val channel = SocketChannel.open(UnixDomainSocketAddress.of(socketPath))
    try {
        val uid = resolveCurrentUid()
        val uidHex = uid.toByteArray(StandardCharsets.US_ASCII)
            .joinToString("") { "%02x".format(it.toInt() and 0xFF) }
        writeAll(channel, byteArrayOf(0) + "AUTH EXTERNAL $uidHex\r\n".toByteArray(StandardCharsets.US_ASCII))
        val reply = readAsciiLine(channel)
        if (!reply.startsWith("OK ")) {
            throw IOException("D-Bus SASL EXTERNAL auth rejected: $reply")
        }
        writeAll(channel, "BEGIN\r\n".toByteArray(StandardCharsets.US_ASCII))
        return channel
    } catch (exception: Exception) {
        runCatching { channel.close() }
        throw exception
    }
}

private fun resolveCurrentUid(): String {
    val fromProc = runCatching {
        Files.getAttribute(Path.of("/proc/self"), "unix:uid")?.toString()
    }.getOrNull()
    return fromProc ?: "1000"
}

internal fun writeAll(channel: SocketChannel, bytes: ByteArray) {
    val buffer = ByteBuffer.wrap(bytes)
    while (buffer.hasRemaining()) {
        val written = channel.write(buffer)
        if (written < 0) throw EOFException("D-Bus socket closed during write")
    }
}

private fun readExact(channel: SocketChannel, count: Int): ByteArray {
    val bytes = ByteArray(count)
    val buffer = ByteBuffer.wrap(bytes)
    while (buffer.hasRemaining()) {
        val read = channel.read(buffer)
        if (read < 0) throw EOFException("D-Bus socket closed")
    }
    return bytes
}

private fun readAsciiLine(channel: SocketChannel): String {
    val out = ByteArrayOutputStream()
    val oneByte = ByteBuffer.allocate(1)
    while (true) {
        oneByte.clear()
        val read = channel.read(oneByte)
        if (read < 0) throw EOFException("D-Bus socket closed during SASL handshake")
        val b = oneByte.get(0).toInt() and 0xFF
        if (b == '\n'.code) break
        if (b != '\r'.code) out.write(b)
    }
    return out.toString(StandardCharsets.US_ASCII)
}
