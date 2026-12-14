package dev.reelisle.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import java.io.File
import java.io.StringWriter
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.util.Properties
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/**
 * Persisted UI preferences (density, close-to-tray, tab session).
 *
 * Writes are debounced (density slider / Ctrl+wheel fire continuously)
 * and atomic: content goes to a temp file in the same directory, is
 * fsynced, then moved over the target, so a crash mid-write can never
 * leave a truncated preferences file.
 */
enum class ThemeMode { Dark, Light, System }

object UiPrefs {
    var themeMode by mutableStateOf(ThemeMode.Light)
    var densityDp by mutableFloatStateOf(210f)
    var closeToTray by mutableStateOf(true)
    var sidebarCollapsed by mutableStateOf(false)

    /**
     * Whether the system tray actually works here (set by Main after
     * probing/creating the tray icon). When false, close-to-tray is
     * disabled in Settings and closing the window exits instead of
     * hiding it with no way back.
     */
    var trayAvailable by mutableStateOf(true)
    var trayUnavailableReason by mutableStateOf<String?>(null)

    private var file: File? = null
    private val props = Properties()
    private val lock = Any()
    private val writer = Executors.newSingleThreadScheduledExecutor { runnable ->
        Thread(runnable, "reelisle-prefs").apply { isDaemon = true }
    }
    private var pendingWrite: ScheduledFuture<*>? = null

    fun load(dataDir: Path) {
        synchronized(lock) {
            file = dataDir.resolve("ui-prefs.properties").toFile()
            try {
                file?.takeIf { it.isFile }?.inputStream()?.use { props.load(it) }
            } catch (e: Exception) { /* defaults */ }
            densityDp = props.getProperty("densityDp")?.toFloatOrNull()?.coerceIn(120f, 360f) ?: 210f
            closeToTray = props.getProperty("closeToTray")?.toBooleanStrictOrNull() ?: true
            sidebarCollapsed = props.getProperty("sidebarCollapsed")?.toBooleanStrictOrNull() ?: false
            themeMode = props.getProperty("themeMode")?.let { runCatching { ThemeMode.valueOf(it) }.getOrNull() } ?: ThemeMode.Light
        }
    }

    fun get(key: String): String? = synchronized(lock) { props.getProperty(key) }

    fun put(key: String, value: String) {
        synchronized(lock) { props.setProperty(key, value) }
        scheduleSave()
    }

    fun updateDensity(value: Float) {
        densityDp = value.coerceIn(120f, 360f)
        put("densityDp", densityDp.toString())
    }

    fun updateThemeMode(value: ThemeMode) {
        themeMode = value
        put("themeMode", value.name)
    }

    fun updateSidebarCollapsed(value: Boolean) {
        sidebarCollapsed = value
        put("sidebarCollapsed", value.toString())
    }

    fun updateCloseToTray(value: Boolean) {
        closeToTray = value
        put("closeToTray", value.toString())
    }

    /** Saved window bounds "x,y,w,h" or null on first run. */
    fun windowBounds(): IntArray? =
        get("windowBounds")?.split(",")?.mapNotNull { it.trim().toIntOrNull() }
            ?.takeIf { it.size == 4 }?.toIntArray()

    fun saveWindowBounds(x: Int, y: Int, w: Int, h: Int) {
        if (w >= 960 && h >= 620) put("windowBounds", "$x,$y,$w,$h")
    }

    /** Effective behaviour: close-to-tray only when a tray really exists. */
    val effectiveCloseToTray: Boolean get() = closeToTray && trayAvailable

    private fun scheduleSave() {
        synchronized(lock) {
            pendingWrite?.cancel(false)
            pendingWrite = writer.schedule({ saveNow() }, DEBOUNCE_MS, TimeUnit.MILLISECONDS)
        }
    }

    /** Flush any pending debounced write immediately (e.g. before exit). */
    fun flush() {
        synchronized(lock) {
            pendingWrite?.cancel(false)
            pendingWrite = null
        }
        saveNow()
    }

    private fun saveNow() {
        val target: File
        val content: String
        synchronized(lock) {
            target = file ?: return
            val out = StringWriter()
            try {
                props.store(out, "ReelIsle UI preferences")
            } catch (e: Exception) {
                return
            }
            content = out.toString()
        }
        try {
            target.parentFile?.mkdirs()
            val tmp = File(target.parentFile, target.name + ".tmp")
            tmp.outputStream().use { stream ->
                stream.write(content.toByteArray(Charsets.ISO_8859_1))
                stream.flush()
                try {
                    stream.fd.sync()
                } catch (e: Exception) { /* fsync best-effort */ }
            }
            try {
                Files.move(
                    tmp.toPath(), target.toPath(),
                    StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING,
                )
            } catch (e: AtomicMoveNotSupportedException) {
                Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
        } catch (e: Exception) { /* non-fatal */ }
    }

    private const val DEBOUNCE_MS = 400L
}
