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
    /** Directories with a live WatchKey (for offline-root retry, #5). */
    private val registeredDirs = ConcurrentHashMap.newKeySet<Path>()

    @Volatile
    private var running = false
    private var worker: Thread? = null

    fun registerRoot(rootId: Long, rootPath: Path) {
        val normalized = rootPath.toAbsolutePath().normalize()
        roots[rootId] = normalized
        if (Files.isDirectory(normalized)) registerTree(normalized)
    }

    fun unregisterRoot(rootId: Long) {
        val removed = roots.remove(rootId)
        if (removed != null) registeredDirs.removeIf { it.startsWith(removed) }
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
            registeredDirs.add(dir)
        } catch (e: Exception) {
            // Directory vanished or watch service closed.
        }
    }

    /**
     * Periodically retry roots that were offline (or whose watch keys
     * died) when first registered: once the volume reappears, register
     * its tree and mark it dirty so the caller rescans (audit #5).
     * Returns root ids that just came back online.
     */
    private fun retryOfflineRoots(): Set<Long> {
        val back = HashSet<Long>()
        for ((id, path) in roots) {
            if (Files.isDirectory(path)) {
                if (path !in registeredDirs) {
                    registerTree(path)
                    if (path in registeredDirs) back.add(id)
                }
            } else if (path in registeredDirs) {
                // Volume vanished: forget registrations so its return is
                // detected (stale WatchKeys are ignored via rootIdFor).
                registeredDirs.removeIf { it.startsWith(path) }
            }
        }
        return back
    }

    private fun rootIdFor(dir: Path): Long? =
        roots.entries
            .filter { dir.startsWith(it.value) }
            .maxByOrNull { it.value.nameCount }
            ?.key

    private fun loop() {
        val dirty = HashSet<Long>()
        var lastEventAt = 0L
        var lastRetryAt = 0L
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
                    keyToDir.remove(key)?.let { registeredDirs.remove(it) }
                }
                lastEventAt = System.currentTimeMillis()
            }
            val nowMs = System.currentTimeMillis()
            if (nowMs - lastRetryAt >= RETRY_INTERVAL_MS) {
                lastRetryAt = nowMs
                val back = try { retryOfflineRoots() } catch (e: Exception) { emptySet() }
                if (back.isNotEmpty()) {
                    dirty.addAll(back)
                    lastEventAt = nowMs
                }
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

    companion object {
        /** How often offline roots are retried for (re)registration. */
        const val RETRY_INTERVAL_MS = 5_000L
    }
}
