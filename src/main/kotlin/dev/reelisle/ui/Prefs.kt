package dev.reelisle.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import java.io.File
import java.nio.file.Path
import java.util.Properties

/** Persisted UI preferences (density, close-to-tray, tab session) in the data dir. */
object UiPrefs {
    var densityDp by mutableFloatStateOf(210f)
    var closeToTray by mutableStateOf(true)
    private var file: File? = null
    private val props = Properties()

    fun load(dataDir: Path) {
        file = dataDir.resolve("ui-prefs.properties").toFile()
        try {
            file?.takeIf { it.isFile }?.inputStream()?.use { props.load(it) }
        } catch (e: Exception) { /* defaults */ }
        densityDp = props.getProperty("densityDp")?.toFloatOrNull()?.coerceIn(120f, 360f) ?: 210f
        closeToTray = props.getProperty("closeToTray")?.toBooleanStrictOrNull() ?: true
    }

    fun get(key: String): String? = props.getProperty(key)

    fun put(key: String, value: String) {
        props.setProperty(key, value)
        save()
    }

    fun updateDensity(value: Float) {
        densityDp = value.coerceIn(120f, 360f)
        put("densityDp", densityDp.toString())
    }

    fun updateCloseToTray(value: Boolean) {
        closeToTray = value
        put("closeToTray", value.toString())
    }

    private fun save() {
        try {
            file?.parentFile?.mkdirs()
            file?.outputStream()?.use { props.store(it, "ReelIsle UI preferences") }
        } catch (e: Exception) { /* non-fatal */ }
    }
}
