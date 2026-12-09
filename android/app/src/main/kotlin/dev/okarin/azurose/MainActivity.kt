package dev.okarin.azurose

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.core.graphics.drawable.toDrawable
import dev.okarin.azurose.ui.AzuroseShell
import dev.okarin.azurose.ui.theme.CoverColors
import dev.okarin.azurose.ui.theme.ThemePrefs
import dev.okarin.azurose.ui.theme.resolveTheme

class MainActivity : ComponentActivity() {
    private val library: LibraryViewModel by viewModels()
    private val collections: CollectionsViewModel by viewModels()
    private val stats: StatsViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val colorScheme = ThemePrefs.read(this)
        val dark = ThemePrefs.isDark(colorScheme, resources.configuration)
        val clear = Color.Transparent.toArgb()
        val bars = if (dark) SystemBarStyle.dark(clear) else SystemBarStyle.light(clear, clear)
        enableEdgeToEdge(statusBarStyle = bars, navigationBarStyle = bars)
        val engine = (application as AzuroseApp).engine
        val initialBg = resolveTheme(
            colorScheme = colorScheme,
            systemDark = dark,
            cover = CoverColors(),
        ).chrome.background
        window.setBackgroundDrawable(initialBg.toArgb().toDrawable())
        setContent {
            AzuroseShell(
                engine = engine,
                library = library,
                collections = collections,
                stats = stats,
                onFolderPicked = { uri ->
                    try {
                        // Without a persisted grant the folder is unreadable after the process dies.
                        try {
                            contentResolver.takePersistableUriPermission(
                                uri,
                                Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
                            )
                        } catch (_: SecurityException) {
                            // Some providers only offer read access: scanning and playing still work.
                            contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        }
                        library.addTreeAndRescan(uri.toString())
                    } catch (e: SecurityException) {
                        library.reportError("This folder cannot be remembered: ${e.message}")
                    }
                },
            )
        }
    }
}
