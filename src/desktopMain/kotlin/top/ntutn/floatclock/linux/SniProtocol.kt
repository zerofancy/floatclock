package top.ntutn.floatclock.linux

import java.awt.image.BufferedImage

internal const val SNI_WATCHER_SERVICE = "org.kde.StatusNotifierWatcher"
internal const val SNI_WATCHER_PATH = "/StatusNotifierWatcher"
internal const val SNI_WATCHER_IFACE = "org.kde.StatusNotifierWatcher"
internal const val SNI_ITEM_PATH = "/StatusNotifierItem"
internal const val SNI_ITEM_IFACE = "org.kde.StatusNotifierItem"

internal val SNI_PIXMAP_SIZES = listOf(24, 32, 48, 64)

internal val SNI_PROPERTY_NAMES = listOf(
    "Category",
    "Id",
    "Title",
    "Status",
    "WindowId",
    "IconName",
    "IconPixmap",
    "OverlayIconName",
    "OverlayIconPixmap",
    "AttentionIconName",
    "AttentionIconPixmap",
    "IconThemePath",
    "ToolTip",
    "ItemIsMenu",
)

internal const val ROOT_INTROSPECTION_XML = """<!DOCTYPE node PUBLIC "-//freedesktop//DTD D-BUS Object Introspection 1.0//EN"
"http://www.freedesktop.org/standards/dbus/1.0/introspect.dtd">
<node>
  <node name="StatusNotifierItem"/>
</node>
"""

internal const val SNI_INTROSPECTION_XML = """<!DOCTYPE node PUBLIC "-//freedesktop//DTD D-BUS Object Introspection 1.0//EN"
"http://www.freedesktop.org/standards/dbus/1.0/introspect.dtd">
<node>
  <interface name="org.kde.StatusNotifierItem">
    <method name="ContextMenu">
      <arg name="x" type="i" direction="in"/>
      <arg name="y" type="i" direction="in"/>
    </method>
    <method name="Activate">
      <arg name="x" type="i" direction="in"/>
      <arg name="y" type="i" direction="in"/>
    </method>
    <method name="SecondaryActivate">
      <arg name="x" type="i" direction="in"/>
      <arg name="y" type="i" direction="in"/>
    </method>
    <method name="Scroll">
      <arg name="delta" type="i" direction="in"/>
      <arg name="orientation" type="s" direction="in"/>
    </method>
    <property name="Category" type="s" access="read"/>
    <property name="Id" type="s" access="read"/>
    <property name="Title" type="s" access="read"/>
    <property name="Status" type="s" access="read"/>
    <property name="WindowId" type="u" access="read"/>
    <property name="IconName" type="s" access="read"/>
    <property name="IconPixmap" type="a(iiay)" access="read"/>
    <property name="OverlayIconName" type="s" access="read"/>
    <property name="OverlayIconPixmap" type="a(iiay)" access="read"/>
    <property name="AttentionIconName" type="s" access="read"/>
    <property name="AttentionIconPixmap" type="a(iiay)" access="read"/>
    <property name="IconThemePath" type="s" access="read"/>
    <property name="ToolTip" type="(sa(iiay)ss)" access="read"/>
    <property name="ItemIsMenu" type="b" access="read"/>
  </interface>
  <interface name="org.freedesktop.DBus.Properties">
    <method name="Get">
      <arg name="interface_name" type="s" direction="in"/>
      <arg name="property_name" type="s" direction="in"/>
      <arg name="value" type="v" direction="out"/>
    </method>
    <method name="GetAll">
      <arg name="interface_name" type="s" direction="in"/>
      <arg name="properties" type="a{sv}" direction="out"/>
    </method>
  </interface>
  <interface name="org.freedesktop.DBus.Introspectable">
    <method name="Introspect">
      <arg name="xml_data" type="s" direction="out"/>
    </method>
  </interface>
  <interface name="org.freedesktop.DBus.Peer">
    <method name="Ping"/>
  </interface>
</node>
"""

internal data class SniPixmap(
    val width: Int,
    val height: Int,
    val argbNetworkBytes: ByteArray,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is SniPixmap) return false
        return width == other.width &&
            height == other.height &&
            argbNetworkBytes.contentEquals(other.argbNetworkBytes)
    }

    override fun hashCode(): Int {
        var result = width
        result = 31 * result + height
        result = 31 * result + argbNetworkBytes.contentHashCode()
        return result
    }
}

internal fun DBusWriter.writePixmapArray(pixmaps: List<SniPixmap>) {
    writeArray(elementAlignment = 8) {
        for (pixmap in pixmaps) {
            writeStruct {
                writeInt32(pixmap.width)
                writeInt32(pixmap.height)
                writeByteArray(pixmap.argbNetworkBytes)
            }
        }
    }
}

internal fun bufferedImageToSniPixmap(image: BufferedImage): SniPixmap {
    val width = image.width
    val height = image.height
    val pixels = IntArray(width * height)
    image.getRGB(0, 0, width, height, pixels, 0, width)
    val bytes = ByteArray(pixels.size * 4)
    var offset = 0
    for (argb in pixels) {
        bytes[offset++] = ((argb ushr 24) and 0xFF).toByte()
        bytes[offset++] = ((argb ushr 16) and 0xFF).toByte()
        bytes[offset++] = ((argb ushr 8) and 0xFF).toByte()
        bytes[offset++] = (argb and 0xFF).toByte()
    }
    return SniPixmap(width, height, bytes)
}
