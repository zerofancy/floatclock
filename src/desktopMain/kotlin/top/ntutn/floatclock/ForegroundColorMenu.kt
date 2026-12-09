package top.ntutn.floatclock

import top.ntutn.floatclock.storage.ThemeModel
import java.awt.BasicStroke
import java.awt.Color
import java.awt.Component
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.RenderingHints
import java.awt.geom.RoundRectangle2D
import javax.swing.ButtonGroup
import javax.swing.Icon
import javax.swing.JMenu
import javax.swing.JMenuItem
import javax.swing.JRadioButtonMenuItem

/** Owned by the UI/EDT thread, just like ClockSettings. All windows share this menu. */
internal class ForegroundColorMenu(
    private val palette: ForegroundPalette,
    private val settings: ClockSettings,
) {
    val menu = JMenu("前景色").apply { isEnabled = false }
    private val randomItem = JMenuItem("随机").apply { addActionListener { applyRandomColor() } }
    private val items = mutableListOf<JRadioButtonMenuItem>()
    private var selection: ForegroundSelection? = null

    fun refresh() {
        menu.isEnabled = settings.ready
        if (!settings.ready) return
        val rgb = settings.model.foregroundRgb()
        val current = selection
        selection = if (current == null) palette.initialSelection(rgb)
        else current.select(palette.resolve(rgb))
        if (current == null) {
            val group = ButtonGroup()
            selection!!.colors.indices.forEach { index ->
                val item = JRadioButtonMenuItem().apply {
                    addActionListener { applyColor(selection!!.colors[index].rgb) }
                }
                items.add(item)
                group.add(item)
                menu.add(item)
            }
            menu.addSeparator()
            menu.add(randomItem)
        }
        val updated = selection!!
        items.forEachIndexed { index, item ->
            val color = updated.colors[index]
            item.text = color.name
            item.toolTipText = color.hex
            if ((item.icon as? ColorSwatchIcon)?.rgb != color.rgb) {
                val swatchIcon = ColorSwatchIcon(color.rgb)
                item.icon = swatchIcon
                item.disabledIcon = swatchIcon
            }
            item.isSelected = index == updated.selectedIndex
        }
        randomItem.isEnabled = palette.colors.any { it.rgb != rgb }
    }

    fun applyRandomColor() {
        if (!settings.ready) return
        refresh()
        val color = palette.randomColor(settings.model.foregroundRgb()) ?: return
        applyColor(color.rgb)
    }

    private fun applyColor(rgb: Int) {
        if (!settings.ready) return
        if (settings.model.foregroundRgb() != rgb) {
            // Capture a fixed RGB: ClockSettings can replay this transform after a failed save.
            settings.update { it.copy(colorR = rgb shr 16, colorG = (rgb shr 8) and 255, colorB = rgb and 255) }
        }
        refresh()
    }
}

internal class ColorSwatchIcon(
    rgb: Int,
    private val size: Int = DEFAULT_SIZE,
) : Icon {
    val rgb: Int = rgb and 0xFFFFFF

    override fun getIconWidth(): Int = size

    override fun getIconHeight(): Int = size

    override fun paintIcon(c: Component?, g: Graphics, x: Int, y: Int) {
        val g2 = g.create() as Graphics2D
        try {
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            val enabled = c?.isEnabled != false
            val fill = Color(
                (rgb ushr 16) and 0xFF,
                (rgb ushr 8) and 0xFF,
                rgb and 0xFF,
                if (enabled) 255 else DISABLED_ALPHA,
            )
            val rect = RoundRectangle2D.Float(
                x + 0.5f,
                y + 0.5f,
                (size - 1).toFloat(),
                (size - 1).toFloat(),
                CORNER_ARC,
                CORNER_ARC,
            )
            g2.color = fill
            g2.fill(rect)
            g2.color = Color(0, 0, 0, if (enabled) BORDER_ALPHA else DISABLED_BORDER_ALPHA)
            g2.stroke = BasicStroke(1f)
            g2.draw(rect)
        } finally {
            g2.dispose()
        }
    }

    private companion object {
        const val DEFAULT_SIZE = 12
        const val CORNER_ARC = 3.5f
        const val BORDER_ALPHA = 72
        const val DISABLED_ALPHA = 128
        const val DISABLED_BORDER_ALPHA = 36
    }
}

internal fun ThemeModel.foregroundRgb(): Int = (colorR shl 16) or (colorG shl 8) or colorB
