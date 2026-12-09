package dev.reelisle.core

import java.nio.file.FileSystems
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardWatchEventKinds.ENTRY_CREATE
import java.nio.file.StandardWatchEventKinds.ENTRY_DELETE
import java.nio.file.StandardWatchEventKinds.ENTRY_MODIFY
import java.nio.file.StandardWatchEventKinds.OVERFLOW
import java.nio.file.WatchKey
import java.nio.file.WatchService
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * Recursive directory watcher (spec 6.2).
 *
 * WatchService is not recursive, so every subdirectory is registered
 * individually (symbolic links are not followed). Events are debounced:
 * after [debounceMs] of quiet, [onRootsChanged] fires once with the set of
 * affected root ids, and the caller runs an incremental rescan of those
 * roots. OVERFLOW marks every watched root dirty (full incremental check).
 * Newly created directories are registered on the fly.
 *
 * Note: the app's own move/rename/trash operations also produce events;
 * the resulting rescan is idempotent, so no echo suppression is needed.
 */
class DirectoryWatcher(
    private val debounceMs: Long = 800,
    private val onRootsChanged: (Set<Long>) -> Unit,
) : AutoCloseable {

    private val watchService: WatchService = FileSystems.getDefault().newWatchService()
    private val keyToDir = ConcurrentHashMap<WatchKey, Path>()
    private val roots = ConcurrentHashMap<Long, Path>()

    @Volatile
    private var running = false
    private var worker: Thread? = null

    fun registerRoot(rootId: Long, rootPath: Path) {
        val normalized = rootPath.toAbsolutePath().normalize()
        roots[rootId] = normalized
        if (Files.isDirectory(normalized)) registerTree(normalized)
    }

    fun unregisterRoot(rootId: Long) {
        roots.remove(rootId)
        // Existing WatchKeys for its directories become harmless: events map
        // to no root and are ignored. Keys are dropped when invalidated.
    }

    @Synchronized
    fun start() {
        if (running) return
        running = true
        worker = thread(name = "reelisle-watcher", isDaemon = true) { loop() }
    }

    @Synchronized
    override fun close() {
        if (!running && worker == null) return
        running = false
        try {
            watchService.close()
        } catch (e: Exception) {
            // already closed
        }
        worker?.interrupt()
        worker = null
    }

    private fun registerTree(dir: Path) {
        try {
            val stream = Files.walk(dir)
            try {
                stream.filter { Files.isDirectory(it) && !Files.isSymbolicLink(it) }
                    .forEach { registerDir(it) }
            } finally {
                stream.close()
            }
        } catch (e: Exception) {
            // Root went offline mid-registration; rescan will report status.
        }
    }

    private fun registerDir(dir: Path) {
        try {
            val key = dir.register(watchService, ENTRY_CREATE, ENTRY_MODIFY, ENTRY_DELETE)
            keyToDir[key] = dir
        } catch (e: Exception) {
            // Directory vanished or watch service closed.
        }
    }

    private fun rootIdFor(dir: Path): Long? =
        roots.entries
            .filter { dir.startsWith(it.value) }
            .maxByOrNull { it.value.nameCount }
            ?.key

    private fun loop() {
        val dirty = HashSet<Long>()
        var lastEventAt = 0L
        while (running) {
            val key: WatchKey? = try {
                watchService.poll(200, TimeUnit.MILLISECONDS)
            } catch (e: Exception) {
                break // watch service closed
            }
            if (key != null) {
                val dir = keyToDir[key]
                for (event in key.pollEvents()) {
                    if (event.kind() == OVERFLOW) {
                        dirty.addAll(roots.keys)
                        continue
                    }
                    if (dir == null) continue
                    rootIdFor(dir)?.let { dirty.add(it) }
                    // Register newly created subdirectories recursively.
                    if (event.kind() == ENTRY_CREATE) {
                        val created = dir.resolve(event.context() as? Path ?: continue)
                        if (Files.isDirectory(created) && !Files.isSymbolicLink(created)) {
                            registerTree(created)
                        }
                    }
                }
                if (!key.reset()) {
                    keyToDir.remove(key)
                }
                lastEventAt = System.currentTimeMillis()
            }
            if (dirty.isNotEmpty() && System.currentTimeMillis() - lastEventAt >= debounceMs) {
                val toReport = HashSet(dirty)
                dirty.clear()
                try {
                    onRootsChanged(toReport)
                } catch (e: Exception) {
                    // A failed rescan must not kill the watcher thread.
                }
            }
        }
    }
}
