package dev.okarin.azurose.ui.theme

import android.content.Context
import android.content.res.Configuration
import androidx.core.content.edit

/**
 * Cached copy of the Material 3 `ColorScheme` preference (`system`, `dark`, `light`) read before
 * Rust settings finish loading, so cold start renders the right polarity on frame 1.
 * The Rust `native-settings.json` file remains the source of truth.
 */
object ThemePrefs {
    private const val FILE = "theme"
    private const val SCHEME = "scheme"

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    fun read(context: Context): String =
        prefs(context).getString(SCHEME, null) ?: ColorSchemes.SYSTEM

    fun write(context: Context, colorScheme: String) {
        if (read(context) == colorScheme) return
        prefs(context).edit { putString(SCHEME, colorScheme) }
    }

    /** Whether [colorScheme] resolves to dark mode under [config]. */
    fun isDark(colorScheme: String, config: Configuration): Boolean = when (colorScheme) {
        ColorSchemes.DARK -> true
        ColorSchemes.LIGHT -> false
        else -> config.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES
    }
}
