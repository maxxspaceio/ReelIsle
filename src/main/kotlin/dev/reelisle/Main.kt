package dev.reelisle

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Canvas
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Paint
import androidx.compose.ui.graphics.Path as UiPath
import androidx.compose.ui.graphics.painter.BitmapPainter
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Tray
import androidx.compose.ui.window.isTraySupported
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.application
import androidx.compose.ui.window.rememberTrayState
import androidx.compose.ui.window.rememberWindowState
import dev.reelisle.data.createRepository
import dev.reelisle.lan.createLanController
import dev.reelisle.ui.ReelIsleApp
import dev.reelisle.ui.UiPrefs
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import kotlin.concurrent.thread

/**
 * ReelIsle desktop entry point.
 *
 * Args:
 *   --data-dir=<path>    index/cache directory (default ~/.reelisle)
 *   --add-root=<path>    add + scan a folder on startup (repeatable)
 *   --seed-demo[=<path>] same as --add-root; bare flag falls back to ~/Pictures
 */
fun main(args: Array<String>) {
    val options = parseArgs(args)
    val dataDir = options.dataDir
    Files.createDirectories(dataDir)

    val repo = createRepository(dataDir)
    val lan = createLanController(repo)

    if (options.seedRoots.isNotEmpty()) {
        thread(name = "reelisle-seed", isDaemon = true) {
            try {
                val existing = repo.roots().map { File(it.absPath).canonicalPath }.toSet()
                for (path in options.seedRoots) {
                    val dir = path.toFile()
                    if (!dir.isDirectory) continue
                    val root = if (dir.canonicalPath in existing) {
                        repo.roots().first { File(it.absPath).canonicalPath == dir.canonicalPath }
                    } else {
                        repo.addRoot(path)
                    }
                    repo.scanRoot(root.id)
                }
            } catch (e: Exception) {
                System.err.println("ReelIsle seed scan failed: ${e.message}")
            }
        }
    }
    try {
        repo.startWatching()
    } catch (e: Exception) {
        System.err.println("ReelIsle file watching unavailable: ${e.message}")
    }

    UiPrefs.load(dataDir)
    application {
        val windowState = rememberWindowState(width = 1440.dp, height = 900.dp)
        var windowVisible by remember { mutableStateOf(true) }
        val trayState = rememberTrayState()
        val trayIcon = remember { BitmapPainter(makeTrayIconBitmap()) }

        fun exitApp() {
            try { lan.stop() } catch (e: Exception) { /* shutting down */ }
            try { repo.stopWatching() } catch (e: Exception) { /* shutting down */ }
            try { repo.close() } catch (e: Exception) { /* shutting down */ }
            exitApplication()
        }

        // System tray: closing the window hides it here while the LAN service keeps running.
        // On platforms without a tray, Compose logs to stderr and the window close falls back to exit
        // only when close-to-tray is disabled in Settings.
        if (isTraySupported) Tray(
            state = trayState,
            icon = trayIcon,
            tooltip = "映屿 ReelIsle",
            onAction = { windowVisible = true },
            menu = {
                Item("打开主窗口", onClick = { windowVisible = true })
                Item("退出", onClick = { exitApp() })
            },
        )

        Window(
            onCloseRequest = {
                if (UiPrefs.closeToTray && isTraySupported) {
                    windowVisible = false
                    if (!lan.running) {
                        thread(name = "reelisle-lan-tray", isDaemon = true) {
                            try { lan.start() } catch (e: Exception) { /* surfaced in UI on reopen */ }
                        }
                    }
                } else {
                    exitApp()
                }
            },
            title = "映屿 ReelIsle",
            state = windowState,
            visible = windowVisible,
        ) {
            ReelIsleApp(repo, lan)
        }
    }
}

private data class Options(val dataDir: Path, val seedRoots: List<Path>)

private fun parseArgs(args: Array<String>): Options {
    var dataDir: Path? = null
    val roots = mutableListOf<Path>()
    var bareSeedDemo = false
    for (arg in args) {
        when {
            arg.startsWith("--data-dir=") -> dataDir = Path.of(arg.removePrefix("--data-dir="))
            arg.startsWith("--add-root=") -> roots.add(Path.of(arg.removePrefix("--add-root=")))
            arg.startsWith("--seed-demo=") -> roots.add(Path.of(arg.removePrefix("--seed-demo=")))
            arg == "--seed-demo" -> bareSeedDemo = true
        }
    }
    if (bareSeedDemo && roots.isEmpty()) {
        val pictures = File(System.getProperty("user.home"), "Pictures")
        if (pictures.isDirectory) roots.add(pictures.toPath())
    }
    val dir = dataDir ?: Path.of(System.getProperty("user.home"), ".reelisle")
    return Options(dir.toAbsolutePath().normalize(), roots)
}


/** Simple generated tray icon: brand rounded square with a white island peak. */
private fun makeTrayIconBitmap(): ImageBitmap {
    val size = 64
    val bitmap = ImageBitmap(size, size)
    val canvas = Canvas(bitmap)
    val bg = Paint().apply { color = Color(0xFF0E7C86); isAntiAlias = true }
    canvas.drawRoundRect(0f, 0f, size.toFloat(), size.toFloat(), 14f, 14f, bg)
    val fg = Paint().apply { color = Color.White; isAntiAlias = true }
    val peak = UiPath().apply {
        moveTo(14f, 46f)
        lineTo(28f, 22f)
        lineTo(38f, 36f)
        lineTo(44f, 28f)
        lineTo(52f, 46f)
        close()
    }
    canvas.drawPath(peak, fg)
    canvas.drawCircle(Offset(45f, 18f), 5f, fg)
    return bitmap
}
