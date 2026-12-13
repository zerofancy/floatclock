package top.ntutn.floatclock

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.swing.Swing
import kotlinx.coroutines.yield
import top.ntutn.floatclock.storage.ThemeModel
import java.awt.image.BufferedImage
import java.io.IOException
import javax.swing.JCheckBoxMenuItem
import javax.swing.JMenu
import javax.swing.JRadioButtonMenuItem
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class ForegroundPaletteTest {
    private val palette = ForegroundPalette((1..20).map { ForegroundColor("色$it", it) })

    @Test
    fun bundledCatalogUsesHexEvenWhenRgbDisagrees() {
        val loaded = ForegroundPalette.load()
        assertEquals(526, loaded.colors.size)
        assertEquals(526, loaded.colors.map { it.rgb }.toSet().size)
        assertEquals("杏仁黄", loaded.resolve(0xf7e8aa).name)
        assertEquals("深海绿", loaded.resolve(0x1a3b32).name)
    }

    @Test
    fun invalidEntriesAndDuplicateRgbAreDiscarded() {
        val parsed = ForegroundPalette.parse("""[
            {"name":"first","hex":"#abcdef","RGB":[0,0,0]},
            {"name":"duplicate","hex":"#ABCDEF"},
            {"name":"","hex":"#112233"},
            {"name":"bad","hex":"red"}, null, {}
        ]""")
        assertEquals(listOf(ForegroundColor("first", 0xabcdef)), parsed.colors)
        assertTrue(ForegroundPalette.loadResource { "broken" }.colors.isEmpty())
        assertTrue(ForegroundPalette.loadResource { throw IOException("missing") }.colors.isEmpty())
    }

    @Test
    fun startupPreservesKnownAndLegacyColorsWithoutDuplicates() {
        for (rgb in listOf(5, 0xabcdef)) {
            val selection = palette.initialSelection(rgb, Random(42))
            assertEquals(7, selection.colors.size)
            assertEquals(7, selection.colors.map { it.rgb }.toSet().size)
            assertEquals(rgb, selection.colors[selection.selectedIndex].rgb)
            assertTrue(selection.colors.drop(1).all { it in palette.colors })
        }
        assertEquals("自定义色 #ABCDEF", palette.resolve(0xabcdef).name)
        assertEquals(7, palette.initialSelection(5, Random(42)).colors.size)
    }

    @Test
    fun selectingExistingColorKeepsSlotsAndExternalColorReplacesSelectedSlot() {
        val initial = palette.initialSelection(1, Random(42))
        val existing = initial.select(initial.colors[3])
        assertEquals(initial.colors, existing.colors)
        assertEquals(3, existing.selectedIndex)
        val external = palette.colors.first { it !in initial.colors }
        val replaced = existing.select(external)
        assertEquals(3, replaced.selectedIndex)
        assertEquals(external, replaced.colors[3])
        assertEquals(initial.colors.filterIndexed { i, _ -> i != 3 }, replaced.colors.filterIndexed { i, _ -> i != 3 })
        assertEquals(7, replaced.colors.map { it.rgb }.toSet().size)
        val rollback = replaced.select(initial.colors[3])
        assertEquals(initial.colors, rollback.colors)
    }

    @Test
    fun randomExcludesCurrentAndDegradesWithoutInventingColors() {
        repeat(100) { seed ->
            val next = palette.randomColor(5, Random(seed))!!
            assertTrue(next in palette.colors)
            assertTrue(next.rgb != 5)
        }
        val empty = ForegroundPalette(emptyList())
        assertEquals(listOf(empty.resolve(5)), empty.initialSelection(5).colors)
        assertNull(empty.randomColor(5))
        val single = ForegroundPalette(listOf(ForegroundColor("only", 5)))
        assertNull(single.randomColor(5))
        assertEquals(2, single.initialSelection(6).colors.size)
        assertEquals(5, single.randomColor(6)!!.rgb)
    }

    @Test
    fun swingMenuWaitsForSettingsAndTracksFailureAndQueuedEdits() = runBlocking(Dispatchers.Swing) {
        var saved = ThemeModel("digital", 0, 0, 1)
        var failWrite = true
        val settings = ClockSettings({ saved }) { edit ->
            if (failWrite) throw IOException("Simulated palette save failure")
            edit(saved).also { saved = it }
        }
        val menu = ForegroundColorMenu(palette, settings)
        menu.refresh()
        menu.applyRandomColor()
        assertFalse(menu.menu.isEnabled)
        assertEquals(0, menu.menu.itemCount)
        val job = launch(start = CoroutineStart.UNDISPATCHED) { settings.run() }
        try {
            menu.refresh()
            val items = (0 until 7).map { menu.menu.getItem(it) as JRadioButtonMenuItem }
            val originalLabels = items.map { it.text }
            menu.refresh()
            assertEquals(originalLabels, items.map { it.text })
            items[3].doClick(0)
            assertTrue(items[3].isSelected)
            yield()
            menu.refresh()
            assertEquals(1, settings.model.foregroundRgb())
            assertTrue(items[0].isSelected)
            assertEquals(1, items.count { it.isSelected })

            // Exercise replacement and stale listener protection through a settings change.
            settings.update { it.copy(colorB = 100) }
            menu.refresh()
            assertEquals("自定义色 #000064", items[0].text)
            failWrite = false
            items[2].doClick(0)
            items[0].doClick(0)
            yield()
            menu.refresh()
            assertEquals(100, saved.foregroundRgb())
            assertEquals(saved, settings.model)
            assertTrue(items[0].isSelected)
            assertEquals(1, items.count { it.isSelected })
            menu.applyRandomColor()
            assertTrue(settings.model.foregroundRgb() in 1..20)
            assertEquals(1, items.count { it.isSelected })
        } finally {
            job.cancelAndJoin()
        }
    }

    @Test
    fun swingMenuItemsDisplayColorSwatchIconsAndUpdateOnReplacement() = runBlocking(Dispatchers.Swing) {
        val loaded = ForegroundPalette.load()
        var saved = ThemeModel("digital", 0x1A, 0x3B, 0x32) // 深海绿
        val settings = ClockSettings({ saved }) { edit -> edit(saved).also { saved = it } }
        val menu = ForegroundColorMenu(loaded, settings)
        val job = launch(start = CoroutineStart.UNDISPATCHED) { settings.run() }
        try {
            menu.refresh()
            val items = (0 until 7).map { menu.menu.getItem(it) as JRadioButtonMenuItem }
            for (item in items) {
                val expectedRgb = item.toolTipText.substring(1).toInt(16)
                val icon = assertNotNull(item.icon as? ColorSwatchIcon)
                assertEquals(expectedRgb, icon.rgb)
                assertSame(icon, item.disabledIcon)
            }
            val randomItem = assertNotNull(menu.menu.getItem(menu.menu.itemCount - 1))
            assertNull(randomItem.icon)

            // Repeated refresh keeps existing swatch icon instances when colors do not change.
            val firstIcon = items[0].icon as ColorSwatchIcon
            menu.refresh()
            assertSame(firstIcon, items[0].icon)

            // Verify icon renders its exact RGB color at the center.
            val image = BufferedImage(firstIcon.iconWidth, firstIcon.iconHeight, BufferedImage.TYPE_INT_ARGB)
            val graphics = image.createGraphics()
            try {
                firstIcon.paintIcon(items[0], graphics, 0, 0)
                assertEquals(0xFF1A3B32.toInt(), image.getRGB(firstIcon.iconWidth / 2, firstIcon.iconHeight / 2))
            } finally {
                graphics.dispose()
            }

            // Replacing the selected slot updates both icon and disabledIcon.
            settings.update { it.copy(colorR = 0xF7, colorG = 0xE8, colorB = 0xAA) }
            yield()
            menu.refresh()
            val selected = items.single { it.isSelected }
            val updatedIcon = assertNotNull(selected.icon as? ColorSwatchIcon)
            assertEquals(0xF7E8AA, updatedIcon.rgb)
            assertSame(updatedIcon, selected.disabledIcon)
        } finally {
            job.cancelAndJoin()
        }
    }

    @Test
    fun backgroundAndOutlineMenuItemsUseSameColorSwatchIcons() = runBlocking(Dispatchers.Swing) {
        val backgroundItems = createBackgroundMenuItems()
        val transparentItem = assertNotNull(backgroundItems["transparent"])
        assertNull(transparentItem.icon)
        assertNull(transparentItem.disabledIcon)

        val expectedSwatches = mapOf("black" to 0x000000, "white" to 0xFFFFFF)
        for ((key, expectedRgb) in expectedSwatches) {
            val bgItem = assertNotNull(backgroundItems[key])
            val bgIcon = assertNotNull(bgItem.icon as? ColorSwatchIcon)
            assertEquals(expectedRgb, bgIcon.rgb)
            assertSame(bgIcon, bgItem.disabledIcon)
        }

        val outlineItems = createOutlineMenuItems()
        for ((key, expectedRgb) in expectedSwatches) {
            val outlineItem = assertNotNull(outlineItems[key])
            val outlineIcon = assertNotNull(outlineItem.icon as? ColorSwatchIcon)
            assertEquals(expectedRgb, outlineIcon.rgb)
            assertSame(outlineIcon, outlineItem.disabledIcon)
        }
    }

    @Test
    fun outlineMenuContainsShowOutlineAndDisablesOnlyColorItemsWhenOff() = runBlocking(Dispatchers.Swing) {
        val outlineMenu = JMenu("描边颜色")
        val showOutlineItem = JCheckBoxMenuItem("显示描边")
        val outlineItems = createOutlineMenuItems()
        var toggledTo: Boolean? = null
        var selectedColor: String? = null

        populateOutlineMenu(
            outlineMenu = outlineMenu,
            showOutlineMenuItem = showOutlineItem,
            outlineMenuItems = outlineItems,
            onToggleOutline = { toggledTo = it },
            onSelectOutlineColor = { selectedColor = it },
        )

        assertEquals(4, outlineMenu.menuComponentCount)
        assertSame(showOutlineItem, outlineMenu.getItem(0))
        assertNull(outlineMenu.getItem(1)) // separator
        assertSame(outlineItems["black"], outlineMenu.getItem(2))
        assertSame(outlineItems["white"], outlineMenu.getItem(3))

        val hiddenAppearance = ThemeModel("digital", 0, 0, 0, showOutline = false, outlineColor = "white").appearance()
        syncOutlineMenuState(outlineMenu, showOutlineItem, outlineItems, hiddenAppearance, ready = false)
        assertFalse(outlineMenu.isEnabled)
        assertFalse(showOutlineItem.isEnabled)
        assertTrue(outlineItems.values.none { it.isEnabled })

        syncOutlineMenuState(outlineMenu, showOutlineItem, outlineItems, hiddenAppearance, ready = true)
        assertTrue(outlineMenu.isEnabled)
        assertTrue(showOutlineItem.isEnabled)
        assertFalse(showOutlineItem.isSelected)
        assertTrue(outlineItems.values.none { it.isEnabled })
        assertTrue(outlineItems.getValue("white").isSelected)
        assertFalse(outlineItems.getValue("black").isSelected)

        showOutlineItem.doClick(0)
        assertEquals(true, toggledTo)

        val visibleAppearance = ThemeModel("digital", 0, 0, 0, showOutline = true, outlineColor = "black").appearance()
        syncOutlineMenuState(outlineMenu, showOutlineItem, outlineItems, visibleAppearance, ready = true)
        assertTrue(outlineMenu.isEnabled)
        assertTrue(showOutlineItem.isEnabled)
        assertTrue(showOutlineItem.isSelected)
        assertTrue(outlineItems.values.all { it.isEnabled })
        assertTrue(outlineItems.getValue("black").isSelected)
        assertFalse(outlineItems.getValue("white").isSelected)

        outlineItems.getValue("white").doClick(0)
        assertEquals("white", selectedColor)
    }
}
