package dev.reelisle

import dev.reelisle.core.AppVersion
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.UUID

/**
 * Packaging identity guards: the in-app version must be a valid MSI
 * version (major/minor <= 255, patch <= 65535) and the Windows upgrade
 * UUID must stay the fixed value installers were shipped with - changing
 * it would break in-place upgrades for every installed copy.
 */
class AppVersionTest {

    @Test
    fun `version is numeric and within MSI field limits`() {
        val parts = AppVersion.VERSION.split(".")
        assertEquals(3, parts.size, "version must be major.minor.patch: ${AppVersion.VERSION}")
        val numbers = parts.map { it.toInt() }
        assertTrue(numbers[0] in 0..255, "major out of MSI range: ${AppVersion.VERSION}")
        assertTrue(numbers[1] in 0..255, "minor out of MSI range: ${AppVersion.VERSION}")
        assertTrue(numbers[2] in 0..65535, "patch out of MSI range: ${AppVersion.VERSION}")
    }

    @Test
    fun `windows upgrade uuid is the fixed shipped value`() {
        // Parses as a UUID and matches build.gradle.kts windowsUpgradeUuid.
        assertEquals(
            UUID.fromString("4d3b52eb-df90-4673-a50c-90d5e48385d2"),
            UUID.fromString(AppVersion.WINDOWS_UPGRADE_UUID),
        )
    }
}
