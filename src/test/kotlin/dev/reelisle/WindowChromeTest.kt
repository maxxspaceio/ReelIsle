package dev.reelisle

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import java.awt.Insets
import java.awt.Rectangle

/** Work-area maximisation geometry (taskbar must stay uncovered). */
class WindowChromeTest {

    @Test
    fun `work area subtracts taskbar inset at bottom`() {
        // 1920x1080 screen, 48px taskbar at the bottom.
        val work = workArea(Rectangle(0, 0, 1920, 1080), Insets(0, 0, 48, 0))
        assertEquals(Rectangle(0, 0, 1920, 1032), work)
    }

    @Test
    fun `work area handles taskbar on left and offset second monitor`() {
        val work = workArea(Rectangle(1920, 0, 2560, 1440), Insets(0, 64, 0, 0))
        assertEquals(Rectangle(1984, 0, 2496, 1440), work)
    }

    @Test
    fun `pick screen chooses largest intersection`() {
        val screens = listOf(Rectangle(0, 0, 1920, 1080), Rectangle(1920, 0, 1920, 1080))
        // Mostly on the second monitor.
        assertEquals(1, pickScreenIndex(Rectangle(1800, 100, 1440, 900), screens))
        assertEquals(0, pickScreenIndex(Rectangle(100, 100, 1440, 900), screens))
        // Off every screen: caller falls back to the primary display.
        assertEquals(-1, pickScreenIndex(Rectangle(9000, 9000, 800, 600), screens))
    }
}

/** Title-bar double-click must not break dragging (non-consuming). */
class TitleBarDoubleClickTest {
    @org.junit.jupiter.api.Test
    fun `second down within window and slop is a double click`() {
        val tracker = dev.reelisle.ui.DoubleClickTracker()
        org.junit.jupiter.api.Assertions.assertFalse(tracker.onDown(1_000, 100f, 20f))
        org.junit.jupiter.api.Assertions.assertTrue(tracker.onDown(1_300, 108f, 24f))
        // Third click starts a fresh pair, does not toggle again.
        org.junit.jupiter.api.Assertions.assertFalse(tracker.onDown(1_500, 100f, 20f))
        org.junit.jupiter.api.Assertions.assertTrue(tracker.onDown(1_700, 100f, 20f))
    }

    @org.junit.jupiter.api.Test
    fun `slow or far second down is not a double click`() {
        val tracker = dev.reelisle.ui.DoubleClickTracker()
        org.junit.jupiter.api.Assertions.assertFalse(tracker.onDown(0, 100f, 20f))
        org.junit.jupiter.api.Assertions.assertFalse(tracker.onDown(900, 100f, 20f))
        org.junit.jupiter.api.Assertions.assertFalse(tracker.onDown(1_000, 300f, 20f))
    }

    @org.junit.jupiter.api.Test
    fun `window border colour differs per theme and is opaque`() {
        val light = dev.reelisle.ui.windowBorderArgb(dark = false)
        val dark = dev.reelisle.ui.windowBorderArgb(dark = true)
        org.junit.jupiter.api.Assertions.assertNotEquals(light, dark)
        org.junit.jupiter.api.Assertions.assertEquals(0xFFL, light ushr 24)
        org.junit.jupiter.api.Assertions.assertEquals(0xFFL, dark ushr 24)
    }
}

/** Tray menu is Swing (AWT native menu rendered Chinese as tofu). */
class TrayPopupMenuTest {
    @org.junit.jupiter.api.Test
    fun `menu items are chinese with explicit font and theme colours`() {
        val font = java.awt.Font("Microsoft YaHei UI", java.awt.Font.PLAIN, 13)
        val light = createTrayPopupMenu(dark = false, font = font, onOpen = {}, onExit = {})
        val items = light.components.filterIsInstance<javax.swing.JMenuItem>()
        org.junit.jupiter.api.Assertions.assertEquals(
            listOf("打开主窗口", "退出"), items.map { it.text },
        )
        org.junit.jupiter.api.Assertions.assertTrue(items.all { it.font == font })
        org.junit.jupiter.api.Assertions.assertEquals(java.awt.Color.WHITE, light.background)
        val dark = createTrayPopupMenu(dark = true, font = font, onOpen = {}, onExit = {})
        org.junit.jupiter.api.Assertions.assertNotEquals(
            light.background, dark.background,
        )
    }
}

/** Tray menu font must pick a CJK family when one is installed. */
class TrayMenuFontTest {
    @org.junit.jupiter.api.Test
    fun `prefers yahei ui then yahei then sans serif`() {
        org.junit.jupiter.api.Assertions.assertEquals(
            "Microsoft YaHei UI",
            trayMenuFontFamily(setOf("Microsoft YaHei", "Microsoft YaHei UI")),
        )
        org.junit.jupiter.api.Assertions.assertEquals(
            "Microsoft YaHei",
            trayMenuFontFamily(setOf("Microsoft YaHei", "Arial")),
        )
        org.junit.jupiter.api.Assertions.assertEquals(
            java.awt.Font.SANS_SERIF,
            trayMenuFontFamily(setOf("Arial")),
        )
    }
}
