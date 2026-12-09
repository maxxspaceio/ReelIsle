package dev.reelisle

import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.application
import androidx.compose.ui.window.rememberWindowState
import dev.reelisle.data.createRepository
import dev.reelisle.lan.createLanController
import dev.reelisle.ui.ReelIsleApp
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

    application {
        val windowState = rememberWindowState(width = 1440.dp, height = 900.dp)
        Window(
            onCloseRequest = {
                try { lan.stop() } catch (e: Exception) { /* shutting down */ }
                try { repo.stopWatching() } catch (e: Exception) { /* shutting down */ }
                try { repo.close() } catch (e: Exception) { /* shutting down */ }
                exitApplication()
            },
            title = "映屿 ReelIsle",
            state = windowState,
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
