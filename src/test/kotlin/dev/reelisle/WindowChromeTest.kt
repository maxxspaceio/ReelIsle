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
