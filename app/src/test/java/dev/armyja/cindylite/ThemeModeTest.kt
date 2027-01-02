package dev.armyja.cindylite

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ThemeModeTest {
    @Test fun newInstallDefaultsToFollowingSystem() {
        assertEquals(ThemeMode.SYSTEM, parseThemeMode(null, null))
        assertEquals(ThemeMode.SYSTEM, parseThemeMode("", null))
        assertEquals(ThemeMode.SYSTEM, parseThemeMode("   ", null))
    }

    @Test fun validStoredModeWinsOverLegacySwitch() {
        assertEquals(ThemeMode.LIGHT, parseThemeMode("LIGHT", true))
        assertEquals(ThemeMode.DARK, parseThemeMode("DARK", false))
        assertEquals(ThemeMode.SYSTEM, parseThemeMode("SYSTEM", true))
        assertEquals(ThemeMode.LIGHT, parseThemeMode(" light ", null))
        assertEquals(ThemeMode.DARK, parseThemeMode("dark", null))
    }

    @Test fun legacyBooleanIsPreservedWhenNewModeIsMissingOrInvalid() {
        assertEquals(ThemeMode.DARK, parseThemeMode(null, true))
        assertEquals(ThemeMode.LIGHT, parseThemeMode(null, false))
        assertEquals(ThemeMode.DARK, parseThemeMode("not-a-mode", true))
        assertEquals(ThemeMode.LIGHT, parseThemeMode("", false))
        assertEquals(ThemeMode.SYSTEM, parseThemeMode("not-a-mode", null))
    }

    @Test fun fixedLightAndDarkIgnoreSystemChanges() {
        assertFalse(resolveDarkTheme(ThemeMode.LIGHT, systemDark = false))
        assertFalse(resolveDarkTheme(ThemeMode.LIGHT, systemDark = true))
        assertTrue(resolveDarkTheme(ThemeMode.DARK, systemDark = false))
        assertTrue(resolveDarkTheme(ThemeMode.DARK, systemDark = true))
    }

    @Test fun systemModeFollowsLightAndDarkConfigurationChanges() {
        assertFalse(resolveDarkTheme(ThemeMode.SYSTEM, systemDark = false))
        assertTrue(resolveDarkTheme(ThemeMode.SYSTEM, systemDark = true))
    }
}
