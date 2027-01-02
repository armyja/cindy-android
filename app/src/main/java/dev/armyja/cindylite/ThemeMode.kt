package dev.armyja.cindylite

/** User's theme preference. The effective light/dark state is resolved separately. */
enum class ThemeMode { SYSTEM, LIGHT, DARK }

/**
 * Prefer a valid new value, otherwise migrate the legacy boolean switch.
 * A new install (neither value stored) follows the system by default.
 */
internal fun parseThemeMode(stored: String?, legacyDark: Boolean?): ThemeMode {
    val raw = stored?.trim().orEmpty()
    if (raw.isNotEmpty()) {
        ThemeMode.entries.firstOrNull { it.name.equals(raw, ignoreCase = true) }?.let { return it }
    }
    return when (legacyDark) {
        true -> ThemeMode.DARK
        false -> ThemeMode.LIGHT
        null -> ThemeMode.SYSTEM
    }
}

internal fun resolveDarkTheme(mode: ThemeMode, systemDark: Boolean): Boolean = when (mode) {
    ThemeMode.SYSTEM -> systemDark
    ThemeMode.LIGHT -> false
    ThemeMode.DARK -> true
}
