package dev.reelisle.data

import androidx.sqlite.SQLiteConnection
import androidx.sqlite.SQLiteStatement
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import dev.reelisle.core.DirectoryWatcher
import dev.reelisle.core.Hashing
import dev.reelisle.core.ExternalTools
import dev.reelisle.core.MediaProbe
import dev.reelisle.core.MediaTypes
import dev.reelisle.core.ProbeResult
import dev.reelisle.core.Thumbnailer
import dev.reelisle.core.Trash
import dev.reelisle.core.TrashResult
import dev.reelisle.model.Album
import dev.reelisle.model.Asset
import dev.reelisle.model.BackupInfo
import dev.reelisle.model.CacheBucket
import dev.reelisle.model.CacheStats
import dev.reelisle.model.HealthReport
import dev.reelisle.model.StorageBucket
import dev.reelisle.model.StorageStats
import dev.reelisle.model.TagGroup
import dev.reelisle.model.AssetFilter
import dev.reelisle.model.AssetMeta
import dev.reelisle.model.DeviceInfo
import dev.reelisle.model.DupGroup
import dev.reelisle.model.ImportReport
import dev.reelisle.model.LibraryEvent
import dev.reelisle.model.OperationRecord
import dev.reelisle.model.PairResult
import dev.reelisle.model.RootFolder
import dev.reelisle.model.ScanReport
import dev.reelisle.model.SmartFolder
import dev.reelisle.model.SmartRule
import dev.reelisle.model.TagInfo
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * SQLite-backed [LibraryRepository] (spec sections 5, 6, 8, 11).
 *
 * Threading: one connection, every DB access serialized through [lock].
 * Heavy file IO (scan probing, hashing, thumbnail generation) happens
 * outside the lock; only the DB writes are serialized. All interface
 * methods are blocking and must be called off the UI thread.
 *
 * Search: FTS5 table `assets_fts` is created when the bundled SQLite
 * supports it (flag persisted in `schema_meta.fts_available`) and kept in
 * sync; queries combine an FTS MATCH (token search) with LIKE substring
 * matching so Chinese substrings and partial filenames still match.
 * When FTS5 is unavailable the LIKE path alone is used.
 */
class SqliteLibraryRepository(override val dataDir: Path) : LibraryRepository {

    private val lock = ReentrantLock()
    private val scanLock = ReentrantLock()
    private val conn: SQLiteConnection
    private val thumbnailer = Thumbnailer(dataDir)
    private val secureRandom = SecureRandom()
    private var txDepth = 0
    private var ftsAvailable = false

    @Volatile
    private var closed = false
    @Volatile private var scanCancelled = false
    @Volatile private var hashCancelled = false

    @Volatile
    private var watcher: DirectoryWatcher? = null

    // Single-instance guard (audit #27): held for the repository's life.
    private var instanceChannel: java.nio.channels.FileChannel? = null
    private var instanceLock: java.nio.channels.FileLock? = null

    private val _events = MutableSharedFlow<LibraryEvent>(extraBufferCapacity = 256)
    override val events: SharedFlow<LibraryEvent> = _events

    private val _version = MutableStateFlow(0L)
    override val version: StateFlow<Long> = _version

    init {
        Files.createDirectories(dataDir)
        Files.createDirectories(dataDir.resolve("thumbs"))
        Files.createDirectories(dataDir.resolve("previews"))
        // Single instance per dataDir (audit #27): two processes sharing
        // one SQLite file + thumbnail cache corrupt each other's scans.
        val channel = java.nio.channels.FileChannel.open(
            dataDir.resolve("reelisle.lock"),
            java.nio.file.StandardOpenOption.CREATE,
            java.nio.file.StandardOpenOption.WRITE,
        )
        val fileLock = try {
            channel.tryLock()
        } catch (e: java.nio.channels.OverlappingFileLockException) {
            null // same JVM already holds it
        }
        if (fileLock == null) {
            try { channel.close() } catch (e: Exception) {}
            throw IllegalStateException(
                "ReelIsle data directory is already in use by another instance: $dataDir",
            )
        }
        instanceChannel = channel
        instanceLock = fileLock
        ExternalTools.configure(dataDir)
        applyStagedRestoreIfAny(dataDir)
        conn = BundledSQLiteDriver().open(dataDir.resolve("reelisle.db").toString())
        lock.withLock { initSchema() }
    }

    // ------------------------------------------------------------------
    // Schema (spec 5.2)
    // ------------------------------------------------------------------

    private fun initSchema() {
        // Migration framework (optimization loop): read the stored
        // version, back up an existing pre-v2 database before any DDL,
        // then apply idempotent DDL and stamp the new version. The old
        // code reset user_version=1 on every start, hiding upgrades.
        val existingVersion = try {
            queryOne("PRAGMA user_version") { it.getInt(0) } ?: 0
        } catch (e: Exception) { 0 }
        val hasAssetsTable = try {
            (queryOne(
                "SELECT COUNT(*) FROM sqlite_master WHERE type='table' AND name='assets'",
            ) { it.getInt(0) } ?: 0) > 0
        } catch (e: Exception) { false }
        if (hasAssetsTable && existingVersion < SCHEMA_VERSION) {
            runCatching { backupDatabaseFile("pre-migration-v$existingVersion") }
        }
        exec("PRAGMA journal_mode=WAL")
        exec("PRAGMA foreign_keys=ON")
        exec("PRAGMA synchronous=NORMAL")
        exec("PRAGMA busy_timeout=5000")
        val ddl = listOf(
            """CREATE TABLE IF NOT EXISTS schema_meta(
                 key TEXT PRIMARY KEY, value TEXT)""",
            """CREATE TABLE IF NOT EXISTS libraries(
                 id INTEGER PRIMARY KEY, name TEXT NOT NULL,
                 created_at INTEGER NOT NULL, settings_json TEXT)""",
            """CREATE TABLE IF NOT EXISTS roots(
                 id INTEGER PRIMARY KEY, library_id INTEGER NOT NULL REFERENCES libraries(id),
                 abs_path TEXT NOT NULL, display_name TEXT NOT NULL,
                 pinned INTEGER NOT NULL DEFAULT 0, watch_enabled INTEGER NOT NULL DEFAULT 1,
                 status TEXT NOT NULL DEFAULT 'online', last_scan_at INTEGER,
                 volume_serial TEXT, UNIQUE(library_id, abs_path))""",
            """CREATE TABLE IF NOT EXISTS assets(
                 id INTEGER PRIMARY KEY, library_id INTEGER NOT NULL DEFAULT 1,
                 root_id INTEGER NOT NULL REFERENCES roots(id) ON DELETE CASCADE,
                 rel_path TEXT NOT NULL, file_name TEXT NOT NULL, ext TEXT NOT NULL,
                 media_type TEXT NOT NULL, size_bytes INTEGER NOT NULL,
                 mtime_ms INTEGER NOT NULL, ctime_ms INTEGER,
                 width INTEGER, height INTEGER, duration_ms INTEGER,
                 sha256 TEXT, phash TEXT,
                 rating INTEGER NOT NULL DEFAULT 0 CHECK(rating BETWEEN 0 AND 5),
                 favorite INTEGER NOT NULL DEFAULT 0, color_label TEXT,
                 status TEXT NOT NULL DEFAULT 'active',
                 added_at INTEGER NOT NULL, updated_at INTEGER NOT NULL,
                 last_seen_at INTEGER, UNIQUE(root_id, rel_path))""",
            "CREATE INDEX IF NOT EXISTS idx_assets_lib_status ON assets(library_id, status)",
            "CREATE INDEX IF NOT EXISTS idx_assets_mtime ON assets(mtime_ms)",
            "CREATE INDEX IF NOT EXISTS idx_assets_rating ON assets(rating)",
            "CREATE INDEX IF NOT EXISTS idx_assets_favorite ON assets(favorite)",
            "CREATE INDEX IF NOT EXISTS idx_assets_sha256 ON assets(sha256)",
            "CREATE INDEX IF NOT EXISTS idx_assets_phash ON assets(phash)",
            "CREATE INDEX IF NOT EXISTS idx_assets_name ON assets(file_name)",
            """CREATE TABLE IF NOT EXISTS asset_meta(
                 asset_id INTEGER PRIMARY KEY REFERENCES assets(id) ON DELETE CASCADE,
                 taken_at_ms INTEGER, camera_make TEXT, camera_model TEXT, lens TEXT,
                 aperture TEXT, shutter TEXT, iso INTEGER, focal_length TEXT,
                 has_gps INTEGER NOT NULL DEFAULT 0,
                 video_codec TEXT, audio_codec TEXT, fps REAL, bitrate INTEGER,
                 exif_json TEXT)""",
            "CREATE INDEX IF NOT EXISTS idx_meta_taken ON asset_meta(taken_at_ms)",
            // Hierarchical tag names ("旅行/日本") are stored whole in `name`;
            // parent_id is reserved and uniqueness is on the full name.
            """CREATE TABLE IF NOT EXISTS tags(
                 id INTEGER PRIMARY KEY, library_id INTEGER NOT NULL DEFAULT 1,
                 name TEXT NOT NULL, parent_id INTEGER, color TEXT,
                 created_at INTEGER NOT NULL, UNIQUE(library_id, name))""",
            """CREATE TABLE IF NOT EXISTS asset_tags(
                 asset_id INTEGER NOT NULL REFERENCES assets(id) ON DELETE CASCADE,
                 tag_id INTEGER NOT NULL REFERENCES tags(id) ON DELETE CASCADE,
                 created_at INTEGER NOT NULL, PRIMARY KEY(asset_id, tag_id))""",
            "CREATE INDEX IF NOT EXISTS idx_asset_tags_tag ON asset_tags(tag_id)",
            """CREATE TABLE IF NOT EXISTS smart_folders(
                 id INTEGER PRIMARY KEY, library_id INTEGER NOT NULL DEFAULT 1,
                 name TEXT NOT NULL, rule_json TEXT NOT NULL,
                 sort_order INTEGER NOT NULL DEFAULT 0,
                 created_at INTEGER NOT NULL, updated_at INTEGER NOT NULL)""",
            """CREATE TABLE IF NOT EXISTS thumbnails(
                 asset_id INTEGER NOT NULL REFERENCES assets(id) ON DELETE CASCADE,
                 kind TEXT NOT NULL, cache_path TEXT NOT NULL,
                 width INTEGER, height INTEGER, size_bytes INTEGER,
                 generated_at INTEGER NOT NULL, source_mtime_ms INTEGER,
                 PRIMARY KEY(asset_id, kind))""",
            """CREATE TABLE IF NOT EXISTS dup_groups(
                 id INTEGER PRIMARY KEY, library_id INTEGER NOT NULL DEFAULT 1,
                 kind TEXT NOT NULL, group_key TEXT NOT NULL,
                 created_at INTEGER NOT NULL)""",
            """CREATE TABLE IF NOT EXISTS dup_members(
                 group_id INTEGER NOT NULL REFERENCES dup_groups(id) ON DELETE CASCADE,
                 asset_id INTEGER NOT NULL REFERENCES assets(id) ON DELETE CASCADE,
                 distance INTEGER NOT NULL DEFAULT 0,
                 PRIMARY KEY(group_id, asset_id))""",
            """CREATE TABLE IF NOT EXISTS operations(
                 id INTEGER PRIMARY KEY, library_id INTEGER NOT NULL DEFAULT 1,
                 kind TEXT NOT NULL, actor TEXT NOT NULL, summary TEXT NOT NULL,
                 payload_json TEXT, status TEXT NOT NULL DEFAULT 'done',
                 created_at INTEGER NOT NULL, undone_at INTEGER)""",
            """CREATE TABLE IF NOT EXISTS operation_items(
                 operation_id INTEGER NOT NULL REFERENCES operations(id) ON DELETE CASCADE,
                 asset_id INTEGER NOT NULL, before_json TEXT, after_json TEXT,
                 PRIMARY KEY(operation_id, asset_id))""",
            """CREATE TABLE IF NOT EXISTS devices(
                 id INTEGER PRIMARY KEY, name TEXT NOT NULL, token_hash TEXT NOT NULL,
                 can_delete INTEGER NOT NULL DEFAULT 0, paired_at INTEGER NOT NULL,
                 last_seen_at INTEGER, revoked_at INTEGER, user_agent TEXT)""",
            """CREATE TABLE IF NOT EXISTS pairing_codes(
                 id INTEGER PRIMARY KEY, code_hash TEXT NOT NULL,
                 expires_at INTEGER NOT NULL, used_at INTEGER,
                 created_at INTEGER NOT NULL)""",
            """CREATE TABLE IF NOT EXISTS jobs(
                 id INTEGER PRIMARY KEY, kind TEXT NOT NULL, payload_json TEXT,
                 priority INTEGER NOT NULL DEFAULT 0, status TEXT NOT NULL DEFAULT 'queued',
                 progress REAL NOT NULL DEFAULT 0, attempts INTEGER NOT NULL DEFAULT 0,
                 last_error TEXT, created_at INTEGER NOT NULL, updated_at INTEGER NOT NULL)""",
            "CREATE INDEX IF NOT EXISTS idx_jobs_status_priority ON jobs(status, priority)",
            // ---- Optimization loop schema v2 ----
            """CREATE TABLE IF NOT EXISTS albums(
                 id INTEGER PRIMARY KEY, library_id INTEGER NOT NULL DEFAULT 1,
                 name TEXT NOT NULL, description TEXT, cover_asset_id INTEGER,
                 sort_order INTEGER NOT NULL DEFAULT 0,
                 created_at INTEGER NOT NULL, updated_at INTEGER NOT NULL,
                 UNIQUE(library_id, name))""",
            """CREATE TABLE IF NOT EXISTS album_assets(
                 album_id INTEGER NOT NULL REFERENCES albums(id) ON DELETE CASCADE,
                 asset_id INTEGER NOT NULL REFERENCES assets(id) ON DELETE CASCADE,
                 position INTEGER NOT NULL DEFAULT 0, added_at INTEGER NOT NULL,
                 PRIMARY KEY(album_id, asset_id))""",
            "CREATE INDEX IF NOT EXISTS idx_album_assets_asset ON album_assets(asset_id)",
            """CREATE TABLE IF NOT EXISTS tag_groups(
                 id INTEGER PRIMARY KEY, library_id INTEGER NOT NULL DEFAULT 1,
                 name TEXT NOT NULL, color TEXT, sort_order INTEGER NOT NULL DEFAULT 0,
                 created_at INTEGER NOT NULL, UNIQUE(library_id, name))""",
            """CREATE TABLE IF NOT EXISTS tag_group_members(
                 group_id INTEGER NOT NULL REFERENCES tag_groups(id) ON DELETE CASCADE,
                 tag_id INTEGER NOT NULL REFERENCES tags(id) ON DELETE CASCADE,
                 sort_order INTEGER NOT NULL DEFAULT 0,
                 PRIMARY KEY(group_id, tag_id))""",
            """CREATE TABLE IF NOT EXISTS asset_user_meta(
                 asset_id INTEGER PRIMARY KEY REFERENCES assets(id) ON DELETE CASCADE,
                 caption TEXT, taken_at_override_ms INTEGER, updated_at INTEGER NOT NULL)""",
            """CREATE TABLE IF NOT EXISTS dup_ignores(
                 ignore_key TEXT PRIMARY KEY, kind TEXT NOT NULL,
                 created_at INTEGER NOT NULL)""",
            // Query performance indexes (30k library).
            "CREATE INDEX IF NOT EXISTS idx_assets_status_added ON assets(status, added_at DESC, id DESC)",
            "CREATE INDEX IF NOT EXISTS idx_assets_status_media ON assets(status, media_type, added_at DESC)",
            "CREATE INDEX IF NOT EXISTS idx_assets_status_root ON assets(status, root_id, added_at DESC)",
            "CREATE INDEX IF NOT EXISTS idx_assets_status_size ON assets(status, size_bytes DESC)",
            "CREATE INDEX IF NOT EXISTS idx_assets_status_rating ON assets(status, rating, added_at DESC)",
            "CREATE INDEX IF NOT EXISTS idx_assets_status_fav ON assets(status, favorite, rating, added_at DESC)",
            "CREATE INDEX IF NOT EXISTS idx_assets_status_color ON assets(status, color_label, added_at DESC)",
            "CREATE INDEX IF NOT EXISTS idx_assets_status_name ON assets(status, file_name COLLATE NOCASE)",
            "CREATE INDEX IF NOT EXISTS idx_assets_status_mtime ON assets(status, mtime_ms DESC)",
            "CREATE INDEX IF NOT EXISTS idx_assets_ext ON assets(status, ext)",
            "CREATE INDEX IF NOT EXISTS idx_assets_folder ON assets(status, root_id, rel_path, file_name)",
            "CREATE INDEX IF NOT EXISTS idx_assets_status_sha ON assets(status, sha256)",
            "CREATE INDEX IF NOT EXISTS idx_assets_status_phash ON assets(status, phash)",
        )
        tx {
            ddl.forEach { exec(it) }
            exec(
                "INSERT OR IGNORE INTO libraries(id, name, created_at) VALUES(1, 'ReelIsle', ?)",
                System.currentTimeMillis(),
            )
        }
        // Device permission columns (browse/upload) added after first release.
        runCatching {
            val columns = query("PRAGMA table_info(devices)") { it.getText(1) }.toSet()
            if ("can_browse" !in columns) {
                exec("ALTER TABLE devices ADD COLUMN can_browse INTEGER NOT NULL DEFAULT 1")
            }
            if ("can_upload" !in columns) {
                exec("ALTER TABLE devices ADD COLUMN can_upload INTEGER NOT NULL DEFAULT 0")
            }
        }
        // Audit-fix columns (added after first release; idempotent).
        runCatching {
            val assetCols = query("PRAGMA table_info(assets)") { it.getText(1) }.toSet()
            // #10: filesystem identity for incremental scan.
            if ("file_key" !in assetCols) exec("ALTER TABLE assets ADD COLUMN file_key TEXT")
            // #24: hash failure backoff.
            if ("hash_failures" !in assetCols) {
                exec("ALTER TABLE assets ADD COLUMN hash_failures INTEGER NOT NULL DEFAULT 0")
            }
            if ("hash_retry_at" !in assetCols) {
                exec("ALTER TABLE assets ADD COLUMN hash_retry_at INTEGER")
            }
            val itemCols = query("PRAGMA table_info(operation_items)") { it.getText(1) }.toSet()
            // #2/#8: per-item state (pending/done/skipped/failed/undone/conflict).
            if ("item_status" !in itemCols) {
                exec(
                    "ALTER TABLE operation_items ADD COLUMN item_status " +
                        "TEXT NOT NULL DEFAULT 'done'",
                )
            }
        }
        // FTS gains root_name so searching a root folder's name matches
        // its assets (audit #22); recreate legacy tables lacking it.
        runCatching {
            val ftsSql = queryOne(
                "SELECT sql FROM sqlite_master WHERE type='table' AND name='assets_fts'",
            ) { it.textOrNull(0) }
            if (ftsSql != null && (!ftsSql.contains("root_name") || !ftsSql.contains("caption"))) {
                exec("DROP TABLE assets_fts")
            }
        }
        ftsAvailable = try {
            exec(
                """CREATE VIRTUAL TABLE IF NOT EXISTS assets_fts USING fts5(
                     file_name, rel_path, tags, root_name, caption, asset_id UNINDEXED,
                     tokenize='unicode61')""",
            )
            true
        } catch (e: Exception) {
            false
        }
        exec(
            "INSERT INTO schema_meta(key, value) VALUES('fts_available', ?) " +
                "ON CONFLICT(key) DO UPDATE SET value=excluded.value",
            if (ftsAvailable) "1" else "0",
        )
        // Operations left 'pending' by a crash mid-file-operation are
        // interrupted, not done (audit #2); their items stay 'pending'
        // so undo reports them instead of claiming success.
        runCatching {
            exec("UPDATE operations SET status='partial' WHERE status='pending'")
        }
        if (ftsAvailable) {
            // Backfill rows created while FTS was unavailable.
            try {
                exec(
                    """INSERT INTO assets_fts(file_name, rel_path, tags, root_name, caption, asset_id)
                       SELECT a.file_name, a.rel_path,
                              COALESCE((SELECT GROUP_CONCAT(t.name, ' ') FROM asset_tags at
                                        JOIN tags t ON t.id=at.tag_id WHERE at.asset_id=a.id), ''),
                              r.display_name,
                              COALESCE((SELECT caption FROM asset_user_meta WHERE asset_id=a.id), ''),
                              a.id
                       FROM assets a JOIN roots r ON r.id=a.root_id
                       WHERE a.id NOT IN (SELECT CAST(asset_id AS INTEGER) FROM assets_fts)""",
                )
            } catch (e: Exception) {
                // FTS is an accelerator only; LIKE search remains correct.
            }
        }
        exec("PRAGMA user_version=$SCHEMA_VERSION")
    }

    // ------------------------------------------------------------------
    // Low-level DB helpers (call only under lock)
    // ------------------------------------------------------------------

    private fun checkOpen() {
        if (closed) throw IllegalStateException("repository is closed")
    }

    private fun bindAll(stmt: SQLiteStatement, args: List<Any?>) {
        args.forEachIndexed { i, arg ->
            val index = i + 1
            when (arg) {
                null -> stmt.bindNull(index)
                is String -> stmt.bindText(index, arg)
                is Int -> stmt.bindInt(index, arg)
                is Long -> stmt.bindLong(index, arg)
                is Double -> stmt.bindDouble(index, arg)
                is Boolean -> stmt.bindInt(index, if (arg) 1 else 0)
                else -> stmt.bindText(index, arg.toString())
            }
        }
    }

    private fun exec(sql: String, vararg args: Any?) {
        checkOpen()
        conn.prepare(sql).use { stmt ->
            bindAll(stmt, args.toList())
            stmt.step()
        }
    }

    private fun <T> query(sql: String, args: List<Any?> = emptyList(), mapper: (SQLiteStatement) -> T): List<T> {
        checkOpen()
        conn.prepare(sql).use { stmt ->
            bindAll(stmt, args)
            val out = ArrayList<T>()
            while (stmt.step()) out.add(mapper(stmt))
            return out
        }
    }

    private fun <T> queryOne(sql: String, args: List<Any?> = emptyList(), mapper: (SQLiteStatement) -> T): T? =
        query(sql, args, mapper).firstOrNull()

    private fun insert(sql: String, vararg args: Any?): Long {
        // INSERT ... ON CONFLICT DO UPDATE ... RETURNING id: the returned
        // id is authoritative. last_insert_rowid() is stale (previous
        // insert's rowid) when the conflict path updates instead.
        if (sql.contains("RETURNING", ignoreCase = true)) {
            return queryOne(sql, args.toList()) { it.getLong(0) } ?: -1L
        }
        exec(sql, *args)
        return queryOne("SELECT last_insert_rowid()") { it.getLong(0) } ?: -1L
    }

    private fun <T> tx(block: () -> T): T {
        if (txDepth > 0) return block()
        exec("BEGIN IMMEDIATE")
        txDepth++
        try {
            val result = block()
            exec("COMMIT")
            return result
        } catch (e: Throwable) {
            try {
                exec("ROLLBACK")
            } catch (ignored: Exception) {
            }
            throw e
        } finally {
            txDepth--
        }
    }

    private fun SQLiteStatement.textOrNull(i: Int): String? = if (isNull(i)) null else getText(i)
    private fun SQLiteStatement.intOrNull(i: Int): Int? = if (isNull(i)) null else getInt(i)
    private fun SQLiteStatement.longOrNull(i: Int): Long? = if (isNull(i)) null else getLong(i)
    private fun SQLiteStatement.doubleOrNull(i: Int): Double? = if (isNull(i)) null else getDouble(i)

    private fun bump(event: LibraryEvent = LibraryEvent.LibraryChanged) {
        _version.value += 1
        _events.tryEmit(event)
    }

    private fun refreshFts(assetId: Long) {
        if (!ftsAvailable) return
        try {
            exec("DELETE FROM assets_fts WHERE CAST(asset_id AS INTEGER)=?", assetId)
            exec(
                """INSERT INTO assets_fts(file_name, rel_path, tags, root_name, caption, asset_id)
                   SELECT a.file_name, a.rel_path,
                          COALESCE((SELECT GROUP_CONCAT(t.name, ' ')
                                    FROM asset_tags at JOIN tags t ON t.id=at.tag_id
                                    WHERE at.asset_id=a.id), ''),
                          r.display_name || ' ' || r.abs_path,
                          COALESCE((SELECT caption FROM asset_user_meta WHERE asset_id=a.id), ''),
                          a.id
                   FROM assets a JOIN roots r ON r.id=a.root_id WHERE a.id=?""",
                assetId,
            )
        } catch (e: Exception) {
            // Accelerator only; ignore.
        }
    }

    // ------------------------------------------------------------------
    // Roots & scanning
    // ------------------------------------------------------------------

    override fun roots(): List<RootFolder> = lock.withLock {
        query(
            """SELECT r.id, r.abs_path, r.display_name, r.pinned, r.status, r.last_scan_at,
                      (SELECT COUNT(*) FROM assets a WHERE a.root_id=r.id AND a.status='active')
               FROM roots r ORDER BY r.pinned DESC, r.display_name""",
        ) { stmt ->
            val absPath = stmt.getText(1)
            val online = Files.isDirectory(Path.of(absPath))
            RootFolder(
                id = stmt.getLong(0),
                absPath = absPath,
                displayName = stmt.getText(2),
                pinned = stmt.getInt(3) != 0,
                status = if (online) stmt.getText(4).let { if (it == "offline") "online" else it } else "offline",
                lastScanAt = stmt.longOrNull(5),
                assetCount = stmt.getInt(6),
            )
        }
    }

    /**
     * Canonical form for overlap checks (audit #4): resolves symlinks /
     * junctions / `..` / short names via toRealPath when the path (or its
     * nearest existing ancestor) exists.
     */
    private fun realPathOf(path: Path): Path {
        val abs = path.toAbsolutePath().normalize()
        try {
            return abs.toRealPath()
        } catch (e: Exception) {
            // Walk up to the nearest existing ancestor and re-append.
            var ancestor = abs.parent
            val tail = ArrayList<Path>()
            abs.fileName?.let { tail.add(it) }
            while (ancestor != null) {
                try {
                    var resolved = ancestor.toRealPath()
                    for (part in tail.asReversed()) resolved = resolved.resolve(part)
                    return resolved.normalize()
                } catch (e2: Exception) {
                    ancestor.fileName?.let { tail.add(it) }
                    ancestor = ancestor.parent
                }
            }
            return abs
        }
    }

    /** Case-insensitive path comparison on Windows, exact elsewhere. */
    private fun pathStartsWith(path: Path, prefix: Path): Boolean =
        if (Trash.isWindows) {
            path.toString().lowercase().let { p ->
                val pre = prefix.toString().lowercase()
                p == pre || p.startsWith(pre.trimEnd('\\') + "\\")
            }
        } else {
            path.startsWith(prefix)
        }

    private fun samePath(a: Path, b: Path): Boolean =
        if (Trash.isWindows) a.toString().equals(b.toString(), ignoreCase = true)
        else a == b

    /** Reject paths inside ReelIsle's own cache/trash/tool/backup dirs:
     *  originals must never land where cache cleanup can delete them. */
    private fun guardInternalDir(path: Path, what: String) {
        val real = realPathOf(path.toAbsolutePath().normalize())
        val dataReal = realPathOf(dataDir)
        for (cache in listOf("thumbs", "previews", "frames", "trash", "tools", "backups", "transcode-cache", "ai-models")) {
            if (pathStartsWith(real, dataReal.resolve(cache))) {
                throw IllegalArgumentException("$what 不能位于 ReelIsle 内部目录内：$path")
            }
        }
    }

    /**
     * Adds a root after alias/overlap validation (audit #4): the same
     * real directory returns the existing root; a root that is an
     * ancestor/descendant of an existing root, contains the data
     * directory, or points into the thumbnail/preview/frame/trash
     * caches is rejected (nested roots double-index files and fight
     * over missing-marking). A dedicated folder inside dataDir (the
     * upload Inbox) remains allowed.
     * @throws IllegalArgumentException on overlap.
     */
    override fun addRoot(path: Path): RootFolder {
        val normalized = path.toAbsolutePath().normalize()
        val real = realPathOf(normalized)
        val dataReal = realPathOf(dataDir)
        if (samePath(real, dataReal) || pathStartsWith(dataReal, real)) {
            throw IllegalArgumentException(
                "根目录不能包含 ReelIsle 数据目录：$normalized",
            )
        }
        guardInternalDir(normalized, "根目录")
        val root = lock.withLock {
            val existingRoots = query(
                "SELECT id, abs_path FROM roots WHERE library_id=1",
            ) { it.getLong(0) to it.getText(1) }
            for ((id, absPath) in existingRoots) {
                val existingReal = realPathOf(Path.of(absPath))
                if (samePath(real, existingReal)) {
                    // Alias of an existing root: return it, don't duplicate.
                    return@withLock rootsLocked().first { it.id == id }
                }
                if (pathStartsWith(real, existingReal) ||
                    pathStartsWith(existingReal, real)
                ) {
                    throw IllegalArgumentException(
                        "根目录与已有根目录重叠（祖先/后代）：$normalized 与 $absPath",
                    )
                }
            }
            val id = insert(
                "INSERT INTO roots(library_id, abs_path, display_name, status) VALUES(1, ?, ?, ?)",
                normalized.toString(),
                normalized.fileName?.toString() ?: normalized.toString(),
                if (Files.isDirectory(normalized)) "online" else "offline",
            )
            bump()
            rootsLocked().first { it.id == id }
        }
        // No automatic full scan here; the caller decides when to scanRoot.
        watcher?.registerRoot(root.id, normalized)
        return root
    }

    private fun rootsLocked(): List<RootFolder> = roots() // ReentrantLock: safe re-entry

    override fun removeRoot(rootId: Long) {
        val assetIds = lock.withLock {
            val ids = query(
                "SELECT id FROM assets WHERE root_id=?", listOf(rootId),
            ) { it.getLong(0) }
            tx {
                // FTS rows have no FK cascade; remove explicitly (#14).
                if (ftsAvailable) {
                    try {
                        exec(
                            "DELETE FROM assets_fts WHERE CAST(asset_id AS INTEGER) IN " +
                                "(SELECT id FROM assets WHERE root_id=?)",
                            rootId,
                        )
                    } catch (e: Exception) {
                        // Accelerator only.
                    }
                }
                // Cascade removes asset index rows only; originals untouched.
                exec("DELETE FROM roots WHERE id=?", rootId)
            }
            bump()
            ids
        }
        // Cached derivatives of the removed assets (#14).
        thumbnailer.purgeAssets(assetIds)
        watcher?.unregisterRoot(rootId)
    }

    override fun setRootPinned(rootId: Long, pinned: Boolean) {
        lock.withLock {
            exec("UPDATE roots SET pinned=? WHERE id=?", pinned, rootId)
            bump()
        }
    }

    private data class FoundFile(
        val relPath: String, val path: Path, val size: Long, val mtimeMs: Long,
        val ctimeMs: Long?, val fileKey: String?,
        val fileName: String, val ext: String, val mediaType: String,
    )

    private data class ExistingAsset(
        val id: Long, val rootId: Long, val relPath: String, val fileName: String,
        val size: Long, val mtimeMs: Long, val ctimeMs: Long?, val fileKey: String?,
        val status: String, val sha256: String?, val rootAbs: String = "",
    )

    override fun scanRoot(rootId: Long, onProgress: (done: Int, total: Int) -> Unit): ScanReport {
        scanCancelled = false
        // Serialize scans: watcher-triggered and manual scans racing on a fresh
        // root would otherwise both see an empty index and double-insert.
        return scanLock.withLock { scanRootLocked(rootId, onProgress) }
    }

    private fun readExistingLocked(rootId: Long): Map<String, ExistingAsset> =
        query(
            """SELECT id, root_id, rel_path, file_name, size_bytes, mtime_ms,
                      ctime_ms, file_key, status, sha256
               FROM assets WHERE root_id=?""",
            listOf(rootId),
        ) { stmt ->
            stmt.getText(2) to ExistingAsset(
                id = stmt.getLong(0), rootId = stmt.getLong(1),
                relPath = stmt.getText(2), fileName = stmt.getText(3),
                size = stmt.getLong(4), mtimeMs = stmt.getLong(5),
                ctimeMs = stmt.longOrNull(6), fileKey = stmt.textOrNull(7),
                status = stmt.getText(8), sha256 = stmt.textOrNull(9),
            )
        }.toMap()

    /** ctime/fileKey when the filesystem exposes them (audit #10). */
    private fun fileIdentity(path: Path, attrs: BasicFileAttributes): Pair<Long?, String?> {
        var ctime: Long? = null
        try {
            val v = Files.getAttribute(path, "unix:ctime")
            if (v is java.nio.file.attribute.FileTime) ctime = v.toMillis()
        } catch (e: Exception) {
            // Not a unix filesystem (Windows): creationTime is the closest
            // analogue and still catches replace-in-place.
            try {
                ctime = attrs.creationTime().toMillis().takeIf { it > 0 }
            } catch (e2: Exception) {
            }
        }
        val key = try {
            attrs.fileKey()?.toString()
        } catch (e: Exception) {
            null
        }
        return ctime to key
    }

    /**
     * Incremental scan. Audit fixes:
     * #1 the write phase re-reads current rows under the lock and merges
     *    with INSERT ... ON CONFLICT, so a stale pre-scan snapshot cannot
     *    resurrect trashed/deleted rows or duplicate a rel_path;
     * #3/#17 files that moved (within this root, from another root, or
     *    back into a root) are matched to their missing row by sha256,
     *    else size+mtime+fileName, and the old row (tags/rating/…) is
     *    reused instead of creating a blank one;
     * #5 an empty enumeration over a previously populated root is
     *    treated as an offline/empty mount: nothing is marked missing;
     * #6 subtrees that failed to enumerate are excluded from
     *    missing-marking;
     * #10 unchanged detection also compares ctime/fileKey when known.
     */
    private fun scanRootLocked(rootId: Long, onProgress: (done: Int, total: Int) -> Unit): ScanReport {
        val rootPath: Path
        val snapshot: Map<String, ExistingAsset>
        lock.withLock {
            val abs = queryOne("SELECT abs_path FROM roots WHERE id=?", listOf(rootId)) { it.getText(0) }
                ?: return ScanReport()
            rootPath = Path.of(abs)
            snapshot = readExistingLocked(rootId)
        }
        if (!Files.isDirectory(rootPath)) {
            // Offline root: never mark its assets missing (spec 8.3).
            lock.withLock {
                exec("UPDATE roots SET status='offline' WHERE id=?", rootId)
                bump()
            }
            return ScanReport(total = snapshot.values.count { it.status == "active" })
        }

        // Enumerate without following symbolic links. Enumeration
        // failures remember their subtree prefix (#6).
        val found = ArrayList<FoundFile>()
        val failedPrefixes = ArrayList<String>()
        var skipped = 0
        var rootEnumerationFailed = false
        Files.walkFileTree(rootPath, object : SimpleFileVisitor<Path>() {
            override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
                return if (dir != rootPath && Files.isSymbolicLink(dir)) {
                    FileVisitResult.SKIP_SUBTREE
                } else {
                    FileVisitResult.CONTINUE
                }
            }

            override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                if (scanCancelled) return FileVisitResult.TERMINATE
                if (Files.isSymbolicLink(file) || !attrs.isRegularFile) {
                    skipped++
                    return FileVisitResult.CONTINUE
                }
                val fileName = file.fileName.toString()
                val ext = MediaTypes.extensionOf(fileName)
                val mediaType = MediaTypes.mediaTypeOf(ext)
                if (mediaType == null) {
                    skipped++
                    return FileVisitResult.CONTINUE
                }
                val rel = rootPath.relativize(file).toString().replace('\\', '/')
                val (ctime, fileKey) = fileIdentity(file, attrs)
                found.add(
                    FoundFile(
                        relPath = rel, path = file, size = attrs.size(),
                        mtimeMs = attrs.lastModifiedTime().toMillis(),
                        ctimeMs = ctime, fileKey = fileKey,
                        fileName = fileName, ext = ext, mediaType = mediaType,
                    ),
                )
                return FileVisitResult.CONTINUE
            }

            override fun visitFileFailed(file: Path, exc: java.io.IOException): FileVisitResult {
                skipped++
                // The failed path may be a directory whose whole subtree
                // is unknown; protect everything under it from missing.
                try {
                    val rel = rootPath.relativize(file).toString().replace('\\', '/')
                    if (rel.isEmpty() || rel == ".") {
                        rootEnumerationFailed = true
                    } else {
                        failedPrefixes.add(rel)
                    }
                } catch (e: Exception) {
                    rootEnumerationFailed = true
                }
                return FileVisitResult.CONTINUE
            }

            override fun postVisitDirectory(dir: Path, exc: java.io.IOException?): FileVisitResult {
                if (exc != null) {
                    try {
                        val rel = rootPath.relativize(dir).toString().replace('\\', '/')
                        if (rel.isEmpty() || rel == ".") rootEnumerationFailed = true
                        else failedPrefixes.add(rel)
                    } catch (e: Exception) {
                        rootEnumerationFailed = true
                    }
                }
                return FileVisitResult.CONTINUE
            }
        })

        if (scanCancelled) {
            // Cancelled scan writes nothing and marks nothing missing.
            return ScanReport(skipped = skipped, total = found.size)
        }

        fun isUnchanged(prev: ExistingAsset, file: FoundFile): Boolean {
            if (prev.status != "active" || prev.size != file.size ||
                prev.mtimeMs != file.mtimeMs
            ) {
                return false
            }
            // #10: same size+mtime but a different inode / ctime means the
            // file was replaced in place (mtime restored) — re-probe.
            if (prev.fileKey != null && file.fileKey != null &&
                prev.fileKey != file.fileKey
            ) {
                return false
            }
            if (prev.ctimeMs != null && file.ctimeMs != null &&
                prev.ctimeMs != file.ctimeMs
            ) {
                return false
            }
            return true
        }

        // Files with no row at their path in the snapshot are move
        // candidates (#3): hash them (outside the lock) so the write
        // phase can match by sha256; size+mtime+name is the fallback.
        val newFiles = found.filter { it.relPath !in snapshot }
        val candidateHashes = HashMap<String, String>()
        if (newFiles.isNotEmpty()) {
            val foundRelSet = found.map { it.relPath }.toSet()
            val disappearedHere = snapshot.values.any {
                it.status == "active" && it.relPath !in foundRelSet
            }
            val hasCandidate = disappearedHere || lock.withLock {
                val missingCount = queryOne(
                    "SELECT COUNT(*) FROM assets WHERE status='missing'",
                ) { it.getInt(0) } ?: 0
                if (missingCount > 0) {
                    true
                } else {
                    // Active row in another root with the same file name
                    // (cross-root move scanned destination-first, #17).
                    val names = newFiles.map { it.fileName }.distinct()
                    var foundMatch = false
                    for (chunk in names.chunked(400)) {
                        val placeholders = chunk.joinToString(",") { "?" }
                        val count = queryOne(
                            "SELECT COUNT(*) FROM assets WHERE status='active' " +
                                "AND root_id<>? AND file_name IN ($placeholders)",
                            listOf(rootId) + chunk,
                        ) { it.getInt(0) } ?: 0
                        if (count > 0) { foundMatch = true; break }
                    }
                    foundMatch
                }
            }
            if (hasCandidate) {
                for (file in newFiles) {
                    Hashing.sha256File(file.path)?.let { candidateHashes[file.relPath] = it }
                }
            }
        }

        // Probe metadata only for new/changed files (outside the DB lock).
        val probes = HashMap<String, ProbeResult>()
        found.forEachIndexed { index, file ->
            if (scanCancelled) return ScanReport(skipped = skipped, total = found.size)
            val prev = snapshot[file.relPath]
            if (prev == null || !isUnchanged(prev, file)) {
                probes[file.relPath] = MediaProbe.probe(file.path, file.mediaType, file.ext)
            }
            onProgress(index + 1, found.size)
        }

        var added = 0
        var updated = 0
        var missing = 0
        var relinked = 0
        val staleThumbIds = ArrayList<Long>()
        val now = System.currentTimeMillis()
        lock.withLock {
            // #1: re-read under the lock; the snapshot may be stale
            // (trash/move/rename/removeRoot raced the enumeration).
            val rootStillThere = queryOne(
                "SELECT COUNT(*) FROM roots WHERE id=?", listOf(rootId),
            ) { it.getInt(0) } ?: 0
            if (rootStillThere == 0) return ScanReport(skipped = skipped, total = found.size)
            val current = readExistingLocked(rootId).toMutableMap()
            // Move-source candidates (#3/#17): missing rows anywhere,
            // plus active rows whose file has disappeared — in this
            // root (rel_path not enumerated) or, for same-named files,
            // in another root (verified by stat in claimMissing).
            // Consumed as they are relinked.
            val newNames = found.filter { it.relPath !in current }
                .map { it.fileName }.distinct()
            val candidateSql = StringBuilder(
                """SELECT a.id, a.root_id, a.rel_path, a.file_name, a.size_bytes,
                          a.mtime_ms, a.ctime_ms, a.file_key, a.status, a.sha256,
                          r.abs_path
                   FROM assets a JOIN roots r ON r.id=a.root_id
                   WHERE a.status='missing'
                      OR (a.root_id=? AND a.status='active')""",
            )
            val candidateArgs = ArrayList<Any?>(listOf(rootId))
            if (newNames.isNotEmpty()) {
                for (chunk in newNames.chunked(400)) {
                    val placeholders = chunk.joinToString(",") { "?" }
                    candidateSql.append(
                        " OR (a.status='active' AND a.root_id<>? " +
                            "AND a.file_name IN ($placeholders))",
                    )
                    candidateArgs.add(rootId)
                    candidateArgs.addAll(chunk)
                }
            }
            val missingRows = query(candidateSql.toString(), candidateArgs) { stmt ->
                ExistingAsset(
                    id = stmt.getLong(0), rootId = stmt.getLong(1),
                    relPath = stmt.getText(2), fileName = stmt.getText(3),
                    size = stmt.getLong(4), mtimeMs = stmt.getLong(5),
                    ctimeMs = stmt.longOrNull(6), fileKey = stmt.textOrNull(7),
                    status = stmt.getText(8), sha256 = stmt.textOrNull(9),
                    rootAbs = stmt.getText(10),
                )
            }.toMutableList()

            val allFoundRels = found.map { it.relPath }.toSet()
            val oldFileExistsCache = HashMap<Long, Boolean>()
            fun claimMissing(file: FoundFile): ExistingAsset? {
                // Eligible move sources: missing rows; active rows in
                // this root whose path was not enumerated (moved within
                // the root); active rows in other roots whose old file
                // is actually gone (cross-root move). A row whose old
                // path is occupied again belongs to that path's update.
                val eligible = missingRows.filter { row ->
                    when {
                        row.status == "missing" ->
                            !(row.rootId == rootId && row.relPath in allFoundRels)
                        row.rootId == rootId -> row.relPath !in allFoundRels
                        else -> !oldFileExistsCache.getOrPut(row.id) {
                            try {
                                Files.exists(Path.of(row.rootAbs).resolve(row.relPath))
                            } catch (e: Exception) {
                                true
                            }
                        }
                    }
                }
                val hash = candidateHashes[file.relPath]
                var match: ExistingAsset? = null
                if (hash != null) {
                    // Exact content match; prefer same size+name on ties.
                    match = eligible
                        .filter { it.sha256 != null && it.sha256 == hash }
                        .minByOrNull {
                            (if (it.fileName == file.fileName) 0 else 2) +
                                (if (it.size == file.size) 0 else 1)
                        }
                }
                if (match == null) {
                    // Fallback identity: size + mtime + file name, unique
                    // match only (ambiguous twins stay unlinked).
                    val byIdentity = eligible.filter {
                        it.size == file.size && it.mtimeMs == file.mtimeMs &&
                            it.fileName == file.fileName
                    }
                    if (byIdentity.size == 1) match = byIdentity[0]
                }
                if (match != null) missingRows.remove(match)
                return match
            }

            // #5: empty mount point / wiped enumeration over a populated
            // root must not mass-mark missing. (A genuinely emptied root
            // keeps stale actives until files reappear or the root is
            // removed — far safer than losing the whole index state.)
            val previouslyActive = current.values.count { it.status == "active" }
            val emptyMountSuspected = found.isEmpty() && previouslyActive > 0
            val suppressMissing = emptyMountSuspected || rootEnumerationFailed

            tx {
                val foundRels = HashSet<String>()
                for (file in found) {
                    foundRels.add(file.relPath)
                    val prev = current[file.relPath]
                    val probe = probes[file.relPath]
                    when {
                        prev == null -> {
                            var handled = false
                            val relink = claimMissing(file)
                            if (relink != null) {
                                // #3: reuse the old row at its new home,
                                // keeping tags/rating/favorite/color/meta.
                                // If another row already sits at the target
                                // (checked via current) we never get here.
                                exec(
                                    """UPDATE assets SET root_id=?, rel_path=?, file_name=?,
                                         ext=?, media_type=?, size_bytes=?, mtime_ms=?,
                                         ctime_ms=?, file_key=?,
                                         width=COALESCE(?, width),
                                         height=COALESCE(?, height),
                                         duration_ms=COALESCE(?, duration_ms),
                                         sha256=COALESCE(?, sha256),
                                         status='active', updated_at=?, last_seen_at=?
                                       WHERE id=? AND status IN ('missing','active')""",
                                    rootId, file.relPath, file.fileName, file.ext,
                                    file.mediaType, file.size, file.mtimeMs,
                                    file.ctimeMs, file.fileKey,
                                    probe?.width, probe?.height, probe?.durationMs,
                                    candidateHashes[file.relPath], now, now, relink.id,
                                )
                                val moved = queryOne(
                                    """SELECT COUNT(*) FROM assets
                                       WHERE id=? AND root_id=? AND rel_path=?""",
                                    listOf(relink.id, rootId, file.relPath),
                                ) { it.getInt(0) } ?: 0
                                if (moved > 0) {
                                    if (probe != null) upsertMeta(relink.id, probe)
                                    refreshFts(relink.id)
                                    if (relink.rootId == rootId &&
                                        current[relink.relPath]?.id == relink.id
                                    ) {
                                        current.remove(relink.relPath)
                                    }
                                    current[file.relPath] = relink.copy(
                                        rootId = rootId, relPath = file.relPath,
                                        status = "active",
                                    )
                                    relinked++
                                    handled = true
                                }
                                // Lost a race: fall through to insert.
                            }
                            if (!handled) {
                            // #1: ON CONFLICT merge — if a row appeared at
                            // this path since the snapshot (concurrent
                            // move-in), update it instead of duplicating
                            // or violating the unique key.
                            exec(
                                """INSERT INTO assets(library_id, root_id, rel_path, file_name,
                                     ext, media_type, size_bytes, mtime_ms, ctime_ms, file_key,
                                     width, height, duration_ms, sha256,
                                     status, added_at, updated_at, last_seen_at)
                                   VALUES(1, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 'active', ?, ?, ?)
                                   ON CONFLICT(root_id, rel_path) DO UPDATE SET
                                     file_name=excluded.file_name, ext=excluded.ext,
                                     media_type=excluded.media_type,
                                     size_bytes=excluded.size_bytes,
                                     mtime_ms=excluded.mtime_ms,
                                     ctime_ms=excluded.ctime_ms,
                                     file_key=excluded.file_key,
                                     width=excluded.width, height=excluded.height,
                                     duration_ms=excluded.duration_ms,
                                     status=CASE WHEN assets.status='trashed'
                                                 THEN assets.status ELSE 'active' END,
                                     updated_at=excluded.updated_at,
                                     last_seen_at=excluded.last_seen_at""",
                                rootId, file.relPath, file.fileName, file.ext, file.mediaType,
                                file.size, file.mtimeMs, file.ctimeMs, file.fileKey,
                                probe?.width, probe?.height, probe?.durationMs,
                                candidateHashes[file.relPath], now, now, now,
                            )
                            val id = queryOne(
                                "SELECT id FROM assets WHERE root_id=? AND rel_path=?",
                                listOf(rootId, file.relPath),
                            ) { it.getLong(0) }
                            if (id != null) {
                                upsertMeta(id, probe)
                                refreshFts(id)
                                current[file.relPath] = ExistingAsset(
                                    id, rootId, file.relPath, file.fileName, file.size,
                                    file.mtimeMs, file.ctimeMs, file.fileKey,
                                    "active", candidateHashes[file.relPath],
                                )
                            }
                            added++
                            }
                        }
                        prev.status == "trashed" -> {
                            // #1: a trashed row whose file reappeared on
                            // disk (e.g. restored externally) is NOT
                            // resurrected by a stale scan; only an explicit
                            // undo / re-add reactivates it. If the file is
                            // genuinely back, treat as reappeared content
                            // only when it differs from the trashed record.
                            if (!isUnchanged(prev.copy(status = "active"), file)) {
                                exec(
                                    """UPDATE assets SET file_name=?, ext=?, media_type=?,
                                         size_bytes=?, mtime_ms=?, ctime_ms=?, file_key=?,
                                         width=?, height=?, duration_ms=?,
                                         sha256=NULL, phash=NULL, status='active',
                                         hash_failures=0, hash_retry_at=NULL,
                                         updated_at=?, last_seen_at=?
                                       WHERE id=? AND status='trashed'""",
                                    file.fileName, file.ext, file.mediaType, file.size,
                                    file.mtimeMs, file.ctimeMs, file.fileKey,
                                    probe?.width, probe?.height, probe?.durationMs,
                                    now, now, prev.id,
                                )
                                exec("DELETE FROM thumbnails WHERE asset_id=?", prev.id)
                                staleThumbIds.add(prev.id)
                                upsertMeta(prev.id, probe)
                                refreshFts(prev.id)
                                updated++
                            }
                        }
                        probe != null || !isUnchanged(prev, file) -> {
                            // Changed (or reappeared from missing): hashes
                            // and thumbnails invalidated. Conditional on
                            // the row still being at this path (#1).
                            exec(
                                """UPDATE assets SET file_name=?, ext=?, media_type=?,
                                     size_bytes=?, mtime_ms=?, ctime_ms=?, file_key=?,
                                     width=?, height=?, duration_ms=?,
                                     sha256=NULL, phash=NULL, status='active',
                                     hash_failures=0, hash_retry_at=NULL,
                                     updated_at=?, last_seen_at=?
                                   WHERE id=? AND root_id=? AND rel_path=?
                                     AND status<>'trashed'""",
                                file.fileName, file.ext, file.mediaType, file.size,
                                file.mtimeMs, file.ctimeMs, file.fileKey,
                                probe?.width, probe?.height, probe?.durationMs,
                                now, now, prev.id, rootId, file.relPath,
                            )
                            exec("DELETE FROM thumbnails WHERE asset_id=?", prev.id)
                                staleThumbIds.add(prev.id)
                            upsertMeta(prev.id, probe)
                            refreshFts(prev.id)
                            updated++
                        }
                        else -> {
                            // Unchanged: backfill identity columns once.
                            if (prev.ctimeMs == null || prev.fileKey == null) {
                                exec(
                                    """UPDATE assets SET ctime_ms=COALESCE(ctime_ms, ?),
                                         file_key=COALESCE(file_key, ?), last_seen_at=?
                                       WHERE id=?""",
                                    file.ctimeMs, file.fileKey, now, prev.id,
                                )
                            }
                        }
                    }
                }
                if (!suppressMissing) {
                    for ((rel, prev) in current) {
                        // #6: unknown subtree — do not mark missing.
                        val eligible = rel !in foundRels &&
                            (prev.status == "active" || prev.status == "offline") &&
                            failedPrefixes.none { rel == it || rel.startsWith("$it/") }
                        if (eligible) {
                            exec(
                                """UPDATE assets SET status='missing', updated_at=?
                                   WHERE id=? AND root_id=? AND rel_path=?
                                     AND status IN ('active','offline')""",
                                now, prev.id, rootId, rel,
                            )
                            missing++
                        }
                    }
                }
                exec(
                    "UPDATE roots SET status=?, last_scan_at=? WHERE id=?",
                    if (emptyMountSuspected) "offline" else "online", now, rootId,
                )
            }
            bump()
        }
        if (staleThumbIds.isNotEmpty()) thumbnailer.purgeAssets(staleThumbIds)
        return ScanReport(
            added = added, updated = updated + relinked, missing = missing,
            skipped = skipped, total = found.size,
        )
    }

    private fun upsertMeta(assetId: Long, probe: ProbeResult?) {
        if (probe == null) return
        exec(
            """INSERT INTO asset_meta(asset_id, taken_at_ms, camera_make, camera_model, lens,
                 aperture, shutter, iso, focal_length, has_gps,
                 video_codec, audio_codec, fps, bitrate)
               VALUES(?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
               ON CONFLICT(asset_id) DO UPDATE SET
                 taken_at_ms=excluded.taken_at_ms, camera_make=excluded.camera_make,
                 camera_model=excluded.camera_model, lens=excluded.lens,
                 aperture=excluded.aperture, shutter=excluded.shutter, iso=excluded.iso,
                 focal_length=excluded.focal_length, has_gps=excluded.has_gps,
                 video_codec=excluded.video_codec, audio_codec=excluded.audio_codec,
                 fps=excluded.fps, bitrate=excluded.bitrate""",
            assetId, probe.takenAtMs, probe.cameraMake, probe.cameraModel, probe.lens,
            probe.aperture, probe.shutter, probe.iso, probe.focalLength, probe.hasGps,
            probe.videoCodec, probe.audioCodec, probe.fps, probe.bitrate,
        )
    }

    override fun scanAll(onProgress: (done: Int, total: Int) -> Unit): ScanReport {
        var added = 0; var updated = 0; var missing = 0; var skipped = 0; var total = 0
        var offset = 0
        for (root in roots()) {
            val report = scanRoot(root.id) { done, rootTotal ->
                onProgress(offset + done, offset + rootTotal)
            }
            added += report.added; updated += report.updated
            missing += report.missing; skipped += report.skipped; total += report.total
            offset += report.total
        }
        return ScanReport(added, updated, missing, skipped, total)
    }

    override fun startWatching() {
        if (watcher != null) return
        val created = DirectoryWatcher { rootIds ->
            for (id in rootIds) {
                try {
                    scanRoot(id)
                } catch (e: Exception) {
                    // Keep watching; next event/overflow retries the rescan.
                }
            }
        }
        for (root in roots()) {
            created.registerRoot(root.id, Path.of(root.absPath))
        }
        watcher = created
        created.start()
    }

    override fun stopWatching() {
        watcher?.close()
        watcher = null
    }

    // ------------------------------------------------------------------
    // Assets & search
    // ------------------------------------------------------------------

    /** Sentinel phash for near-uniform/undecodable images (audit #11). */
    private val PHASH_NONE = "none"

    private val WINDOWS_RESERVED_NAMES = setOf(
        "CON", "PRN", "AUX", "NUL",
        "COM1", "COM2", "COM3", "COM4", "COM5", "COM6", "COM7", "COM8", "COM9",
        "LPT1", "LPT2", "LPT3", "LPT4", "LPT5", "LPT6", "LPT7", "LPT8", "LPT9",
    )

    /** Known colour labels (audit #21); stored lowercase. */
    private val COLOR_LABELS =
        setOf("red", "orange", "yellow", "green", "blue", "purple", "gray")

    // Tags via correlated subquery instead of JOIN+GROUP BY over the
    // whole table (30k first page 114ms -> see optimization doc).
    private val assetColumns =
        "a.id, a.root_id, a.rel_path, r.abs_path, a.file_name, a.ext, a.media_type, " +
            "a.size_bytes, a.mtime_ms, a.width, a.height, a.duration_ms, a.rating, " +
            "a.favorite, a.color_label, a.status, a.added_at, a.sha256, a.phash, " +
            "(SELECT GROUP_CONCAT(t.name, char(31)) FROM asset_tags at " +
            "JOIN tags t ON t.id=at.tag_id WHERE at.asset_id=a.id), " +
            "um.caption, COALESCE(um.taken_at_override_ms, am.taken_at_ms), " +
            "um.taken_at_override_ms"

    private val assetFrom =
        "FROM assets a JOIN roots r ON r.id=a.root_id " +
            "LEFT JOIN asset_user_meta um ON um.asset_id=a.id " +
            "LEFT JOIN asset_meta am ON am.asset_id=a.id"

    private fun mapAsset(stmt: SQLiteStatement): Asset {
        val relPath = stmt.getText(2)
        val rootAbs = stmt.getText(3)
        val tagsRaw = stmt.textOrNull(19)
        return Asset(
            id = stmt.getLong(0),
            rootId = stmt.getLong(1),
            relPath = relPath,
            absolutePath = Path.of(rootAbs).resolve(relPath).toString(),
            fileName = stmt.getText(4),
            ext = stmt.getText(5),
            mediaType = stmt.getText(6),
            sizeBytes = stmt.getLong(7),
            mtimeMs = stmt.getLong(8),
            width = stmt.intOrNull(9),
            height = stmt.intOrNull(10),
            durationMs = stmt.longOrNull(11),
            rating = stmt.getInt(12),
            favorite = stmt.getInt(13) != 0,
            colorLabel = stmt.textOrNull(14),
            status = stmt.getText(15),
            addedAt = stmt.getLong(16),
            tags = tagsRaw?.split('\u001F')?.filter { it.isNotEmpty() }?.sorted() ?: emptyList(),
            sha256 = stmt.textOrNull(17),
            phash = stmt.textOrNull(18),
            caption = stmt.textOrNull(20),
            takenAtMs = stmt.longOrNull(21),
            takenAtOverrideMs = stmt.longOrNull(22),
        )
    }

    private fun escapeLike(value: String): String =
        value.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_")

    /**
     * Shared WHERE builder for assets()/assetsTotal(). Audit #21/#22:
     * mediaType "image" includes gif; tag matching is NOCASE; colour
     * labels are validated against the known set (unknown = no match
     * rather than silently matching nothing/everything); search also
     * matches the root folder's display name and path.
     * Returns (whereClause, args, usedFts).
     */
    private fun assetWhere(filter: AssetFilter): Triple<String, List<Any?>, Boolean> {
        val where = ArrayList<String>()
        val args = ArrayList<Any?>()
        where.add(
            if (filter.includeMissing) {
                "a.status IN ('active','missing','offline')"
            } else {
                "a.status='active'"
            },
        )
        when (val mt = filter.mediaType?.trim()?.lowercase()) {
            null, "" -> {}
            "image" -> where.add("a.media_type IN ('image','gif')")
            "gif", "video" -> {
                where.add("a.media_type=?"); args.add(mt)
            }
            else -> where.add("1=0") // unknown media type matches nothing
        }
        if (filter.favoriteOnly) where.add("a.favorite=1")
        if (filter.minRating > 0) {
            where.add("a.rating>=?"); args.add(filter.minRating)
        }
        if (filter.rootId != null) {
            where.add("a.root_id=?"); args.add(filter.rootId)
        }
        val color = filter.colorLabel?.trim()?.lowercase()?.ifEmpty { null }
        if (color != null) {
            if (color in COLOR_LABELS) {
                where.add("a.color_label=?"); args.add(color)
            } else {
                where.add("1=0")
            }
        }
        val tag = filter.tag?.trim()
        if (!tag.isNullOrEmpty()) {
            // Hierarchical tags: selecting "旅行" also matches "旅行/日本";
            // NOCASE so "Travel" finds "travel" (#21).
            where.add(
                """EXISTS(SELECT 1 FROM asset_tags at2 JOIN tags t2 ON t2.id=at2.tag_id
                          WHERE at2.asset_id=a.id AND
                            (t2.name=? COLLATE NOCASE OR t2.name LIKE ? ESCAPE '\'))""",
            )
            args.add(tag)
            args.add(escapeLike(tag) + "/%")
        }
        if (filter.maxRating != null) {
            where.add("a.rating<=?"); args.add(filter.maxRating)
        }
        if (filter.albumId != null) {
            where.add(
                "EXISTS(SELECT 1 FROM album_assets aa WHERE aa.asset_id=a.id AND aa.album_id=?)",
            )
            args.add(filter.albumId)
        }
        if (!filter.albumName.isNullOrBlank()) {
            where.add(
                """EXISTS(SELECT 1 FROM album_assets aa JOIN albums al ON al.id=aa.album_id
                          WHERE aa.asset_id=a.id AND al.name=? COLLATE NOCASE)""",
            )
            args.add(filter.albumName.trim())
        }
        fun tagExists(name: String): Pair<String, List<Any?>> =
            """EXISTS(SELECT 1 FROM asset_tags atx JOIN tags tx ON tx.id=atx.tag_id
                      WHERE atx.asset_id=a.id AND
                        (tx.name=? COLLATE NOCASE OR tx.name LIKE ? ESCAPE '\'))""" to
                listOf(name, escapeLike(name) + "/%")
        for (name in filter.tagsAll) {
            val (clause, clauseArgs) = tagExists(name.trim())
            where.add(clause); args.addAll(clauseArgs)
        }
        if (filter.tagsAny.isNotEmpty()) {
            val clauses = filter.tagsAny.map { tagExists(it.trim()) }
            where.add("(" + clauses.joinToString(" OR ") { it.first } + ")")
            clauses.forEach { args.addAll(it.second) }
        }
        for (name in filter.tagsNone) {
            val (clause, clauseArgs) = tagExists(name.trim())
            where.add("NOT $clause"); args.addAll(clauseArgs)
        }
        if (!filter.ext.isNullOrBlank()) {
            where.add("a.ext=? COLLATE NOCASE")
            args.add(filter.ext.trim().trimStart('.').lowercase())
        }
        if (filter.minSizeBytes != null) {
            where.add("a.size_bytes>=?"); args.add(filter.minSizeBytes)
        }
        if (filter.maxSizeBytes != null) {
            where.add("a.size_bytes<=?"); args.add(filter.maxSizeBytes)
        }
        if (filter.takenFromMs != null || filter.takenToMs != null) {
            // Effective taken date, falling back to mtime for undated media.
            val effective = "COALESCE(um.taken_at_override_ms, am.taken_at_ms, a.mtime_ms)"
            if (filter.takenFromMs != null) {
                where.add("$effective>=?"); args.add(filter.takenFromMs)
            }
            if (filter.takenToMs != null) {
                where.add("$effective<?"); args.add(filter.takenToMs)
            }
        }
        if (!filter.folderPrefix.isNullOrBlank()) {
            val prefix = filter.folderPrefix.trim().trim('/')
            where.add(
                "(a.rel_path LIKE ? ESCAPE '\\' OR r.display_name=? COLLATE NOCASE " +
                    "OR r.abs_path LIKE ? ESCAPE '\\')",
            )
            args.add(escapeLike(prefix) + "/%")
            args.add(prefix)
            args.add("%" + escapeLike(prefix) + "%")
        }
        val queryText = filter.query.trim()
        var usedFts = false
        if (queryText.isNotEmpty()) {
            val like = "%" + escapeLike(queryText) + "%"
            // #22: root display name / root path are searchable too.
            val likeClause =
                "(a.file_name LIKE ? ESCAPE '\\' OR a.rel_path LIKE ? ESCAPE '\\' OR " +
                    "r.display_name LIKE ? ESCAPE '\\' OR r.abs_path LIKE ? ESCAPE '\\' OR " +
                    "COALESCE(um.caption,'') LIKE ? ESCAPE '\\' OR " +
                    "EXISTS(SELECT 1 FROM asset_tags at3 JOIN tags t3 ON t3.id=at3.tag_id " +
                    "WHERE at3.asset_id=a.id AND t3.name LIKE ? ESCAPE '\\'))"
            val ftsMatch = if (ftsAvailable) ftsMatchExpression(queryText) else null
            if (ftsMatch != null) {
                where.add(
                    "(a.id IN (SELECT CAST(asset_id AS INTEGER) FROM assets_fts " +
                        "WHERE assets_fts MATCH ?) OR $likeClause)",
                )
                args.add(ftsMatch)
                repeat(6) { args.add(like) }
                usedFts = true
            } else {
                where.add(likeClause)
                repeat(6) { args.add(like) }
            }
        }
        return Triple(where.joinToString(" AND "), args, usedFts)
    }

    override fun assets(filter: AssetFilter): List<Asset> = lock.withLock {
        // Two-phase query: first select matching IDs (index-friendly,
        // no tag/caption materialisation), then hydrate only that page.
        // Hydrating tags for all 30k rows before LIMIT was the dominant
        // first-page cost in the optimization benchmark.
        fun run(whereClause: String, args: List<Any?>): List<Asset> {
            val orderBy = when (filter.sort) {
                "added_asc" -> "a.added_at ASC, a.id ASC"
                "name" -> "a.file_name COLLATE NOCASE ASC, a.id ASC"
                "size_desc" -> "a.size_bytes DESC, a.id DESC"
                "mtime_desc" -> "a.mtime_ms DESC, a.id DESC"
                "rating_desc" -> "a.rating DESC, a.added_at DESC"
                "taken_desc" -> "COALESCE(um.taken_at_override_ms, am.taken_at_ms, a.mtime_ms) DESC, a.id DESC"
                "taken_asc" -> "COALESCE(um.taken_at_override_ms, am.taken_at_ms, a.mtime_ms) ASC, a.id ASC"
                "size_asc" -> "a.size_bytes ASC, a.id ASC"
                else -> "a.added_at DESC, a.id DESC"
            }
            val offset = maxOf(0, filter.offset)
            val limitClause = if (filter.limit > 0) " LIMIT ? OFFSET ?" else " LIMIT -1 OFFSET ?"
            val limitArgs: List<Any?> =
                if (filter.limit > 0) listOf(filter.limit, offset) else listOf(offset)
            val ids = query(
                "SELECT a.id $assetFrom WHERE $whereClause ORDER BY $orderBy$limitClause",
                args + limitArgs,
            ) { it.getLong(0) }
            if (ids.isEmpty()) return emptyList()
            val byId = assetsByIdsLocked(ids).associateBy { it.id }
            return ids.mapNotNull { byId[it] }
        }
        val (whereClause, args, usedFts) = assetWhere(filter)
        try {
            run(whereClause, args)
        } catch (e: Exception) {
            if (!usedFts) throw e
            val (fallbackWhere, fallbackArgs, _) = assetWhereWithoutFts(filter)
            run(fallbackWhere, fallbackArgs)
        }
    }

    /** assetWhere with FTS disabled (fallback path). Caller holds lock. */
    private fun assetWhereWithoutFts(filter: AssetFilter): Triple<String, List<Any?>, Boolean> {
        val saved = ftsAvailable
        ftsAvailable = false
        try {
            return assetWhere(filter)
        } finally {
            ftsAvailable = saved
        }
    }

    /** Total matches ignoring limit/offset (audit #20). */
    override fun assetsTotal(filter: AssetFilter): Int = lock.withLock {
        val (whereClause, args, usedFts) = assetWhere(filter)
        val sql = "SELECT COUNT(*) $assetFrom WHERE $whereClause"
        try {
            queryOne(sql, args) { it.getInt(0) } ?: 0
        } catch (e: Exception) {
            if (!usedFts) throw e
            val (fallbackWhere, fallbackArgs, _) = assetWhereWithoutFts(filter)
            queryOne(
                "SELECT COUNT(*) $assetFrom WHERE $fallbackWhere",
                fallbackArgs,
            ) { it.getInt(0) } ?: 0
        }
    }

    /** Quoted prefix-token MATCH expression, or null when not tokenizable. */
    private fun ftsMatchExpression(queryText: String): String? {
        val tokens = queryText.split(Regex("\\s+"))
            .map { it.replace("\"", "") }
            .filter { it.isNotEmpty() }
        if (tokens.isEmpty()) return null
        return tokens.joinToString(" AND ") { "\"$it\"*" }
    }

    override fun asset(id: Long): Asset? = lock.withLock {
        queryOne(
            "SELECT $assetColumns $assetFrom WHERE a.id=?",
            listOf(id),
        ) { mapAsset(it) }
    }

    /** Assets by id regardless of status (internal snapshots). Caller holds lock. */
    private fun assetsByIdsLocked(ids: Collection<Long>): List<Asset> {
        if (ids.isEmpty()) return emptyList()
        val out = ArrayList<Asset>()
        for (chunk in ids.distinct().chunked(500)) {
            val placeholders = chunk.joinToString(",") { "?" }
            out += query(
                "SELECT $assetColumns $assetFrom WHERE a.id IN ($placeholders) ORDER BY a.id",
                chunk,
            ) { mapAsset(it) }
        }
        return out
    }

    override fun assetMeta(id: Long): AssetMeta? = lock.withLock {
        queryOne(
            """SELECT a.id, am.taken_at_ms, am.camera_make, am.camera_model, am.lens,
                      am.aperture, am.shutter, am.iso, am.focal_length, am.has_gps,
                      am.video_codec, am.audio_codec, am.fps, am.bitrate,
                      um.caption, um.taken_at_override_ms
               FROM assets a
               LEFT JOIN asset_meta am ON am.asset_id=a.id
               LEFT JOIN asset_user_meta um ON um.asset_id=a.id
               WHERE a.id=?""",
            listOf(id),
        ) { stmt ->
            AssetMeta(
                assetId = stmt.getLong(0),
                takenAtMs = stmt.longOrNull(1),
                cameraMake = stmt.textOrNull(2),
                cameraModel = stmt.textOrNull(3),
                lens = stmt.textOrNull(4),
                aperture = stmt.textOrNull(5),
                shutter = stmt.textOrNull(6),
                iso = stmt.intOrNull(7),
                focalLength = stmt.textOrNull(8),
                hasGps = (stmt.intOrNull(9) ?: 0) != 0,
                videoCodec = stmt.textOrNull(10),
                audioCodec = stmt.textOrNull(11),
                fps = stmt.doubleOrNull(12),
                bitrate = stmt.longOrNull(13),
                caption = stmt.textOrNull(14),
                takenAtOverrideMs = stmt.longOrNull(15),
            )
        }
    }

    override fun assetCount(): Int = lock.withLock {
        queryOne("SELECT COUNT(*) FROM assets WHERE status='active'") { it.getInt(0) } ?: 0
    }

    /**
     * Folder counts keyed by absolute parent-directory path (root-level
     * files are keyed by their root's absolute path). Active assets only.
     */
    override fun folderCounts(): Map<String, Int> = lock.withLock {
        // Parent = rel_path minus "/file_name", computed and grouped
        // entirely in SQL (30k rows never leave the database).
        val rows = query(
            """SELECT r.abs_path,
                      CASE WHEN instr(a.rel_path, '/') > 0
                           THEN substr(a.rel_path, 1,
                                length(a.rel_path) - length(a.file_name) - 1)
                           ELSE '' END AS parent_rel,
                      COUNT(*)
               FROM assets a JOIN roots r ON r.id=a.root_id
               WHERE a.status='active'
               GROUP BY r.abs_path, parent_rel""",
        ) { Triple(it.getText(0), it.getText(1), it.getInt(2)) }
        val counts = LinkedHashMap<String, Int>()
        for ((rootAbs, parentRel, count) in rows) {
            val key = if (parentRel.isEmpty()) rootAbs
            else Path.of(rootAbs).resolve(parentRel).toString()
            counts[key] = (counts[key] ?: 0) + count
        }
        counts
    }

    // ------------------------------------------------------------------
    // Organisation (tags / favorite / rating / color), all recorded
    // ------------------------------------------------------------------

    private data class OpItem(
        val assetId: Long, val before: JsonObject, val after: JsonObject,
        val itemStatus: String = "done",
    )

    /** Caller holds lock. Returns the new operation id. */
    private fun recordOperation(
        kind: String, actor: String, summary: String,
        items: List<OpItem>, status: String = "done",
    ): Long {
        val opId = insert(
            """INSERT INTO operations(library_id, kind, actor, summary, status, created_at)
               VALUES(1, ?, ?, ?, ?, ?)""",
            kind, actor, summary, status, System.currentTimeMillis(),
        )
        for (item in items) {
            exec(
                """INSERT OR REPLACE INTO operation_items(
                     operation_id, asset_id, before_json, after_json, item_status)
                   VALUES(?, ?, ?, ?, ?)""",
                opId, item.assetId, item.before.toString(), item.after.toString(),
                item.itemStatus,
            )
        }
        return opId
    }

    private fun operationByIdLocked(id: Long): OperationRecord? =
        queryOne(
            """SELECT o.id, o.kind, o.actor, o.summary, o.status, o.created_at,
                      (SELECT COUNT(*) FROM operation_items oi WHERE oi.operation_id=o.id)
               FROM operations o WHERE o.id=?""",
            listOf(id),
        ) { stmt ->
            OperationRecord(
                id = stmt.getLong(0), kind = stmt.getText(1), actor = stmt.getText(2),
                summary = stmt.getText(3), status = stmt.getText(4),
                createdAt = stmt.getLong(5), itemCount = stmt.getInt(6),
            )
        }

    override fun operations(limit: Int): List<OperationRecord> = lock.withLock {
        query(
            """SELECT o.id, o.kind, o.actor, o.summary, o.status, o.created_at,
                      (SELECT COUNT(*) FROM operation_items oi WHERE oi.operation_id=o.id)
               FROM operations o ORDER BY o.id DESC LIMIT ?""",
            listOf(if (limit <= 0) 100 else limit),
        ) { stmt ->
            OperationRecord(
                id = stmt.getLong(0), kind = stmt.getText(1), actor = stmt.getText(2),
                summary = stmt.getText(3), status = stmt.getText(4),
                createdAt = stmt.getLong(5), itemCount = stmt.getInt(6),
            )
        }
    }

    override fun tags(): List<TagInfo> = lock.withLock {
        // Only tags attached to at least one active asset are listed.
        query(
            """SELECT t.id, t.name, COUNT(a.id) FROM tags t
               JOIN asset_tags at ON at.tag_id=t.id
               JOIN assets a ON a.id=at.asset_id AND a.status='active'
               GROUP BY t.id ORDER BY t.name""",
        ) { stmt -> TagInfo(stmt.getLong(0), stmt.getText(1), stmt.getInt(2)) }
    }

    private fun ensureTagLocked(name: String): Long {
        // Tag identity is case-insensitive (audit #21): "Travel" reuses
        // the existing "travel" row instead of creating a twin.
        queryOne(
            "SELECT id FROM tags WHERE library_id=1 AND name=? COLLATE NOCASE",
            listOf(name),
        ) { it.getLong(0) }?.let { return it }
        exec(
            "INSERT OR IGNORE INTO tags(library_id, name, created_at) VALUES(1, ?, ?)",
            name, System.currentTimeMillis(),
        )
        return queryOne(
            "SELECT id FROM tags WHERE library_id=1 AND name=? COLLATE NOCASE",
            listOf(name),
        ) { it.getLong(0) } ?: -1L
    }

    /** Canonical tag name (existing casing wins), trimmed. */
    private fun canonicalTagNameLocked(name: String): String {
        val trimmed = name.trim()
        return queryOne(
            "SELECT name FROM tags WHERE library_id=1 AND name=? COLLATE NOCASE",
            listOf(trimmed),
        ) { it.getText(0) } ?: trimmed
    }

    private fun setAssetTagsExactLocked(assetId: Long, target: Collection<String>) {
        val current = query(
            """SELECT t.name FROM asset_tags at JOIN tags t ON t.id=at.tag_id
               WHERE at.asset_id=?""",
            listOf(assetId),
        ) { it.getText(0) }
        val currentLower = current.map { it.lowercase() }.toSet()
        // Dedupe target case-insensitively, canonicalising to stored casing.
        val targetByLower = LinkedHashMap<String, String>()
        for (raw in target) {
            val trimmed = raw.trim()
            if (trimmed.isEmpty()) continue
            targetByLower.putIfAbsent(
                trimmed.lowercase(), canonicalTagNameLocked(trimmed),
            )
        }
        for ((lower, name) in targetByLower) {
            if (lower !in currentLower) {
                val tagId = ensureTagLocked(name)
                exec(
                    "INSERT OR IGNORE INTO asset_tags(asset_id, tag_id, created_at) VALUES(?, ?, ?)",
                    assetId, tagId, System.currentTimeMillis(),
                )
            }
        }
        for (name in current) {
            if (name.lowercase() !in targetByLower) {
                exec(
                    """DELETE FROM asset_tags WHERE asset_id=? AND tag_id IN
                       (SELECT id FROM tags WHERE library_id=1 AND name=? COLLATE NOCASE)""",
                    assetId, name,
                )
            }
        }
        refreshFts(assetId)
    }

    private fun tagsJson(tags: Collection<String>): JsonArray = buildJsonArray {
        tags.sorted().forEach { add(kotlinx.serialization.json.JsonPrimitive(it)) }
    }

    override fun setTags(
        assetIds: Collection<Long>, add: Collection<String>,
        remove: Collection<String>, actor: String,
    ) {
        val addSet = add.map { it.trim() }.filter { it.isNotEmpty() }.toSet()
        val removeSet = remove.map { it.trim() }.filter { it.isNotEmpty() }.toSet()
        if (assetIds.isEmpty() || (addSet.isEmpty() && removeSet.isEmpty())) return
        lock.withLock {
            val assets = assetsByIdsLocked(assetIds)
            if (assets.isEmpty()) return
            val items = ArrayList<OpItem>()
            tx {
                for (asset in assets) {
                    val after = (asset.tags.toSet() + addSet - removeSet)
                    setAssetTagsExactLocked(asset.id, after)
                    items.add(
                        OpItem(
                            asset.id,
                            buildJsonObject { put("tags", tagsJson(asset.tags)) },
                            buildJsonObject { put("tags", tagsJson(after)) },
                        ),
                    )
                }
                val summary = buildString {
                    append("为 ${assets.size} 个素材")
                    if (addSet.isNotEmpty()) append("添加标签 ${addSet.joinToString("、")}")
                    if (removeSet.isNotEmpty()) append("移除标签 ${removeSet.joinToString("、")}")
                }
                recordOperation("tag", actor, summary, items)
            }
            assets.forEach { _events.tryEmit(LibraryEvent.AssetUpdated(it.id)) }
            bump()
        }
    }

    override fun setFavorite(assetIds: Collection<Long>, favorite: Boolean, actor: String) {
        if (assetIds.isEmpty()) return
        lock.withLock {
            val assets = assetsByIdsLocked(assetIds)
            if (assets.isEmpty()) return
            val items = assets.map { asset ->
                OpItem(
                    asset.id,
                    buildJsonObject { put("favorite", asset.favorite) },
                    buildJsonObject { put("favorite", favorite) },
                )
            }
            tx {
                for (asset in assets) {
                    exec("UPDATE assets SET favorite=?, updated_at=? WHERE id=?",
                        favorite, System.currentTimeMillis(), asset.id)
                }
                recordOperation(
                    "favorite", actor,
                    if (favorite) "收藏 ${assets.size} 个素材" else "取消收藏 ${assets.size} 个素材",
                    items,
                )
            }
            assets.forEach { _events.tryEmit(LibraryEvent.AssetUpdated(it.id)) }
            bump()
        }
    }

    override fun setRating(assetIds: Collection<Long>, rating: Int, actor: String) {
        if (assetIds.isEmpty()) return
        val clamped = rating.coerceIn(0, 5)
        lock.withLock {
            val assets = assetsByIdsLocked(assetIds)
            if (assets.isEmpty()) return
            val items = assets.map { asset ->
                OpItem(
                    asset.id,
                    buildJsonObject { put("rating", asset.rating) },
                    buildJsonObject { put("rating", clamped) },
                )
            }
            tx {
                for (asset in assets) {
                    exec("UPDATE assets SET rating=?, updated_at=? WHERE id=?",
                        clamped, System.currentTimeMillis(), asset.id)
                }
                recordOperation("rating", actor, "为 ${assets.size} 个素材设置评分 $clamped", items)
            }
            assets.forEach { _events.tryEmit(LibraryEvent.AssetUpdated(it.id)) }
            bump()
        }
    }

    override fun setColorLabel(assetIds: Collection<Long>, color: String?, actor: String) {
        if (assetIds.isEmpty()) return
        // Colour labels are an enum (audit #21): store lowercase, reject
        // unknown values instead of persisting unfilterable strings.
        val normalized = color?.trim()?.lowercase()?.ifEmpty { null }
        require(normalized == null || normalized in COLOR_LABELS) {
            "unknown color label: $color"
        }
        lock.withLock {
            val assets = assetsByIdsLocked(assetIds)
            if (assets.isEmpty()) return
            val items = assets.map { asset ->
                OpItem(
                    asset.id,
                    buildJsonObject { put("colorLabel", asset.colorLabel) },
                    buildJsonObject { put("colorLabel", normalized) },
                )
            }
            tx {
                for (asset in assets) {
                    exec("UPDATE assets SET color_label=?, updated_at=? WHERE id=?",
                        normalized, System.currentTimeMillis(), asset.id)
                }
                recordOperation(
                    "color", actor,
                    if (normalized == null) "清除 ${assets.size} 个素材的颜色标记"
                    else "为 ${assets.size} 个素材设置颜色标记 $normalized",
                    items,
                )
            }
            assets.forEach { _events.tryEmit(LibraryEvent.AssetUpdated(it.id)) }
            bump()
        }
    }

    // ------------------------------------------------------------------
    // Smart folders
    // ------------------------------------------------------------------

    override fun smartFolders(): List<SmartFolder> = lock.withLock {
        query(
            "SELECT id, name, rule_json FROM smart_folders ORDER BY sort_order, id",
        ) { stmt -> SmartFolder(stmt.getLong(0), stmt.getText(1), stmt.getText(2)) }
            .map { folder ->
                val rule = decodeSmartRule(folder.ruleJson)
                if (rule == null) folder
                else folder.copy(sort = rule.sort, layout = rule.layout)
            }
    }

    /**
     * Rule JSON format: defaults are encoded explicitly so a saved /
     * exported rule is complete on its own (e.g. a clamped
     * minRating=0 must appear as "minRating":0, not vanish because it
     * equals the serializer default) and any consumer can read every
     * field without knowing SmartRule's defaults.
     */
    private val ruleJsonFormat = Json {
        encodeDefaults = true
        ignoreUnknownKeys = true
    }

    /**
     * Normalises/validates a smart rule (audit #21): trims text, clamps
     * rating, lowercases + validates mediaType/colorLabel. Unknown enum
     * values are dropped to null rather than saved as dead rules.
     */
    private fun normalizeRule(rule: SmartRule): SmartRule = SmartRule(
        query = rule.query.trim(),
        mediaType = rule.mediaType?.trim()?.lowercase()
            ?.takeIf { it in setOf("image", "video", "gif") },
        favoriteOnly = rule.favoriteOnly,
        minRating = rule.minRating.coerceIn(0, 5),
        maxRating = rule.maxRating?.coerceIn(0, 5),
        tag = rule.tag?.trim()?.ifEmpty { null },
        colorLabel = rule.colorLabel?.trim()?.lowercase()
            ?.takeIf { it in COLOR_LABELS },
        tagsAll = rule.tagsAll.map { it.trim() }.filter { it.isNotEmpty() },
        tagsAny = rule.tagsAny.map { it.trim() }.filter { it.isNotEmpty() },
        tagsNone = rule.tagsNone.map { it.trim() }.filter { it.isNotEmpty() },
        albumId = rule.albumId, rootId = rule.rootId,
        ext = rule.ext?.trim()?.trimStart('.')?.lowercase()?.ifEmpty { null },
        minSizeBytes = rule.minSizeBytes, maxSizeBytes = rule.maxSizeBytes,
        takenFromMs = rule.takenFromMs, takenToMs = rule.takenToMs,
        folderPrefix = rule.folderPrefix?.trim()?.ifEmpty { null },
        sort = rule.sort, layout = rule.layout,
    )

    /** Saves by name: an existing folder with the same name is updated. */
    override fun saveSmartFolder(name: String, rule: SmartRule): SmartFolder = lock.withLock {
        val cleanName = name.trim()
        require(cleanName.isNotEmpty()) { "smart folder name must not be blank" }
        val ruleJson = encodeSmartRule(rule)
        val now = System.currentTimeMillis()
        val existingId = queryOne(
            "SELECT id FROM smart_folders WHERE library_id=1 AND name=?", listOf(cleanName),
        ) { it.getLong(0) }
        val id = if (existingId != null) {
            exec("UPDATE smart_folders SET rule_json=?, updated_at=? WHERE id=?", ruleJson, now, existingId)
            existingId
        } else {
            insert(
                """INSERT INTO smart_folders(library_id, name, rule_json, created_at, updated_at)
                   VALUES(1, ?, ?, ?, ?)""",
                cleanName, ruleJson, now, now,
            )
        }
        bump()
        val normalized = normalizeRule(rule)
        SmartFolder(id, cleanName, ruleJson, normalized.sort, normalized.layout)
    }

    override fun deleteSmartFolder(id: Long) {
        lock.withLock {
            exec("DELETE FROM smart_folders WHERE id=?", id)
            bump()
        }
    }

    private fun ruleToFilter(rule: SmartRule, limit: Int, offset: Int): AssetFilter {
        val normalized = normalizeRule(rule)
        val resolvedRootId = normalized.rootId ?: normalized.rootName?.let { name ->
            lock.withLock {
                queryOne(
                    "SELECT id FROM roots WHERE library_id=1 AND display_name=? COLLATE NOCASE",
                    listOf(name),
                ) { it.getLong(0) }
            }
        }
        return AssetFilter(
            query = normalized.query,
            mediaType = normalized.mediaType,
            favoriteOnly = normalized.favoriteOnly,
            minRating = normalized.minRating,
            maxRating = normalized.maxRating,
            tag = normalized.tag,
            tagsAll = normalized.tagsAll,
            tagsAny = normalized.tagsAny,
            tagsNone = normalized.tagsNone,
            rootId = resolvedRootId,
            albumId = normalized.albumId,
            albumName = normalized.albumName,
            colorLabel = normalized.colorLabel,
            ext = normalized.ext,
            minSizeBytes = normalized.minSizeBytes,
            maxSizeBytes = normalized.maxSizeBytes,
            takenFromMs = normalized.takenFromMs,
            takenToMs = normalized.takenToMs,
            folderPrefix = normalized.folderPrefix,
            sort = normalized.sort,
            limit = limit,
            offset = offset,
        )
    }

    override fun smartFolderAssets(id: Long): List<Asset> {
        val rule = smartRule(id) ?: return emptyList()
        return assets(ruleToFilter(rule, 0, 0))
    }

    // ------------------------------------------------------------------
    // File operations (trash / move / rename), recorded and undoable
    // ------------------------------------------------------------------

    private fun fileStateJson(asset: Asset): JsonObject = buildJsonObject {
        put("path", asset.absolutePath)
        put("rootId", asset.rootId)
        put("relPath", asset.relPath)
        put("fileName", asset.fileName)
        put("ext", asset.ext)
        put("mediaType", asset.mediaType)
        put("status", asset.status)
    }

    /** exec + affected-row count (SQLite changes()). Caller holds lock. */
    private fun execCount(sql: String, vararg args: Any?): Int {
        exec(sql, *args)
        return queryOne("SELECT changes()") { it.getInt(0) } ?: 0
    }

    /**
     * Operation journal helpers (audit #2): the operation row and its
     * items are persisted as 'pending' BEFORE any file is touched, each
     * item is then updated to done/skipped/failed as its file operation
     * completes, and the operation is finalised last. File IO happens
     * outside the DB lock/transaction, so a crash or a slow batch trash
     * never leaves the DB claiming work that did not happen, and other
     * operations are not blocked behind file IO.
     */
    private fun beginOperation(
        kind: String, actor: String, summary: String, items: List<OpItem>,
    ): Long = lock.withLock {
        tx {
            recordOperation(
                kind, actor, summary,
                items.map { it.copy(itemStatus = "pending") },
                status = "pending",
            )
        }
    }

    private fun updateOperationItem(opId: Long, item: OpItem, itemStatus: String) {
        lock.withLock {
            exec(
                """UPDATE operation_items SET before_json=?, after_json=?, item_status=?
                   WHERE operation_id=? AND asset_id=?""",
                item.before.toString(), item.after.toString(), itemStatus,
                opId, item.assetId,
            )
        }
    }

    private fun finishOperation(opId: Long, status: String, summary: String) {
        lock.withLock {
            exec(
                "UPDATE operations SET status=?, summary=? WHERE id=?",
                status, summary, opId,
            )
            bump()
        }
    }

    private fun operationRecord(opId: Long): OperationRecord =
        lock.withLock { operationByIdLocked(opId)!! }

    private fun currentAsset(assetId: Long): Asset? =
        lock.withLock { assetsByIdsLocked(listOf(assetId)).firstOrNull() }

    // File operations hold scanLock for their whole duration so a
    // watcher-triggered scan cannot observe intermediate states (e.g. the
    // temp name of a case-only rename on Windows) and rewrite rows
    // underneath the operation. DB lock is still released during IO.
    override fun trashAssets(assetIds: Collection<Long>, actor: String): OperationRecord =
        scanLock.withLock { trashAssetsLocked(assetIds, actor) }

    private fun trashAssetsLocked(assetIds: Collection<Long>, actor: String): OperationRecord {
        val assets = lock.withLock { assetsByIdsLocked(assetIds) }
        val planned = assets.map { asset ->
            OpItem(
                asset.id, fileStateJson(asset),
                buildJsonObject {
                    put("path", asset.absolutePath)
                    put("status", "trashed")
                },
            )
        }
        val opId = beginOperation(
            "trash", actor, "将 ${assets.size} 个素材移入回收站（进行中）", planned,
        )
        var trashed = 0
        var skipped = 0
        for (asset in assets) {
            val current = currentAsset(asset.id)
            val before = current?.let { fileStateJson(it) } ?: fileStateJson(asset)
            var itemStatus = "skipped"
            var after = buildJsonObject {
                put("path", current?.absolutePath ?: asset.absolutePath)
                put("status", current?.status ?: asset.status)
                put("skipped", true)
            }
            if (current != null && current.status == "active") {
                val source = Path.of(current.absolutePath)
                // File IO outside the lock (#2).
                val result = if (Files.exists(source)) {
                    try { Trash.trashFile(source, dataDir) } catch (e: Exception) { null }
                } else {
                    null
                }
                if (result != null) {
                    val updated = lock.withLock {
                        execCount(
                            """UPDATE assets SET status='trashed', updated_at=?
                               WHERE id=? AND status='active'""",
                            System.currentTimeMillis(), asset.id,
                        )
                    }
                    if (updated > 0) {
                        itemStatus = "done"
                        after = buildJsonObject {
                            put("path", current.absolutePath)
                            put("status", "trashed")
                            put("trashPath", result.trashedPath)
                            put("trashInfoPath", result.infoPath)
                            put("mechanism", result.mechanism)
                        }
                        trashed++
                    } else {
                        // Row changed under us: put the file back.
                        try { Trash.restoreFile(source, result) } catch (e: Exception) {}
                        itemStatus = "failed"
                    }
                }
            }
            if (itemStatus != "done") skipped++
            updateOperationItem(opId, OpItem(asset.id, before, after), itemStatus)
            _events.tryEmit(LibraryEvent.AssetDeleted(asset.id))
        }
        val status = when {
            assets.isEmpty() || trashed == assets.size -> "done"
            trashed == 0 -> "failed"
            else -> "partial"
        }
        val summary = "将 $trashed 个素材移入回收站" +
            if (skipped > 0) "（跳过 $skipped 个）" else ""
        finishOperation(opId, status, summary)
        return operationRecord(opId)
    }

    override fun moveAssets(
        assetIds: Collection<Long>, targetDir: Path, actor: String,
    ): OperationRecord = scanLock.withLock { moveAssetsLocked(assetIds, targetDir, actor) }

    private fun moveAssetsLocked(
        assetIds: Collection<Long>, targetDir: Path, actor: String,
    ): OperationRecord {
        val target = targetDir.toAbsolutePath().normalize()
        guardInternalDir(target, "移动目标")
        try {
            Files.createDirectories(target)
        } catch (e: Exception) {
            // Per-item checks below will report the failures.
        }
        val assets = lock.withLock { assetsByIdsLocked(assetIds) }
        val allRoots = lock.withLock {
            rootsLocked().map { it.id to Path.of(it.absPath).toAbsolutePath().normalize() }
        }
        // Longest matching root wins (roots no longer nest, but legacy
        // libraries may still contain nested roots).
        val targetRoot = allRoots
            .filter { target.startsWith(it.second) }
            .maxByOrNull { it.second.nameCount }
        val planned = assets.map { asset ->
            OpItem(
                asset.id, fileStateJson(asset),
                buildJsonObject {
                    put("path", target.resolve(asset.fileName).toString())
                    put("status", "active")
                },
            )
        }
        val opId = beginOperation(
            "move", actor, "移动 ${assets.size} 个素材到 $target（进行中）", planned,
        )
        var moved = 0
        var skipped = 0
        var leftIndex = 0
        for (asset in assets) {
            val current = currentAsset(asset.id)
            val before = current?.let { fileStateJson(it) } ?: fileStateJson(asset)
            var itemStatus = "skipped"
            var after = buildJsonObject {
                put("path", current?.absolutePath ?: asset.absolutePath)
                put("status", current?.status ?: asset.status)
                put("skipped", true)
            }
            if (current != null && current.status == "active") {
                val source = Path.of(current.absolutePath)
                val dest = target.resolve(current.fileName)
                val newRel = targetRoot?.let {
                    it.second.relativize(dest).toString().replace('\\', '/')
                }
                val dbConflict = if (targetRoot != null && newRel != null) {
                    lock.withLock {
                        queryOne(
                            """SELECT COUNT(*) FROM assets
                               WHERE root_id=? AND rel_path=? COLLATE NOCASE AND id<>?""",
                            listOf(targetRoot.first, newRel, asset.id),
                        ) { it.getInt(0) }?.let { it > 0 } ?: false
                    }
                } else {
                    false
                }
                val canMove = Files.exists(source) && !Files.exists(dest) &&
                    dest.toString() != source.toString() && !dbConflict
                var done = false
                if (canMove) {
                    try {
                        Trash.moveFile(source, dest) // outside the lock (#2)
                        done = true
                    } catch (e: Exception) {
                        done = false
                    }
                }
                if (done) {
                    val updated = lock.withLock {
                        val n = if (targetRoot != null && newRel != null) {
                            execCount(
                                """UPDATE assets SET root_id=?, rel_path=?, status='active',
                                     updated_at=? WHERE id=? AND root_id=? AND rel_path=?
                                     AND status='active'""",
                                targetRoot.first, newRel, System.currentTimeMillis(),
                                asset.id, current.rootId, current.relPath,
                            )
                        } else {
                            execCount(
                                """UPDATE assets SET status='missing', updated_at=?
                                   WHERE id=? AND root_id=? AND rel_path=?
                                     AND status='active'""",
                                System.currentTimeMillis(), asset.id,
                                current.rootId, current.relPath,
                            )
                        }
                        if (n > 0 && targetRoot != null) refreshFts(asset.id)
                        n
                    }
                    if (updated > 0) {
                        itemStatus = "done"
                        moved++
                        after = if (targetRoot != null && newRel != null) {
                            buildJsonObject {
                                put("path", dest.toString())
                                put("rootId", targetRoot.first)
                                put("relPath", newRel)
                                put("fileName", current.fileName)
                                put("status", "active")
                            }
                        } else {
                            leftIndex++
                            buildJsonObject {
                                put("path", dest.toString())
                                put("rootId", current.rootId)
                                put("relPath", current.relPath)
                                put("fileName", current.fileName)
                                put("status", "missing")
                                put("leftIndex", true)
                            }
                        }
                    } else {
                        // DB row moved under us: move the file back.
                        try { Trash.moveFile(dest, source) } catch (e: Exception) {}
                        itemStatus = "failed"
                    }
                }
            }
            if (itemStatus != "done") skipped++
            updateOperationItem(opId, OpItem(asset.id, before, after), itemStatus)
        }
        val status = when {
            assets.isEmpty() || moved == assets.size -> "done"
            moved == 0 -> "failed"
            else -> "partial"
        }
        val summary = buildString {
            append("移动 $moved 个素材到 $target")
            if (leftIndex > 0) append("（$leftIndex 个移出根目录，脱离索引）")
            if (skipped > 0) append("（跳过 $skipped 个：重名或源不存在）")
        }
        finishOperation(opId, status, summary)
        return operationRecord(opId)
    }

    /**
     * Rename validation (audit #16): extension must not change (renaming
     * a.jpg to a.png/a.txt would desync media type and break decoders),
     * no trailing dot/space (Windows strips them silently), no reserved
     * device names, no path separators or illegal characters.
     * Returns an error message, or null when valid.
     */
    private fun renameError(asset: Asset, rawName: String): String? {
        if (rawName.isEmpty()) return "名称为空"
        if (rawName != rawName.trim()) return "名称首尾不能有空格"
        if (rawName.endsWith(".") || rawName.endsWith(" ")) {
            return "名称不能以点或空格结尾"
        }
        if (rawName == "." || rawName == "..") return "名称无效"
        if (rawName.any { it in "/\\<>:\"|?*" || it.code < 0x20 }) {
            return "名称含非法字符"
        }
        if (rawName.toByteArray(Charsets.UTF_8).size > 255) return "名称过长"
        val stem = rawName.substringBeforeLast('.', rawName)
        if (stem.isEmpty() || stem.endsWith(".") || stem.endsWith(" ")) {
            return "名称无效"
        }
        if (stem.uppercase() in WINDOWS_RESERVED_NAMES) return "名称为系统保留名"
        val newExt = MediaTypes.extensionOf(rawName)
        if (!newExt.equals(asset.ext, ignoreCase = true)) {
            return "不能修改扩展名（.${asset.ext}）"
        }
        return null
    }

    override fun renameAssets(newNames: Map<Long, String>, actor: String): OperationRecord =
        scanLock.withLock { renameAssetsLocked(newNames, actor) }

    private fun renameAssetsLocked(newNames: Map<Long, String>, actor: String): OperationRecord {
        val assets = lock.withLock { assetsByIdsLocked(newNames.keys) }
        val planned = assets.map { asset ->
            OpItem(
                asset.id, fileStateJson(asset),
                buildJsonObject {
                    put("path", asset.absolutePath)
                    put("status", "active")
                },
            )
        }
        val opId = beginOperation(
            "rename", actor, "重命名 ${assets.size} 个素材（进行中）", planned,
        )
        var renamed = 0
        var skipped = 0
        var lastError: String? = null
        for (asset in assets) {
            val current = currentAsset(asset.id)
            val before = current?.let { fileStateJson(it) } ?: fileStateJson(asset)
            val rawName = newNames[asset.id].orEmpty()
            var itemStatus = "skipped"
            var after = buildJsonObject {
                put("path", current?.absolutePath ?: asset.absolutePath)
                put("status", current?.status ?: asset.status)
                put("skipped", true)
            }
            if (current != null && current.status == "active" &&
                renameError(current, rawName) == null
            ) {
                val newName = rawName
                val source = Path.of(current.absolutePath)
                val dest = source.resolveSibling(newName)
                val newExt = MediaTypes.extensionOf(newName)
                val parentRel = current.relPath.substringBeforeLast('/', "")
                val newRel = if (parentRel.isEmpty()) newName else "$parentRel/$newName"
                val caseOnly = newName.equals(current.fileName, ignoreCase = true) &&
                    newName != current.fileName
                val dbConflict = lock.withLock {
                    queryOne(
                        """SELECT COUNT(*) FROM assets
                           WHERE root_id=? AND rel_path=? COLLATE NOCASE AND id<>?""",
                        listOf(current.rootId, newRel, asset.id),
                    ) { it.getInt(0) }?.let { it > 0 } ?: false
                }
                // Case-only rename: dest "exists" on case-insensitive
                // filesystems because it is the same file (#16).
                val destOccupied = Files.exists(dest) && !caseOnly
                val canRename = Files.exists(source) && !destOccupied &&
                    newName != current.fileName && !dbConflict
                if (!canRename) {
                    lastError = "canRename=false exists=${Files.exists(source)} " +
                        "destOccupied=$destOccupied dbConflict=$dbConflict " +
                        "current=${current.fileName} new=$newName"
                }
                var done = false
                if (canRename) {
                    try {
                        if (caseOnly) {
                            // Two-step via a temp name so case-insensitive
                            // filesystems actually record the new casing.
                            val tmp = source.resolveSibling(
                                ".reelisle-rename-${java.util.UUID.randomUUID()}-$newName",
                            )
                            Trash.moveFile(source, tmp)
                            try {
                                Trash.moveFile(tmp, dest)
                            } catch (e: Exception) {
                                try { Trash.moveFile(tmp, source) } catch (ignored: Exception) {}
                                throw e
                            }
                        } else {
                            Trash.moveFile(source, dest)
                        }
                        done = true
                    } catch (e: Exception) {
                        done = false
                        lastError = "${e.javaClass.simpleName}: ${e.message}"
                    }
                }
                if (done) {
                    val newMediaType = MediaTypes.mediaTypeOf(newExt) ?: current.mediaType
                    val updated = lock.withLock {
                        val n = execCount(
                            """UPDATE assets SET rel_path=?, file_name=?, ext=?, media_type=?,
                                 updated_at=? WHERE id=? AND root_id=? AND rel_path=?
                                 AND status='active'""",
                            newRel, newName, newExt, newMediaType,
                            System.currentTimeMillis(), asset.id,
                            current.rootId, current.relPath,
                        )
                        if (n > 0) refreshFts(asset.id)
                        n
                    }
                    if (updated > 0) {
                        itemStatus = "done"
                        renamed++
                        after = buildJsonObject {
                            put("path", dest.toString())
                            put("rootId", current.rootId)
                            put("relPath", newRel)
                            put("fileName", newName)
                            put("ext", newExt)
                            put("mediaType", newMediaType)
                            put("status", "active")
                        }
                    } else {
                        try { Trash.moveFile(dest, source) } catch (e: Exception) {}
                        itemStatus = "failed"
                    }
                }
            }
            if (itemStatus != "done") skipped++
            updateOperationItem(opId, OpItem(asset.id, before, after), itemStatus)
        }
        val status = when {
            assets.isEmpty() || renamed == assets.size -> "done"
            renamed == 0 -> "failed"
            else -> "partial"
        }
        val summary = "重命名 $renamed 个素材" +
            if (skipped > 0) "（跳过 $skipped 个：冲突或名称无效" +
                (lastError?.let { "；$it" } ?: "") + "）" else ""
        finishOperation(opId, status, summary)
        return operationRecord(opId)
    }

    // ------------------------------------------------------------------
    // Undo
    // ------------------------------------------------------------------

    private fun JsonObject.str(key: String): String? =
        this[key]?.jsonPrimitive?.contentOrNull

    private fun JsonObject.long(key: String): Long? =
        this[key]?.jsonPrimitive?.longOrNull

    private fun JsonObject.bool(key: String): Boolean? =
        this[key]?.jsonPrimitive?.booleanOrNull

    private fun parseJsonObject(text: String?): JsonObject =
        try {
            if (text.isNullOrBlank()) JsonObject(emptyMap())
            else Json.parseToJsonElement(text).jsonObject
        } catch (e: Exception) {
            JsonObject(emptyMap())
        }

    /**
     * Rolls back tag/favorite/rating/color/import/trash/move/rename
     * operations from their recorded before/after JSON.
     *
     * Audit #8/#25: each item carries its own state — items already
     * undone are skipped (partial undo is safely retryable), an item is
     * only undone when the current value still equals the recorded
     * `after` value (a later edit makes it a conflict instead of being
     * silently overwritten), file restores check DB path conflicts
     * before moving anything, and a missing asset row (e.g. its root
     * was removed) is a failure, never a false success. File IO happens
     * outside the DB lock, one item at a time.
     * Returns true only when every item is undone (or was a no-op).
     */
    override fun undoOperation(operationId: Long): Boolean =
        scanLock.withLock { undoOperationLocked(operationId) }

    private fun undoOperationLocked(operationId: Long): Boolean {
        data class UndoRow(
            val assetId: Long, val before: JsonObject,
            val after: JsonObject, val itemStatus: String,
        )
        val loaded = lock.withLock {
            val op = queryOne(
                "SELECT kind, status FROM operations WHERE id=?", listOf(operationId),
            ) { it.getText(0) to it.getText(1) } ?: return false
            val (kind, opStatus) = op
            if (opStatus == "undone" || opStatus == "pending") return false
            if (kind !in setOf(
                    "tag", "favorite", "rating", "color",
                    "trash", "move", "rename", "import",
                    "album", "caption", "taken", "dup_merge_meta",
                )
            ) {
                return false
            }
            val items = query(
                """SELECT asset_id, before_json, after_json, item_status
                   FROM operation_items WHERE operation_id=? ORDER BY asset_id""",
                listOf(operationId),
            ) { stmt ->
                UndoRow(
                    stmt.getLong(0),
                    parseJsonObject(stmt.textOrNull(1)),
                    parseJsonObject(stmt.textOrNull(2)),
                    stmt.textOrNull(3) ?: "done",
                )
            }
            kind to items
        }
        val (kind, items) = loaded
        var succeeded = 0
        var failed = 0
        for (item in items) {
            when (item.itemStatus) {
                // Already undone, skipped, or the original item failed
                // and was rolled back: nothing to undo.
                "undone", "skipped", "failed" -> succeeded++
                "pending" -> {
                    // Crashed mid-operation: state unknown, report
                    // failure instead of a false success.
                    if (item.after.bool("skipped") == true) succeeded++ else failed++
                }
                else -> {
                    val outcome = try {
                        undoItem(kind, item.assetId, item.before, item.after)
                    } catch (e: Exception) {
                        "failed"
                    }
                    lock.withLock {
                        exec(
                            """UPDATE operation_items SET item_status=?
                               WHERE operation_id=? AND asset_id=?""",
                            // 'undo_failed' (retryable) vs original 'failed'
                            if (outcome == "failed") "undo_failed" else outcome,
                            operationId, item.assetId,
                        )
                    }
                    if (outcome == "undone") succeeded++ else failed++
                }
            }
        }
        val newStatus = when {
            failed == 0 -> "undone"
            succeeded == 0 -> "failed"
            else -> "partial"
        }
        lock.withLock {
            exec(
                "UPDATE operations SET status=?, undone_at=? WHERE id=?",
                newStatus,
                if (newStatus == "undone") System.currentTimeMillis() else null,
                operationId,
            )
            bump()
        }
        return failed == 0
    }

    /**
     * Undo one item; returns "undone" | "conflict" | "failed".
     * Verifies current state still equals `after` before reverting.
     */
    private fun undoItem(
        kind: String, assetId: Long, before: JsonObject, after: JsonObject,
    ): String {
        val now = System.currentTimeMillis()
        val current = currentAsset(assetId) ?: return "failed" // #25 row gone
        return when (kind) {
            "tag" -> {
                val afterTags = after["tags"]?.jsonArray
                    ?.mapNotNull { it.jsonPrimitive.contentOrNull } ?: emptyList()
                if (current.tags.map { it.lowercase() }.toSet() !=
                    afterTags.map { it.lowercase() }.toSet()
                ) {
                    "conflict"
                } else {
                    val tags = before["tags"]?.jsonArray
                        ?.mapNotNull { it.jsonPrimitive.contentOrNull } ?: emptyList()
                    lock.withLock { tx { setAssetTagsExactLocked(assetId, tags) } }
                    "undone"
                }
            }
            "favorite" -> {
                if (current.favorite != (after.bool("favorite") ?: false)) {
                    "conflict"
                } else {
                    val n = lock.withLock {
                        execCount(
                            "UPDATE assets SET favorite=?, updated_at=? WHERE id=?",
                            before.bool("favorite") ?: false, now, assetId,
                        )
                    }
                    if (n > 0) "undone" else "failed"
                }
            }
            "rating" -> {
                if (current.rating != (after.long("rating") ?: 0L).toInt()) {
                    "conflict"
                } else {
                    val n = lock.withLock {
                        execCount(
                            "UPDATE assets SET rating=?, updated_at=? WHERE id=?",
                            (before.long("rating") ?: 0L).toInt().coerceIn(0, 5),
                            now, assetId,
                        )
                    }
                    if (n > 0) "undone" else "failed"
                }
            }
            "color" -> {
                if (current.colorLabel != after.str("colorLabel")) {
                    "conflict"
                } else {
                    val n = lock.withLock {
                        execCount(
                            "UPDATE assets SET color_label=?, updated_at=? WHERE id=?",
                            before.str("colorLabel"), now, assetId,
                        )
                    }
                    if (n > 0) "undone" else "failed"
                }
            }
            "import" -> {
                // #7: import undo restores tags+rating+favorite+color,
                // only where they still hold the imported values.
                val afterTags = after["tags"]?.jsonArray
                    ?.mapNotNull { it.jsonPrimitive.contentOrNull } ?: emptyList()
                val conflict =
                    current.tags.map { it.lowercase() }.toSet() !=
                        afterTags.map { it.lowercase() }.toSet() ||
                        current.rating != (after.long("rating") ?: 0L).toInt() ||
                        current.favorite != (after.bool("favorite") ?: false) ||
                        current.colorLabel != after.str("colorLabel") ||
                        (after.containsKey("caption") && current.caption != after.str("caption")) ||
                        (after.containsKey("takenAtOverrideMs") &&
                            current.takenAtOverrideMs != after.long("takenAtOverrideMs"))
                if (conflict) {
                    "conflict"
                } else {
                    val tags = before["tags"]?.jsonArray
                        ?.mapNotNull { it.jsonPrimitive.contentOrNull } ?: emptyList()
                    lock.withLock {
                        tx {
                            setAssetTagsExactLocked(assetId, tags)
                            exec(
                                """UPDATE assets SET rating=?, favorite=?,
                                     color_label=?, updated_at=? WHERE id=?""",
                                (before.long("rating") ?: 0L).toInt().coerceIn(0, 5),
                                before.bool("favorite") ?: false,
                                before.str("colorLabel"), now, assetId,
                            )
                            if (before.containsKey("caption")) {
                                exec(
                                    """INSERT INTO asset_user_meta(asset_id, caption, taken_at_override_ms, updated_at)
                                       VALUES(?, ?, ?, ?)
                                       ON CONFLICT(asset_id) DO UPDATE SET
                                         caption=excluded.caption,
                                         taken_at_override_ms=excluded.taken_at_override_ms,
                                         updated_at=excluded.updated_at""",
                                    assetId, before.str("caption"),
                                    before.long("takenAtOverrideMs"), now,
                                )
                                refreshFts(assetId)
                            }
                        }
                    }
                    "undone"
                }
            }
            "album" -> {
                val afterIds = after["albums"]?.jsonArray
                    ?.mapNotNull { it.jsonPrimitive.longOrNull } ?: emptyList()
                val currentIds = lock.withLock { albumIdsForAsset(assetId) }
                if (currentIds.sorted() != afterIds.sorted()) {
                    "conflict"
                } else {
                    val beforeIds = before["albums"]?.jsonArray
                        ?.mapNotNull { it.jsonPrimitive.longOrNull } ?: emptyList()
                    lock.withLock {
                        tx {
                            exec("DELETE FROM album_assets WHERE asset_id=?", assetId)
                            for (albumId in beforeIds) {
                                exec(
                                    """INSERT OR IGNORE INTO album_assets(album_id, asset_id, position, added_at)
                                       VALUES(?, ?, 0, ?)""",
                                    albumId, assetId, now,
                                )
                            }
                        }
                    }
                    "undone"
                }
            }
            "caption", "taken" -> {
                val afterCaption = after.str("caption")
                val afterTaken = after.long("takenAtOverrideMs")
                if (current.caption != afterCaption ||
                    current.takenAtOverrideMs != afterTaken
                ) {
                    "conflict"
                } else {
                    lock.withLock {
                        exec(
                            """INSERT INTO asset_user_meta(asset_id, caption, taken_at_override_ms, updated_at)
                               VALUES(?, ?, ?, ?)
                               ON CONFLICT(asset_id) DO UPDATE SET
                                 caption=excluded.caption,
                                 taken_at_override_ms=excluded.taken_at_override_ms,
                                 updated_at=excluded.updated_at""",
                            assetId, before.str("caption"),
                            before.long("takenAtOverrideMs"), now,
                        )
                        refreshFts(assetId)
                    }
                    "undone"
                }
            }
            "dup_merge_meta" -> {
                val afterTags = after["tags"]?.jsonArray
                    ?.mapNotNull { it.jsonPrimitive.contentOrNull } ?: emptyList()
                val conflict =
                    current.tags.map { it.lowercase() }.toSet() !=
                        afterTags.map { it.lowercase() }.toSet() ||
                        current.rating != (after.long("rating") ?: 0L).toInt() ||
                        current.favorite != (after.bool("favorite") ?: false) ||
                        current.colorLabel != after.str("colorLabel") ||
                        (after.containsKey("caption") && current.caption != after.str("caption")) ||
                        (after.containsKey("takenAtOverrideMs") &&
                            current.takenAtOverrideMs != after.long("takenAtOverrideMs")) ||
                        current.caption != after.str("caption")
                if (conflict) {
                    "conflict"
                } else {
                    val tags = before["tags"]?.jsonArray
                        ?.mapNotNull { it.jsonPrimitive.contentOrNull } ?: emptyList()
                    val beforeAlbums = before["albums"]?.jsonArray
                        ?.mapNotNull { it.jsonPrimitive.longOrNull } ?: emptyList()
                    lock.withLock {
                        tx {
                            setAssetTagsExactLocked(assetId, tags)
                            exec(
                                """UPDATE assets SET rating=?, favorite=?, color_label=?,
                                     updated_at=? WHERE id=?""",
                                (before.long("rating") ?: 0L).toInt().coerceIn(0, 5),
                                before.bool("favorite") ?: false,
                                before.str("colorLabel"), now, assetId,
                            )
                            exec(
                                """INSERT INTO asset_user_meta(asset_id, caption, taken_at_override_ms, updated_at)
                                   VALUES(?, ?, ?, ?)
                                   ON CONFLICT(asset_id) DO UPDATE SET caption=excluded.caption,
                                     updated_at=excluded.updated_at""",
                                assetId, before.str("caption"),
                                current.takenAtOverrideMs, now,
                            )
                            exec("DELETE FROM album_assets WHERE asset_id=?", assetId)
                            for (albumId in beforeAlbums) {
                                exec(
                                    """INSERT OR IGNORE INTO album_assets(album_id, asset_id, position, added_at)
                                       VALUES(?, ?, 0, ?)""",
                                    albumId, assetId, now,
                                )
                            }
                            refreshFts(assetId)
                        }
                    }
                    "undone"
                }
            }
            "trash" -> {
                if (after.bool("skipped") == true) {
                    "undone"
                } else if (current.status != "trashed") {
                    "conflict" // status changed since the trash
                } else {
                    val original = before.str("path")?.let { Path.of(it) }
                        ?: return "failed"
                    if (Files.exists(original)) return "conflict"
                    val restored = Trash.restoreFile(
                        original,
                        TrashResult(
                            trashedPath = after.str("trashPath"),
                            infoPath = after.str("trashInfoPath"),
                            mechanism = after.str("mechanism") ?: "app-trash",
                        ),
                    )
                    if (!restored) {
                        "failed"
                    } else {
                        val n = lock.withLock {
                            execCount(
                                """UPDATE assets SET status=?, updated_at=?
                                   WHERE id=? AND status='trashed'""",
                                before.str("status") ?: "active", now, assetId,
                            )
                        }
                        if (n > 0) {
                            "undone"
                        } else {
                            // Row changed: re-trash to avoid divergence.
                            try { Trash.trashFile(original, dataDir) } catch (e: Exception) {}
                            "failed"
                        }
                    }
                }
            }
            "move", "rename" -> {
                if (after.bool("skipped") == true) {
                    "undone"
                } else {
                    val from = after.str("path")?.let { Path.of(it) }
                        ?: return "failed"
                    val to = before.str("path")?.let { Path.of(it) }
                        ?: return "failed"
                    // Current DB state must still be the after state.
                    val afterRel = after.str("relPath")
                    val afterRoot = after.long("rootId")
                    val leftIndex = after.bool("leftIndex") == true
                    val stateMatches = if (leftIndex) {
                        current.status == "missing" &&
                            current.rootId == (before.long("rootId") ?: current.rootId) &&
                            current.relPath == before.str("relPath")
                    } else {
                        current.status == "active" &&
                            (afterRel == null || current.relPath == afterRel) &&
                            (afterRoot == null || current.rootId == afterRoot)
                    }
                    if (!stateMatches) return "conflict"
                    // Path.equals is case-insensitive on Windows: a
                    // case-only rename back must not look like a no-op.
                    if (from.toString() == to.toString()) return "undone"
                    // #8: DB conflict at the destination checked BEFORE
                    // moving the file back.
                    val beforeRoot = before.long("rootId")
                    val beforeRel = before.str("relPath")
                    if (beforeRoot != null && beforeRel != null) {
                        val conflict = lock.withLock {
                            val rootExists = (queryOne(
                                "SELECT COUNT(*) FROM roots WHERE id=?",
                                listOf(beforeRoot),
                            ) { it.getInt(0) } ?: 0) > 0
                            if (!rootExists) {
                                true
                            } else {
                                (queryOne(
                                    """SELECT COUNT(*) FROM assets
                                       WHERE root_id=? AND rel_path=? COLLATE NOCASE
                                         AND id<>?""",
                                    listOf(beforeRoot, beforeRel, assetId),
                                ) { it.getInt(0) } ?: 0) > 0
                            }
                        }
                        if (conflict) return "conflict"
                    }
                    val caseOnlyBack = from.parent == to.parent &&
                        from.fileName.toString()
                            .equals(to.fileName.toString(), ignoreCase = true)
                    if (!Files.exists(from)) return "failed"
                    if (Files.exists(to) && !caseOnlyBack) return "conflict"
                    try {
                        to.parent?.let { Files.createDirectories(it) }
                        if (caseOnlyBack && from.toString() != to.toString()) {
                            val tmp = from.resolveSibling(
                                ".reelisle-rename-${java.util.UUID.randomUUID()}-${to.fileName}",
                            )
                            Trash.moveFile(from, tmp)
                            try {
                                Trash.moveFile(tmp, to)
                            } catch (e: Exception) {
                                try { Trash.moveFile(tmp, from) } catch (ignored: Exception) {}
                                throw e
                            }
                        } else {
                            Trash.moveFile(from, to)
                        }
                    } catch (e: Exception) {
                        return "failed"
                    }
                    val n = lock.withLock {
                        val count = execCount(
                            """UPDATE assets SET root_id=?, rel_path=?, file_name=?, ext=?,
                                 media_type=?, status=?, updated_at=? WHERE id=?""",
                            before.long("rootId") ?: current.rootId,
                            before.str("relPath") ?: current.relPath,
                            before.str("fileName") ?: current.fileName,
                            before.str("ext") ?: current.ext,
                            before.str("mediaType") ?: current.mediaType,
                            before.str("status") ?: "active",
                            now, assetId,
                        )
                        if (count > 0) refreshFts(assetId)
                        count
                    }
                    if (n > 0) {
                        "undone"
                    } else {
                        try { Trash.moveFile(to, from) } catch (e: Exception) {}
                        "failed"
                    }
                }
            }
            else -> "failed"
        }
    }

    // ------------------------------------------------------------------
    // Duplicates
    // ------------------------------------------------------------------

    /**
     * Computes missing sha256/pHash. Audit #9/#24: the file is stat'ed
     * before and after hashing and the result is written with a
     * conditional UPDATE keyed on the size+mtime the hash was computed
     * from, so a file replaced mid-hash never gets the old content's
     * hash. Failures are recorded with exponential backoff
     * (hash_failures/hash_retry_at) instead of being retried on every
     * run; near-uniform images legitimately have no pHash and are
     * marked with the sentinel 'none' so they are not recomputed.
     */
    override fun computeHashes(onProgress: (done: Int, total: Int) -> Unit) {
        val nowMs = System.currentTimeMillis()
        val pending = lock.withLock {
            query(
                "SELECT $assetColumns $assetFrom WHERE a.status='active' " +
                    "AND (a.sha256 IS NULL OR a.phash IS NULL) " +
                    "AND (a.hash_retry_at IS NULL OR a.hash_retry_at<=?) " +
                    "GROUP BY a.id ORDER BY a.id",
                listOf(nowMs),
            ) { mapAsset(it) }
        }
        var updated = 0
        hashCancelled = false
        for ((index, asset) in pending.withIndex()) {
            if (hashCancelled) break
            val source = Path.of(asset.absolutePath)
            var sha = asset.sha256
            var phash = asset.phash
            var failed = false
            // Stat before hashing (#9).
            val beforeStat = try {
                if (Files.isRegularFile(source)) {
                    Files.size(source) to Files.getLastModifiedTime(source).toMillis()
                } else {
                    null
                }
            } catch (e: Exception) {
                null
            }
            if (beforeStat == null) {
                failed = true
            } else {
                if (sha == null) {
                    sha = Hashing.sha256File(source)
                    if (sha == null) failed = true
                }
                if (phash == null && !failed) {
                    phash = if (asset.mediaType == "video") {
                        thumbnailPath(asset, 256)?.let { Hashing.phashImageFile(it) }
                    } else {
                        Hashing.phashImageFile(source)
                            ?: thumbnailPath(asset, 256)?.let { Hashing.phashImageFile(it) }
                    }
                    // 'none' = computed, but image is near-uniform (#11)
                    // or undecodable; don't recompute every run. A later
                    // content change clears phash via scan invalidation.
                    if (phash == null) phash = PHASH_NONE
                }
                // Stat after hashing: changed under us -> discard (#9).
                val afterStat = try {
                    Files.size(source) to Files.getLastModifiedTime(source).toMillis()
                } catch (e: Exception) {
                    null
                }
                if (afterStat != beforeStat) {
                    failed = true
                    sha = asset.sha256
                    phash = asset.phash
                }
            }
            if (failed) {
                lock.withLock {
                    // Exponential backoff: 1h, 2h, 4h, ... capped at 7d.
                    val failures = (queryOne(
                        "SELECT hash_failures FROM assets WHERE id=?",
                        listOf(asset.id),
                    ) { it.getInt(0) } ?: 0) + 1
                    val backoffMs = minOf(
                        7L * 24 * 3600 * 1000,
                        3600_000L shl minOf(failures - 1, 10),
                    )
                    exec(
                        """UPDATE assets SET hash_failures=?, hash_retry_at=?
                           WHERE id=?""",
                        failures, System.currentTimeMillis() + backoffMs, asset.id,
                    )
                }
            } else if (sha != asset.sha256 || phash != asset.phash) {
                val n = lock.withLock {
                    // Conditional on the exact size+mtime hashed (#9) and
                    // the row still being active at the same path.
                    execCount(
                        """UPDATE assets SET sha256=COALESCE(?, sha256),
                             phash=COALESCE(?, phash),
                             hash_failures=0, hash_retry_at=NULL, updated_at=?
                           WHERE id=? AND status='active'
                             AND size_bytes=? AND mtime_ms=?""",
                        sha, phash, System.currentTimeMillis(), asset.id,
                        beforeStat!!.first, beforeStat.second,
                    )
                }
                if (n > 0) updated++
            }
            onProgress(index + 1, pending.size)
        }
        if (updated > 0) lock.withLock { bump() }
    }

    override fun duplicateGroups(kind: String, phashThreshold: Int): List<DupGroup> {
        val groups: List<Pair<String, List<Long>>> = when (kind) {
            "phash" -> phashGroups(phashThreshold.coerceIn(0, 64))
            else -> lock.withLock {
                query(
                    """SELECT sha256, GROUP_CONCAT(id) FROM assets
                       WHERE status='active' AND sha256 IS NOT NULL
                       GROUP BY sha256 HAVING COUNT(*) > 1""",
                ) { stmt ->
                    stmt.getText(0) to stmt.getText(1).split(',').map { it.toLong() }
                }
            }
        }
        val groupKind = if (kind == "phash") "phash" else "sha256"
        return lock.withLock {
            // Persist recomputed groups (spec 5.2: cache, not source of truth).
            tx {
                exec(
                    """DELETE FROM dup_members WHERE group_id IN
                       (SELECT id FROM dup_groups WHERE kind=?)""",
                    groupKind,
                )
                exec("DELETE FROM dup_groups WHERE kind=?", groupKind)
                for ((key, ids) in groups) {
                    val groupId = insert(
                        "INSERT INTO dup_groups(library_id, kind, group_key, created_at) VALUES(1, ?, ?, ?)",
                        groupKind, key, System.currentTimeMillis(),
                    )
                    for (id in ids) {
                        exec(
                            "INSERT OR IGNORE INTO dup_members(group_id, asset_id, distance) VALUES(?, ?, 0)",
                            groupId, id,
                        )
                    }
                }
            }
            val ignored = query("SELECT ignore_key FROM dup_ignores") { it.getText(0) }.toSet()
            groups.map { (key, ids) ->
                val assets = assetsByIdsLocked(ids)
                val keeper = recommendedKeeper(assets)
                val ordered = if (keeper == null) assets
                else listOf(keeper) + assets.filter { it.id != keeper.id }
                DupGroup(groupKind, key, ordered)
            }.filter { it.assets.size > 1 }
                .filter { dupIgnoreKey(it.kind, it.key, it.assets.map { a -> a.id }) !in ignored }
                .sortedByDescending { it.assets.size }
        }
    }

    /**
     * Near-duplicate clustering by pHash Hamming distance.
     *
     * Audit #11/#12: identical hashes are grouped first and only one
     * representative per distinct hash enters pair comparison (10k
     * copies of one image no longer explode the buckets), near-uniform
     * images carry the 'none' sentinel and never participate in pHash
     * comparison (different solid colours must not collide), and
     * cluster growth is diameter-capped: a hash joins a cluster only
     * if it is within [threshold] of the cluster's representative, so
     * chains A~B~C with A far from C cannot merge into one giant group.
     * Candidate pairs come from segment bucketing over representatives:
     * with distance <= k, at least one of k+1 bit-segments is identical
     * (pigeonhole), avoiding the O(n^2) scan for small thresholds.
     */
    private fun phashGroups(threshold: Int): List<Pair<String, List<Long>>> {
        // Near-uniform images have no pHash (#11), so different solid
        // colours can never collide here — but byte-identical copies
        // of one are still duplicates, exactly as identical copies of
        // a patterned image group via their identical pHash. Group
        // those by sha256 so the near-duplicate view does not lose
        // them just because the image is solid.
        val exactUniformGroups = lock.withLock {
            query(
                """SELECT sha256, GROUP_CONCAT(id) FROM assets
                   WHERE status='active' AND phash='none'
                     AND sha256 IS NOT NULL
                   GROUP BY sha256 HAVING COUNT(*) > 1
                   ORDER BY MIN(id)""",
            ) { stmt ->
                "sha256:" + stmt.getText(0) to
                    stmt.getText(1).split(',').map { it.toLong() }
            }
        }
        val rows = lock.withLock {
            query(
                """SELECT id, phash FROM assets
                   WHERE status='active' AND phash IS NOT NULL
                     AND phash<>'none' AND LENGTH(phash)=16 ORDER BY id""",
            ) { it.getLong(0) to it.getText(1) }
        }
        // #12: group by exact hash first.
        val byHash = LinkedHashMap<ULong, MutableList<Long>>()
        val hexByHash = HashMap<ULong, String>()
        for ((id, hex) in rows) {
            val value = hex.toULongOrNull(16) ?: continue
            byHash.getOrPut(value) { ArrayList() }.add(id)
            hexByHash[value] = hex
        }
        val reps = byHash.keys.toList()
        if (reps.isEmpty()) return exactUniformGroups

        // Diameter-capped clustering over representatives (#11):
        // greedy anchor clustering — the first unassigned hash becomes
        // an anchor and absorbs every unassigned hash within threshold
        // OF THE ANCHOR, so cluster diameter is at most 2*threshold
        // and similarity chains cannot merge distant images.
        // Candidate pairs via segment bucketing over representatives:
        // distance <= k implies one of k+1 segments is identical.
        val candidatePairs = ArrayList<Pair<Int, Int>>()
        if (threshold >= 16) {
            for (i in reps.indices) for (j in i + 1 until reps.size) {
                if ((reps[i] xor reps[j]).countOneBits() <= threshold) candidatePairs.add(i to j)
            }
        } else {
            val segments = threshold + 1
            val buckets = HashMap<Pair<Int, ULong>, MutableList<Int>>()
            for ((idx, hash) in reps.withIndex()) {
                for (seg in 0 until segments) {
                    val start = seg * 64 / segments
                    val end = (seg + 1) * 64 / segments
                    val width = end - start
                    val mask = if (width >= 64) ULong.MAX_VALUE else (1uL shl width) - 1uL
                    val value = (hash shr start) and mask
                    buckets.getOrPut(seg to value) { ArrayList() }.add(idx)
                }
            }
            val seen = HashSet<Long>()
            for (bucket in buckets.values) {
                if (bucket.size < 2) continue
                for (a in bucket.indices) for (b in a + 1 until bucket.size) {
                    val i = minOf(bucket[a], bucket[b]); val j = maxOf(bucket[a], bucket[b])
                    if (seen.add((i.toLong() shl 32) or j.toLong())) candidatePairs.add(i to j)
                }
            }
        }
        val neighbours = HashMap<Int, MutableList<Int>>()
        for ((i, j) in candidatePairs) {
            neighbours.getOrPut(i) { ArrayList() }.add(j)
            neighbours.getOrPut(j) { ArrayList() }.add(i)
        }
        val assigned = BooleanArray(reps.size)
        val clustersList = ArrayList<List<Int>>()
        for (i in reps.indices) {
            if (assigned[i]) continue
            assigned[i] = true
            val cluster = ArrayList<Int>()
            cluster.add(i)
            for (j in neighbours[i].orEmpty()) {
                if (!assigned[j] &&
                    (reps[i] xor reps[j]).countOneBits() <= threshold
                ) {
                    assigned[j] = true
                    cluster.add(j)
                }
            }
            clustersList.add(cluster)
        }

        return clustersList
            .map { memberReps ->
                val ids = memberReps.flatMap { byHash[reps[it]]!! }
                val key = memberReps.minOf { hexByHash[reps[it]]!! }
                key to ids
            }
            .filter { it.second.size > 1 } + exactUniformGroups
    }

    // ------------------------------------------------------------------
    // Thumbnails / previews
    // ------------------------------------------------------------------

    override fun thumbnailPath(asset: Asset, size: Int): Path? {
        val path = thumbnailer.thumbnail(asset, size) ?: return null
        registerThumbnail(asset, "thumb_$size", path)
        return path
    }

    override fun previewPath(asset: Asset): Path? {
        val path = thumbnailer.preview(asset) ?: return null
        if (path.toString() != asset.absolutePath) {
            registerThumbnail(asset, "preview_1600", path)
        }
        return path
    }

    override fun framePath(asset: Asset, seconds: Double): Path? = thumbnailer.frameAt(asset, seconds)

    private fun registerThumbnail(asset: Asset, kind: String, path: Path) {
        try {
            lock.withLock {
                exec(
                    """INSERT INTO thumbnails(asset_id, kind, cache_path, size_bytes,
                         generated_at, source_mtime_ms)
                       VALUES(?, ?, ?, ?, ?, ?)
                       ON CONFLICT(asset_id, kind) DO UPDATE SET
                         cache_path=excluded.cache_path, size_bytes=excluded.size_bytes,
                         generated_at=excluded.generated_at,
                         source_mtime_ms=excluded.source_mtime_ms""",
                    asset.id, kind, path.toString(),
                    try { Files.size(path) } catch (e: Exception) { null },
                    System.currentTimeMillis(), asset.mtimeMs,
                )
            }
        } catch (e: Exception) {
            // Cache registration is bookkeeping only.
        }
    }

    // ------------------------------------------------------------------
    // Devices & pairing (spec 7.3 / 11.1: only hashes are stored)
    // ------------------------------------------------------------------

    /** 6-digit code, 5-minute expiry, single use; only its SHA-256 is stored. */
    override fun createPairingCode(): String = lock.withLock {
        val code = "%06d".format(secureRandom.nextInt(1_000_000))
        val now = System.currentTimeMillis()
        tx {
            exec("DELETE FROM pairing_codes WHERE used_at IS NULL")
            insert(
                "INSERT INTO pairing_codes(code_hash, expires_at, created_at) VALUES(?, ?, ?)",
                Hashing.sha256Hex(code.toByteArray(Charsets.UTF_8)),
                now + 5 * 60 * 1000L, now,
            )
        }
        code
    }

    override fun pair(code: String, deviceName: String, userAgent: String?): PairResult? =
        lock.withLock {
            val now = System.currentTimeMillis()
            val codeHash = Hashing.sha256Hex(code.trim().toByteArray(Charsets.UTF_8))
            val codeId = queryOne(
                """SELECT id FROM pairing_codes
                   WHERE code_hash=? AND used_at IS NULL AND expires_at>?""",
                listOf(codeHash, now),
            ) { it.getLong(0) } ?: return null
            val tokenBytes = ByteArray(32)
            secureRandom.nextBytes(tokenBytes)
            val token = Base64.getUrlEncoder().withoutPadding().encodeToString(tokenBytes)
            var deviceId = -1L
            tx {
                exec("UPDATE pairing_codes SET used_at=? WHERE id=?", now, codeId)
                deviceId = insert(
                    """INSERT INTO devices(name, token_hash, can_delete, paired_at,
                         last_seen_at, user_agent)
                       VALUES(?, ?, 0, ?, ?, ?)""",
                    deviceName.ifBlank { "device" },
                    Hashing.sha256Hex(token.toByteArray(Charsets.UTF_8)),
                    now, now, userAgent,
                )
            }
            bump()
            PairResult(
                DeviceInfo(
                    id = deviceId, name = deviceName.ifBlank { "device" },
                    canDelete = false, pairedAt = now, lastSeenAt = now, revoked = false,
                ),
                token,
            )
        }

    override fun deviceByToken(token: String): DeviceInfo? = lock.withLock {
        val tokenHash = Hashing.sha256Hex(token.toByteArray(Charsets.UTF_8))
        val device = queryOne(
            """SELECT id, name, can_delete, paired_at, last_seen_at, revoked_at, can_browse, can_upload
               FROM devices WHERE token_hash=? AND revoked_at IS NULL""",
            listOf(tokenHash),
        ) { stmt -> mapDevice(stmt) } ?: return null
        val now = System.currentTimeMillis()
        if (device.lastSeenAt == null || now - device.lastSeenAt > 60_000) {
            exec("UPDATE devices SET last_seen_at=? WHERE id=?", now, device.id)
            device.copy(lastSeenAt = now)
        } else {
            device
        }
    }

    private fun mapDevice(stmt: SQLiteStatement): DeviceInfo = DeviceInfo(
        id = stmt.getLong(0),
        name = stmt.getText(1),
        canDelete = stmt.getInt(2) != 0,
        pairedAt = stmt.getLong(3),
        lastSeenAt = stmt.longOrNull(4),
        revoked = stmt.longOrNull(5) != null,
        canBrowse = stmt.getInt(6) != 0,
        canUpload = stmt.getInt(7) != 0,
    )

    override fun devices(): List<DeviceInfo> = lock.withLock {
        query(
            """SELECT id, name, can_delete, paired_at, last_seen_at, revoked_at, can_browse, can_upload
               FROM devices ORDER BY paired_at""",
        ) { mapDevice(it) }
    }

    override fun setDeviceCanDelete(deviceId: Long, canDelete: Boolean) {
        lock.withLock {
            exec("UPDATE devices SET can_delete=? WHERE id=?", canDelete, deviceId)
            bump(LibraryEvent.DeviceUpdated(deviceId))
        }
    }

    override fun setDevicePermissions(
        deviceId: Long, canBrowse: Boolean, canDelete: Boolean, canUpload: Boolean,
    ) {
        lock.withLock {
            exec(
                "UPDATE devices SET can_browse=?, can_delete=?, can_upload=? WHERE id=?",
                canBrowse, canDelete, canUpload, deviceId,
            )
            bump(LibraryEvent.DeviceUpdated(deviceId))
        }
    }

    override fun notifyTranscodeProgress(jobId: String, progress: Double, done: Boolean, deviceId: Long?) {
        bump(LibraryEvent.TranscodeProgress(jobId, progress, done, deviceId))
    }

    override fun getSetting(key: String): String? = lock.withLock {
        queryOne("SELECT value FROM schema_meta WHERE key=?", listOf(key)) { it.textOrNull(0) }
    }

    override fun setSetting(key: String, value: String?) {
        lock.withLock {
            if (value == null) {
                exec("DELETE FROM schema_meta WHERE key=?", key)
            } else {
                exec(
                    "INSERT INTO schema_meta(key, value) VALUES(?, ?) " +
                        "ON CONFLICT(key) DO UPDATE SET value=excluded.value",
                    key, value,
                )
            }
            bump()
        }
    }

    override fun rotateDeviceToken(deviceId: Long): PairResult? = lock.withLock {
        val device = queryOne(
            """SELECT id, name, can_delete, paired_at, last_seen_at, revoked_at, can_browse, can_upload
               FROM devices WHERE id=? AND revoked_at IS NULL""",
            listOf(deviceId),
        ) { stmt -> mapDevice(stmt) } ?: return null
        val tokenBytes = ByteArray(32)
        secureRandom.nextBytes(tokenBytes)
        val token = Base64.getUrlEncoder().withoutPadding().encodeToString(tokenBytes)
        val now = System.currentTimeMillis()
        exec(
            "UPDATE devices SET token_hash=?, last_seen_at=? WHERE id=?",
            Hashing.sha256Hex(token.toByteArray(Charsets.UTF_8)), now, deviceId,
        )
        bump()
        PairResult(device.copy(lastSeenAt = now), token)
    }

    override fun revokeDevice(deviceId: Long) {
        lock.withLock {
            exec(
                "UPDATE devices SET revoked_at=? WHERE id=? AND revoked_at IS NULL",
                System.currentTimeMillis(), deviceId,
            )
            bump(LibraryEvent.DeviceRevoked(deviceId))
        }
    }

    // ------------------------------------------------------------------
    // Backup / export (spec 11.2)
    // ------------------------------------------------------------------

    private val exportJson = Json { ignoreUnknownKeys = true; prettyPrint = true }

    /** Current export format version; imports reject anything newer. */
    private val EXPORT_VERSION = 3

    override fun exportMetadataJson(): String = lock.withLock {
        // #7: only active assets are exported (missing/trashed rows
        // would resurrect stale organisation on import), with sha256
        // and root-relative path as secondary match keys.
        val assets = query(
            "SELECT $assetColumns $assetFrom WHERE a.status='active' ORDER BY a.id",
        ) { mapAsset(it) }
        val rootNames = query("SELECT id, display_name FROM roots") {
            it.getLong(0) to it.getText(1)
        }.toMap()
        val folders = query(
            "SELECT name, rule_json FROM smart_folders ORDER BY sort_order, id",
        ) { it.getText(0) to it.getText(1) }
        val albumRows = albums()
        val albumMembers = query(
            """SELECT al.name, aa.asset_id FROM album_assets aa
               JOIN albums al ON al.id=aa.album_id ORDER BY al.name, aa.position""",
        ) { it.getText(0) to it.getLong(1) }
        val membersByAlbum = albumMembers.groupBy({ it.first }, { it.second })
        val assetPathById = assets.associate { it.id to it.absolutePath }
        val assetById = assets.associateBy { it.id }
        val groupRows = tagGroups()
        val export = ExportFile(
            version = EXPORT_VERSION,
            exportedAt = System.currentTimeMillis(),
            assets = assets.map { asset ->
                ExportAsset(
                    path = asset.absolutePath, tags = asset.tags,
                    rating = asset.rating, favorite = asset.favorite,
                    colorLabel = asset.colorLabel,
                    sha256 = asset.sha256, relPath = asset.relPath,
                    rootName = rootNames[asset.rootId],
                    caption = asset.caption,
                    takenAtOverrideMs = asset.takenAtOverrideMs,
                )
            },
            smartFolders = folders.map { (name, ruleJson) ->
                // Make album/root references portable: ids are local.
                val rule = decodeSmartRule(ruleJson)
                val portable = rule?.copy(
                    albumName = rule.albumId?.let { id ->
                        albumRows.firstOrNull { it.id == id }?.name
                    } ?: rule.albumName,
                    rootName = rule.rootId?.let { rootNames[it] } ?: rule.rootName,
                    albumId = null, rootId = null,
                )
                ExportSmartFolder(name, portable?.let { encodeSmartRule(it) } ?: ruleJson)
            },
            albums = albumRows.map { album ->
                ExportAlbum(
                    name = album.name, description = album.description,
                    memberPaths = membersByAlbum[album.name].orEmpty()
                        .mapNotNull { assetPathById[it] },
                    members = membersByAlbum[album.name].orEmpty()
                        .mapNotNull { assetById[it] }
                        .map {
                            ExportMemberRef(
                                path = it.absolutePath, sha256 = it.sha256,
                                relPath = it.relPath, rootName = rootNames[it.rootId],
                            )
                        },
                )
            },
            tagGroups = groupRows.map { ExportTagGroup(it.name, it.color, it.tags) },
        )
        exportJson.encodeToString(ExportFile.serializer(), export)
    }

    /**
     * Restores organisation data. Matching order per entry (#7):
     * absolute path, then sha256 (unique), then root-name+rel_path
     * (unique), then rel_path alone (unique). The whole import is one
     * recorded operation, so it can be undone (see undoOperation).
     * @throws IllegalArgumentException when [json] is not a valid export
     *         or its version is unsupported.
     */
    override fun importMetadataJson(json: String): ImportReport = lock.withLock {
        val parsed = try {
            exportJson.decodeFromString(ExportFile.serializer(), json)
        } catch (e: Exception) {
            throw IllegalArgumentException("invalid ReelIsle metadata export", e)
        }
        if (parsed.version < 1 || parsed.version > EXPORT_VERSION) {
            throw IllegalArgumentException(
                "unsupported ReelIsle metadata export version: ${parsed.version}",
            )
        }
        val all = query(
            "SELECT $assetColumns $assetFrom WHERE a.status='active'",
        ) { mapAsset(it) }
        val rootNames = query("SELECT id, display_name FROM roots") {
            it.getLong(0) to it.getText(1)
        }.toMap()
        val byPath = HashMap<String, Asset>()
        val bySha = HashMap<String, MutableList<Asset>>()
        val byRootRel = HashMap<String, MutableList<Asset>>()
        val byRel = HashMap<String, MutableList<Asset>>()
        for (asset in all) {
            byPath[pathKey(asset.absolutePath)] = asset
            asset.sha256?.let { bySha.getOrPut(it) { ArrayList() }.add(asset) }
            val rootName = rootNames[asset.rootId]
            if (rootName != null) {
                byRootRel.getOrPut("$rootName\u0000${asset.relPath}") { ArrayList() }
                    .add(asset)
            }
            byRel.getOrPut(asset.relPath) { ArrayList() }.add(asset)
        }
        fun match(entry: ExportAsset): Asset? {
            byPath[pathKey(entry.path)]?.let { return it }
            entry.sha256?.let { sha ->
                bySha[sha]?.singleOrNull()?.let { return it }
            }
            val rel = entry.relPath
            if (rel != null) {
                if (entry.rootName != null) {
                    byRootRel["${entry.rootName}\u0000$rel"]?.singleOrNull()
                        ?.let { return it }
                }
                byRel[rel]?.singleOrNull()?.let { return it }
            }
            return null
        }
        var matched = 0
        var unmatched = 0
        var tagsApplied = 0
        val items = ArrayList<OpItem>()
        val seenAssetIds = HashSet<Long>()
        tx {
            for (entry in parsed.assets) {
                val asset = match(entry)
                if (asset == null || !seenAssetIds.add(asset.id)) {
                    unmatched++
                } else {
                matched++
                val cleanTags = entry.tags.map { it.trim() }
                    .filter { it.isNotEmpty() }
                    .distinctBy { it.lowercase() }
                tagsApplied += cleanTags.size
                val cleanColor = entry.colorLabel?.trim()?.lowercase()
                    ?.takeIf { it in COLOR_LABELS }
                items.add(
                    OpItem(
                        asset.id,
                        buildJsonObject {
                            put("tags", tagsJson(asset.tags))
                            put("rating", asset.rating)
                            put("favorite", asset.favorite)
                            put("colorLabel", asset.colorLabel)
                            put("caption", asset.caption)
                            put("takenAtOverrideMs", asset.takenAtOverrideMs)
                        },
                        buildJsonObject {
                            put("tags", tagsJson(cleanTags))
                            put("rating", entry.rating.coerceIn(0, 5))
                            put("favorite", entry.favorite)
                            put("colorLabel", cleanColor)
                            // Null in the export means "not provided"
                            // (older formats), never "clear existing".
                            put("caption", entry.caption ?: asset.caption)
                            put(
                                "takenAtOverrideMs",
                                entry.takenAtOverrideMs ?: asset.takenAtOverrideMs,
                            )
                        },
                    ),
                )
                setAssetTagsExactLocked(asset.id, cleanTags)
                exec(
                    """UPDATE assets SET rating=?, favorite=?, color_label=?, updated_at=?
                       WHERE id=?""",
                    entry.rating.coerceIn(0, 5), entry.favorite, cleanColor,
                    System.currentTimeMillis(), asset.id,
                )
                if (entry.caption != null || entry.takenAtOverrideMs != null) {
                    exec(
                        """INSERT INTO asset_user_meta(asset_id, caption, taken_at_override_ms, updated_at)
                           VALUES(?, ?, ?, ?)
                           ON CONFLICT(asset_id) DO UPDATE SET
                             caption=excluded.caption,
                             taken_at_override_ms=excluded.taken_at_override_ms,
                             updated_at=excluded.updated_at""",
                        asset.id, entry.caption ?: asset.caption,
                        entry.takenAtOverrideMs ?: asset.takenAtOverrideMs,
                        System.currentTimeMillis(),
                    )
                    refreshFts(asset.id)
                }
                }
            }
            val now = System.currentTimeMillis()
            for (folder in parsed.smartFolders) {
                // Validate/normalise imported rules; skip broken ones.
                val decoded = decodeSmartRule(folder.ruleJson)
                val rule = decoded?.let { r ->
                    // Numeric ids from another library point at wrong
                    // rows; names are the portable reference.
                    val albumOk = r.albumId?.let { id ->
                        queryOne("SELECT id FROM albums WHERE id=?", listOf(id)) { it.getLong(0) }
                    }
                    val rootOk = r.rootId?.let { id ->
                        queryOne("SELECT id FROM roots WHERE id=?", listOf(id)) { it.getLong(0) }
                    }
                    r.copy(
                        albumId = if (r.albumName != null) null else albumOk,
                        rootId = if (r.rootName != null) null else rootOk,
                    )
                }
                val cleanName = folder.name.trim()
                if (rule != null && cleanName.isNotEmpty()) {
                val ruleJson = encodeSmartRule(rule)
                val existingId = queryOne(
                    "SELECT id FROM smart_folders WHERE library_id=1 AND name=?",
                    listOf(cleanName),
                ) { it.getLong(0) }
                if (existingId != null) {
                    exec(
                        "UPDATE smart_folders SET rule_json=?, updated_at=? WHERE id=?",
                        ruleJson, now, existingId,
                    )
                } else {
                    insert(
                        """INSERT INTO smart_folders(library_id, name, rule_json, created_at, updated_at)
                           VALUES(1, ?, ?, ?, ?)""",
                        cleanName, ruleJson, now, now,
                    )
                }
                }
            }
            for (album in parsed.albums) {
                val cleanName = album.name.trim()
                if (cleanName.isEmpty()) continue
                val albumId = insert(
                    """INSERT INTO albums(library_id, name, description, created_at, updated_at)
                       VALUES(1, ?, ?, ?, ?)
                       ON CONFLICT(library_id, name) DO UPDATE SET
                         description=excluded.description, updated_at=excluded.updated_at
                       RETURNING id""",
                    cleanName, album.description, now, now,
                )
                val memberRefs = album.members.ifEmpty {
                    album.memberPaths.map { ExportMemberRef(path = it) }
                }
                memberRefs.forEachIndexed { index, ref ->
                    val asset = match(
                        ExportAsset(
                            path = ref.path, sha256 = ref.sha256,
                            relPath = ref.relPath, rootName = ref.rootName,
                        ),
                    ) ?: return@forEachIndexed
                    exec(
                        """INSERT OR IGNORE INTO album_assets(album_id, asset_id, position, added_at)
                           VALUES(?, ?, ?, ?)""",
                        albumId, asset.id, index, now,
                    )
                }
            }
            for (group in parsed.tagGroups) {
                val cleanName = group.name.trim()
                if (cleanName.isEmpty()) continue
                val groupId = insert(
                    """INSERT INTO tag_groups(library_id, name, color, created_at)
                       VALUES(1, ?, ?, ?)
                       ON CONFLICT(library_id, name) DO UPDATE SET color=excluded.color
                       RETURNING id""",
                    cleanName, group.color, now,
                )
                group.tags.forEachIndexed { index, tagName ->
                    val tagId = ensureTagLocked(canonicalTagNameLocked(tagName.trim()))
                    exec(
                        """INSERT OR IGNORE INTO tag_group_members(group_id, tag_id, sort_order)
                           VALUES(?, ?, ?)""",
                        groupId, tagId, index,
                    )
                }
            }
            // Recorded as an undoable operation (#7).
            recordOperation(
                "import", "desktop",
                "导入元数据：匹配 $matched 个，未匹配 $unmatched 个",
                items,
            )
        }
        bump()
        ImportReport(matched = matched, unmatched = unmatched, tagsApplied = tagsApplied)
    }

    private fun pathKey(path: String): String {
        val normalized = try {
            Path.of(path).toAbsolutePath().normalize().toString()
        } catch (e: Exception) {
            path
        }
        // Windows paths compare case-insensitively (spec 5.1).
        return if (Trash.isWindows) normalized.lowercase() else normalized
    }

    // ------------------------------------------------------------------
    // Optimization loop: albums / tag groups / views / caption / health
    // ------------------------------------------------------------------

    override fun albums(): List<Album> = lock.withLock {
        query(
            """SELECT al.id, al.name, al.description, al.cover_asset_id,
                      (SELECT COUNT(*) FROM album_assets aa JOIN assets a
                         ON a.id=aa.asset_id AND a.status='active'
                        WHERE aa.album_id=al.id),
                      al.sort_order
               FROM albums al ORDER BY al.sort_order, al.name COLLATE NOCASE""",
        ) { stmt ->
            Album(
                id = stmt.getLong(0), name = stmt.getText(1),
                description = stmt.textOrNull(2), coverAssetId = stmt.longOrNull(3),
                count = stmt.getInt(4), sortOrder = stmt.getInt(5),
            )
        }
    }

    override fun createAlbum(name: String, description: String?): Album = lock.withLock {
        val clean = name.trim()
        require(clean.isNotEmpty()) { "相册名不能为空" }
        val now = System.currentTimeMillis()
        val id = insert(
            """INSERT INTO albums(library_id, name, description, created_at, updated_at)
               VALUES(1, ?, ?, ?, ?)
               ON CONFLICT(library_id, name) DO UPDATE SET updated_at=excluded.updated_at
               RETURNING id""",
            clean, description?.trim()?.ifEmpty { null }, now, now,
        )
        bump()
        albums().first { it.id == id }
    }

    override fun renameAlbum(albumId: Long, name: String, description: String?) {
        val clean = name.trim()
        require(clean.isNotEmpty()) { "相册名不能为空" }
        lock.withLock {
            exec(
                "UPDATE albums SET name=?, description=?, updated_at=? WHERE id=?",
                clean, description?.trim()?.ifEmpty { null },
                System.currentTimeMillis(), albumId,
            )
            bump()
        }
    }

    override fun deleteAlbum(albumId: Long) {
        lock.withLock {
            // Only the collection relation is removed; files untouched.
            exec("DELETE FROM albums WHERE id=?", albumId)
            bump()
        }
    }

    override fun setAlbumCover(albumId: Long, assetId: Long?) {
        lock.withLock {
            exec(
                "UPDATE albums SET cover_asset_id=?, updated_at=? WHERE id=?",
                assetId, System.currentTimeMillis(), albumId,
            )
            bump()
        }
    }

    private fun albumMembershipJson(assetId: Long): JsonArray = buildJsonArray {
        query(
            "SELECT album_id FROM album_assets WHERE asset_id=? ORDER BY album_id",
            listOf(assetId),
        ) { it.getLong(0) }.forEach { add(kotlinx.serialization.json.JsonPrimitive(it)) }
    }

    override fun addToAlbum(albumId: Long, assetIds: Collection<Long>, actor: String) {
        if (assetIds.isEmpty()) return
        lock.withLock {
            val album = albums().firstOrNull { it.id == albumId } ?: return
            val assets = assetsByIdsLocked(assetIds)
            val items = ArrayList<OpItem>()
            tx {
                for (asset in assets) {
                    val before = albumMembershipJson(asset.id)
                    val position = queryOne(
                        "SELECT COALESCE(MAX(position),0)+1 FROM album_assets WHERE album_id=?",
                        listOf(albumId),
                    ) { it.getInt(0) } ?: 1
                    exec(
                        """INSERT OR IGNORE INTO album_assets(album_id, asset_id, position, added_at)
                           VALUES(?, ?, ?, ?)""",
                        albumId, asset.id, position, System.currentTimeMillis(),
                    )
                    items.add(
                        OpItem(
                            asset.id,
                            buildJsonObject { put("albums", before) },
                            buildJsonObject { put("albums", albumMembershipJson(asset.id)) },
                        ),
                    )
                }
                recordOperation(
                    "album", actor,
                    "将 ${assets.size} 个素材加入相册「${album.name}」（只改索引）", items,
                )
            }
            bump()
        }
    }

    override fun removeFromAlbum(albumId: Long, assetIds: Collection<Long>, actor: String) {
        if (assetIds.isEmpty()) return
        lock.withLock {
            val album = albums().firstOrNull { it.id == albumId } ?: return
            val assets = assetsByIdsLocked(assetIds)
            val items = ArrayList<OpItem>()
            tx {
                for (asset in assets) {
                    val before = albumMembershipJson(asset.id)
                    exec(
                        "DELETE FROM album_assets WHERE album_id=? AND asset_id=?",
                        albumId, asset.id,
                    )
                    items.add(
                        OpItem(
                            asset.id,
                            buildJsonObject { put("albums", before) },
                            buildJsonObject { put("albums", albumMembershipJson(asset.id)) },
                        ),
                    )
                }
                recordOperation(
                    "album", actor,
                    "将 ${assets.size} 个素材移出相册「${album.name}」（只改索引）", items,
                )
            }
            bump()
        }
    }

    override fun albumIdsForAsset(assetId: Long): List<Long> = lock.withLock {
        query(
            "SELECT album_id FROM album_assets WHERE asset_id=? ORDER BY album_id",
            listOf(assetId),
        ) { it.getLong(0) }
    }

    override fun tagGroups(): List<TagGroup> = lock.withLock {
        val groups = query(
            "SELECT id, name, color, sort_order FROM tag_groups ORDER BY sort_order, name COLLATE NOCASE",
        ) { stmt ->
            TagGroup(
                id = stmt.getLong(0), name = stmt.getText(1),
                color = stmt.textOrNull(2), sortOrder = stmt.getInt(3),
            )
        }
        groups.map { group ->
            val tags = query(
                """SELECT t.name FROM tag_group_members m JOIN tags t ON t.id=m.tag_id
                   WHERE m.group_id=? ORDER BY m.sort_order, t.name""",
                listOf(group.id),
            ) { it.getText(0) }
            val count = if (tags.isEmpty()) 0 else queryOne(
                """SELECT COUNT(DISTINCT a.id) FROM assets a
                   JOIN asset_tags at ON at.asset_id=a.id
                   JOIN tag_group_members m ON m.tag_id=at.tag_id
                   WHERE m.group_id=? AND a.status='active'""",
                listOf(group.id),
            ) { it.getInt(0) } ?: 0
            group.copy(tags = tags, count = count)
        }
    }

    override fun createTagGroup(name: String, color: String?): TagGroup = lock.withLock {
        val clean = name.trim()
        require(clean.isNotEmpty()) { "标签组名不能为空" }
        val id = insert(
            """INSERT INTO tag_groups(library_id, name, color, created_at) VALUES(1, ?, ?, ?)
               ON CONFLICT(library_id, name) DO UPDATE SET color=excluded.color
               RETURNING id""",
            clean, color, System.currentTimeMillis(),
        )
        bump()
        tagGroups().first { it.id == id }
    }

    override fun renameTagGroup(groupId: Long, name: String) {
        val clean = name.trim()
        require(clean.isNotEmpty()) { "标签组名不能为空" }
        lock.withLock {
            exec("UPDATE tag_groups SET name=? WHERE id=?", clean, groupId)
            bump()
        }
    }

    override fun deleteTagGroup(groupId: Long) {
        lock.withLock {
            // Deleting a group never deletes tags or files.
            exec("DELETE FROM tag_groups WHERE id=?", groupId)
            bump()
        }
    }

    override fun setTagGroupMembers(groupId: Long, tagNames: Collection<String>) {
        lock.withLock {
            tx {
                exec("DELETE FROM tag_group_members WHERE group_id=?", groupId)
                tagNames.map { it.trim() }.filter { it.isNotEmpty() }
                    .distinctBy { it.lowercase() }
                    .forEachIndexed { index, name ->
                        val tagId = ensureTagLocked(canonicalTagNameLocked(name))
                        exec(
                            """INSERT OR IGNORE INTO tag_group_members(group_id, tag_id, sort_order)
                               VALUES(?, ?, ?)""",
                            groupId, tagId, index,
                        )
                    }
            }
            bump()
        }
    }

    override fun renameTag(oldName: String, newName: String) {
        val cleanNew = newName.trim()
        require(cleanNew.isNotEmpty()) { "标签名不能为空" }
        lock.withLock {
            val old = canonicalTagNameLocked(oldName.trim())
            if (old.equals(cleanNew, ignoreCase = true)) {
                exec("UPDATE tags SET name=? WHERE name=? COLLATE NOCASE", cleanNew, old)
            } else {
                val targetExists = (queryOne(
                    "SELECT COUNT(*) FROM tags WHERE name=? COLLATE NOCASE",
                    listOf(cleanNew),
                ) { it.getInt(0) } ?: 0) > 0
                if (targetExists) {
                    mergeTagsLocked(old, cleanNew)
                } else {
                    exec("UPDATE tags SET name=? WHERE name=? COLLATE NOCASE", cleanNew, old)
                }
            }
            // Keep smart-folder rules pointing at the renamed tag.
            rewriteSmartRuleTagLocked(old, cleanNew)
            refreshFtsForTagLocked(cleanNew)
            bump()
        }
    }

    override fun mergeTags(sourceName: String, targetName: String) {
        lock.withLock {
            mergeTagsLocked(
                canonicalTagNameLocked(sourceName.trim()),
                canonicalTagNameLocked(targetName.trim()),
            )
            rewriteSmartRuleTagLocked(sourceName.trim(), targetName.trim())
            bump()
        }
    }

    private fun mergeTagsLocked(source: String, target: String) {
        if (source.equals(target, ignoreCase = true)) return
        val sourceId = queryOne(
            "SELECT id FROM tags WHERE name=? COLLATE NOCASE", listOf(source),
        ) { it.getLong(0) } ?: return
        val targetId = ensureTagLocked(target)
        tx {
            exec(
                """INSERT OR IGNORE INTO asset_tags(asset_id, tag_id, created_at)
                   SELECT asset_id, ?, created_at FROM asset_tags WHERE tag_id=?""",
                targetId, sourceId,
            )
            exec(
                """INSERT OR IGNORE INTO tag_group_members(group_id, tag_id, sort_order)
                   SELECT group_id, ?, sort_order FROM tag_group_members WHERE tag_id=?""",
                targetId, sourceId,
            )
            exec("DELETE FROM tags WHERE id=?", sourceId)
        }
        refreshFtsForTagLocked(target)
    }

    override fun deleteTag(name: String) {
        lock.withLock {
            val ids = query(
                """SELECT at.asset_id FROM asset_tags at JOIN tags t ON t.id=at.tag_id
                   WHERE t.name=? COLLATE NOCASE""",
                listOf(name.trim()),
            ) { it.getLong(0) }
            exec("DELETE FROM tags WHERE name=? COLLATE NOCASE", name.trim())
            ids.forEach { refreshFts(it) }
            bump()
        }
    }

    private fun refreshFtsForTagLocked(tagName: String) {
        val ids = query(
            """SELECT at.asset_id FROM asset_tags at JOIN tags t ON t.id=at.tag_id
               WHERE t.name=? COLLATE NOCASE""",
            listOf(tagName),
        ) { it.getLong(0) }
        ids.forEach { refreshFts(it) }
    }

    private fun rewriteSmartRuleTagLocked(old: String, new: String) {
        val rows = query("SELECT id, rule_json FROM smart_folders") {
            it.getLong(0) to it.getText(1)
        }
        for ((id, json) in rows) {
            val rule = decodeSmartRule(json) ?: continue
            var changed = false
            fun mapTag(value: String?): String? =
                if (value != null && value.equals(old, ignoreCase = true)) {
                    changed = true; new
                } else value
            fun mapTags(values: List<String>): List<String> = values.map {
                if (it.equals(old, ignoreCase = true)) { changed = true; new } else it
            }
            val updated = rule.copy(
                tag = mapTag(rule.tag),
                tagsAll = mapTags(rule.tagsAll),
                tagsAny = mapTags(rule.tagsAny),
                tagsNone = mapTags(rule.tagsNone),
            )
            if (changed) {
                exec(
                    "UPDATE smart_folders SET rule_json=?, updated_at=? WHERE id=?",
                    encodeSmartRule(updated), System.currentTimeMillis(), id,
                )
            }
        }
    }

    // Saved views: rule_json v2 envelope {v, rule:{...}}; v1 plain rule
    // JSON (pre-optimization) still decodes.
    private fun encodeSmartRule(rule: SmartRule): String {
        val normalized = normalizeRule(rule)
        val inner = ruleJsonFormat.encodeToString(SmartRule.serializer(), normalized)
        return """{"v":2,"rule":$inner}"""
    }

    private fun decodeSmartRule(json: String): SmartRule? = try {
        val root = Json.parseToJsonElement(json).jsonObject
        val inner = root["rule"]?.jsonObject
        if (inner != null) {
            ruleJsonFormat.decodeFromString(SmartRule.serializer(), inner.toString())
        } else {
            ruleJsonFormat.decodeFromString(SmartRule.serializer(), json)
        }
    } catch (e: Exception) {
        null
    }

    override fun smartRule(id: Long): SmartRule? = lock.withLock {
        val json = queryOne(
            "SELECT rule_json FROM smart_folders WHERE id=?", listOf(id),
        ) { it.getText(0) } ?: return@withLock null
        decodeSmartRule(json)?.let { normalizeRule(it) }
    }

    override fun smartFolderAssets(id: Long, limit: Int, offset: Int): List<Asset> {
        val rule = smartRule(id) ?: return emptyList()
        return assets(ruleToFilter(rule, limit, offset))
    }

    override fun renameSmartFolder(id: Long, name: String) {
        val clean = name.trim()
        require(clean.isNotEmpty()) { "视图名不能为空" }
        lock.withLock {
            exec(
                "UPDATE smart_folders SET name=?, updated_at=? WHERE id=?",
                clean, System.currentTimeMillis(), id,
            )
            bump()
        }
    }

    override fun duplicateSmartFolder(id: Long): SmartFolder? = lock.withLock {
        val existing = smartFolders().firstOrNull { it.id == id } ?: return@withLock null
        var name = existing.name + " 副本"
        var suffix = 2
        val names = smartFolders().map { it.name }.toSet()
        while (name in names) name = existing.name + " 副本" + (suffix++)
        val now = System.currentTimeMillis()
        val newId = insert(
            """INSERT INTO smart_folders(library_id, name, rule_json, created_at, updated_at)
               VALUES(1, ?, ?, ?, ?)""",
            name, existing.ruleJson, now, now,
        )
        bump()
        smartFolders().first { it.id == newId }
    }

    override fun updateSmartFolder(id: Long, name: String, rule: SmartRule): SmartFolder =
        lock.withLock {
            val clean = name.trim()
            require(clean.isNotEmpty()) { "视图名不能为空" }
            exec(
                "UPDATE smart_folders SET name=?, rule_json=?, updated_at=? WHERE id=?",
                clean, encodeSmartRule(rule), System.currentTimeMillis(), id,
            )
            bump()
            smartFolders().first { it.id == id }
        }

    private fun userMetaJson(asset: Asset): JsonObject = buildJsonObject {
        put("caption", asset.caption)
        put("takenAtOverrideMs", asset.takenAtOverrideMs)
    }

    override fun setCaption(assetIds: Collection<Long>, caption: String?, actor: String) {
        if (assetIds.isEmpty()) return
        val clean = caption?.trim()?.ifEmpty { null }
        lock.withLock {
            val assets = assetsByIdsLocked(assetIds)
            val items = ArrayList<OpItem>()
            tx {
                for (asset in assets) {
                    exec(
                        """INSERT INTO asset_user_meta(asset_id, caption, taken_at_override_ms, updated_at)
                           VALUES(?, ?, ?, ?)
                           ON CONFLICT(asset_id) DO UPDATE SET
                             caption=excluded.caption, updated_at=excluded.updated_at""",
                        asset.id, clean, asset.takenAtOverrideMs, System.currentTimeMillis(),
                    )
                    refreshFts(asset.id)
                    items.add(
                        OpItem(
                            asset.id, userMetaJson(asset),
                            buildJsonObject {
                                put("caption", clean)
                                put("takenAtOverrideMs", asset.takenAtOverrideMs)
                            },
                        ),
                    )
                }
                recordOperation(
                    "caption", actor,
                    "为 ${assets.size} 个素材${if (clean == null) "清除" else "设置"}说明（只改索引）",
                    items,
                )
            }
            bump()
        }
    }

    override fun setTakenAt(assetIds: Collection<Long>, takenAtMs: Long?, actor: String) {
        if (assetIds.isEmpty()) return
        lock.withLock {
            val assets = assetsByIdsLocked(assetIds)
            val items = ArrayList<OpItem>()
            tx {
                for (asset in assets) {
                    exec(
                        """INSERT INTO asset_user_meta(asset_id, caption, taken_at_override_ms, updated_at)
                           VALUES(?, ?, ?, ?)
                           ON CONFLICT(asset_id) DO UPDATE SET
                             taken_at_override_ms=excluded.taken_at_override_ms,
                             updated_at=excluded.updated_at""",
                        asset.id, asset.caption, takenAtMs, System.currentTimeMillis(),
                    )
                    items.add(
                        OpItem(
                            asset.id, userMetaJson(asset),
                            buildJsonObject {
                                put("caption", asset.caption)
                                put("takenAtOverrideMs", takenAtMs)
                            },
                        ),
                    )
                }
                recordOperation(
                    "taken", actor,
                    "为 ${assets.size} 个素材${if (takenAtMs == null) "清除拍摄日期修正" else "修正拍摄日期"}（只改索引，不写原文件）",
                    items,
                )
            }
            bump()
        }
    }

    override fun shiftTakenAt(assetIds: Collection<Long>, deltaMs: Long, actor: String) {
        if (assetIds.isEmpty() || deltaMs == 0L) return
        val assets = lock.withLock { assetsByIdsLocked(assetIds) }
        // Shift each asset from its own effective date.
        for (asset in assets) {
            val base = asset.takenAtMs ?: asset.mtimeMs
            setTakenAt(listOf(asset.id), base + deltaMs, actor)
        }
    }

    override fun recommendedKeeper(assets: List<Asset>): Asset? =
        assets.maxWithOrNull(
            compareBy<Asset>(
                { (it.width ?: 0).toLong() * (it.height ?: 0) },
                { it.rating },
                { if (it.favorite) 1 else 0 },
                { it.tags.size },
                { it.sizeBytes },
                { -it.relPath.count { c -> c == '/' } },
                { -it.id },
            ),
        )

    override fun mergeDuplicates(
        keeperId: Long, loserIds: Collection<Long>, actor: String,
    ): OperationRecord {
        val losers = loserIds.distinct().filter { it != keeperId }
        require(losers.isNotEmpty()) { "没有可合并的副本" }
        // 1) Merge organisation metadata into the keeper (recorded).
        lock.withLock {
            val keeper = assetsByIdsLocked(listOf(keeperId)).firstOrNull()
                ?: throw IllegalArgumentException("保留项不存在")
            require(keeper.status == "active") { "保留项已不在库中（回收站/失效），不能合并到它" }
            val loserAssets = assetsByIdsLocked(losers)
            require(loserAssets.size == losers.size) { "有副本已不存在，请刷新重复列表" }
            require(loserAssets.all { it.status == "active" }) { "副本状态已变化，请刷新重复列表" }
            require(loserAssets.all { java.nio.file.Files.isRegularFile(java.nio.file.Path.of(it.absolutePath)) }) {
                "有副本文件已消失，请先重新扫描再合并"
            }
            val mergedTags = (keeper.tags + loserAssets.flatMap { it.tags }).distinctBy { it.lowercase() }
            val mergedRating = maxOf(keeper.rating, loserAssets.maxOfOrNull { it.rating } ?: 0)
            val mergedFavorite = keeper.favorite || loserAssets.any { it.favorite }
            val mergedColor = keeper.colorLabel
                ?: loserAssets.firstNotNullOfOrNull { it.colorLabel }
            val mergedCaption = keeper.caption
                ?: loserAssets.firstNotNullOfOrNull { it.caption }
            val mergedTakenOverride = keeper.takenAtOverrideMs
                ?: loserAssets.firstNotNullOfOrNull { it.takenAtOverrideMs }
            val before = buildJsonObject {
                put("tags", tagsJson(keeper.tags)); put("rating", keeper.rating)
                put("favorite", keeper.favorite); put("colorLabel", keeper.colorLabel)
                put("caption", keeper.caption); put("albums", albumMembershipJson(keeper.id))
            }
            tx {
                setAssetTagsExactLocked(keeper.id, mergedTags)
                exec(
                    "UPDATE assets SET rating=?, favorite=?, color_label=?, updated_at=? WHERE id=?",
                    mergedRating, mergedFavorite, mergedColor,
                    System.currentTimeMillis(), keeper.id,
                )
                if (mergedCaption != keeper.caption || mergedTakenOverride != keeper.takenAtOverrideMs) {
                    exec(
                        """INSERT INTO asset_user_meta(asset_id, caption, taken_at_override_ms, updated_at)
                           VALUES(?, ?, ?, ?)
                           ON CONFLICT(asset_id) DO UPDATE SET caption=excluded.caption,
                             taken_at_override_ms=excluded.taken_at_override_ms,
                             updated_at=excluded.updated_at""",
                        keeper.id, mergedCaption, mergedTakenOverride,
                        System.currentTimeMillis(),
                    )
                    refreshFts(keeper.id)
                }
                // Album memberships move to the keeper.
                for (loser in loserAssets) {
                    exec(
                        """INSERT OR IGNORE INTO album_assets(album_id, asset_id, position, added_at)
                           SELECT album_id, ?, position, added_at FROM album_assets WHERE asset_id=?""",
                        keeper.id, loser.id,
                    )
                }
                val after = buildJsonObject {
                    put("tags", tagsJson(mergedTags)); put("rating", mergedRating)
                    put("favorite", mergedFavorite); put("colorLabel", mergedColor)
                    put("caption", mergedCaption); put("albums", albumMembershipJson(keeper.id))
                }
                recordOperation(
                    "dup_merge_meta", actor,
                    "重复合并：将 ${loserAssets.size} 个副本的标签/评分/收藏/相册汇入「${keeper.fileName}」",
                    listOf(OpItem(keeper.id, before, after)),
                )
            }
            bump()
        }
        // 2) Trash the losers through the normal undoable path. The
        // keeper is never in the loser set, so a group can never lose
        // every copy through merge.
        return trashAssets(losers, actor)
    }

    override fun ignoreDuplicateGroup(kind: String, key: String, assetIds: Collection<Long>) {
        lock.withLock {
            exec(
                "INSERT OR IGNORE INTO dup_ignores(ignore_key, kind, created_at) VALUES(?, ?, ?)",
                dupIgnoreKey(kind, key, assetIds), kind, System.currentTimeMillis(),
            )
            bump()
        }
    }

    override fun ignoredDuplicateKeys(): Set<String> = lock.withLock {
        query("SELECT ignore_key FROM dup_ignores") { it.getText(0) }.toSet()
    }

    override fun clearIgnoredDuplicates(): Int = lock.withLock {
        val count = queryOne("SELECT COUNT(*) FROM dup_ignores") { it.getInt(0) } ?: 0
        exec("DELETE FROM dup_ignores")
        bump()
        count
    }

    private fun dupIgnoreKey(kind: String, key: String, assetIds: Collection<Long>): String =
        "$kind:$key:" + assetIds.sorted().joinToString(",")

    override fun storageStats(): StorageStats = lock.withLock {
        fun buckets(sql: String): List<StorageBucket> = query(sql) { stmt ->
            val key = stmt.textOrNull(0) ?: "未知"
            StorageBucket(key, key, stmt.getInt(1), stmt.getLong(2))
        }
        val totals = queryOne(
            "SELECT COUNT(*), COALESCE(SUM(size_bytes),0) FROM assets WHERE status='active'",
        ) { it.getInt(0) to it.getLong(1) } ?: (0 to 0L)
        val byFolder = query(
            """SELECT r.display_name || CASE
                      WHEN instr(a.rel_path, '/') > 0 THEN '/' ||
                        substr(a.rel_path, 1, length(a.rel_path) - length(a.file_name) - 1)
                      ELSE '' END AS folder,
                      COUNT(*), COALESCE(SUM(a.size_bytes),0)
               FROM assets a JOIN roots r ON r.id=a.root_id
               WHERE a.status='active' GROUP BY folder
               ORDER BY SUM(a.size_bytes) DESC LIMIT 50""",
        ) { stmt ->
            val key = stmt.getText(0)
            StorageBucket(key, key, stmt.getInt(1), stmt.getLong(2))
        }
        val reclaimable = queryOne(
            """SELECT COALESCE(SUM(size_bytes * (cnt - 1)),0) FROM (
                 SELECT MAX(size_bytes) AS size_bytes, COUNT(*) AS cnt
                 FROM assets WHERE status='active' AND sha256 IS NOT NULL
                 GROUP BY sha256 HAVING COUNT(*) > 1)""",
        ) { it.getLong(0) } ?: 0L
        StorageStats(
            totalCount = totals.first, totalBytes = totals.second,
            byFolder = byFolder,
            byType = buckets(
                """SELECT media_type, COUNT(*), COALESCE(SUM(size_bytes),0)
                   FROM assets WHERE status='active' GROUP BY media_type
                   ORDER BY SUM(size_bytes) DESC""",
            ),
            byExt = buckets(
                """SELECT ext, COUNT(*), COALESCE(SUM(size_bytes),0)
                   FROM assets WHERE status='active' GROUP BY ext
                   ORDER BY SUM(size_bytes) DESC LIMIT 20""",
            ),
            byMonth = buckets(
                """SELECT strftime('%Y-%m',
                      COALESCE(um.taken_at_override_ms, am.taken_at_ms, a.mtime_ms)/1000,
                      'unixepoch') AS month,
                      COUNT(*), COALESCE(SUM(a.size_bytes),0)
                   FROM assets a
                   LEFT JOIN asset_user_meta um ON um.asset_id=a.id
                   LEFT JOIN asset_meta am ON am.asset_id=a.id
                   WHERE a.status='active' GROUP BY month ORDER BY month DESC LIMIT 36""",
            ),
            reclaimableBytes = reclaimable,
            missingCount = queryOne(
                "SELECT COUNT(*) FROM assets WHERE status='missing'",
            ) { it.getInt(0) } ?: 0,
        )
    }

    override fun healthReport(): HealthReport = lock.withLock {
        fun count(sql: String): Int = queryOne(sql) { it.getInt(0) } ?: 0
        val integrity = try {
            queryOne("PRAGMA quick_check") { it.getText(0) } ?: "unknown"
        } catch (e: Exception) {
            "error: ${e.message}"
        }
        val fkIssues = try {
            query("PRAGMA foreign_key_check") { it.getText(0) }.size
        } catch (e: Exception) {
            -1
        }
        HealthReport(
            integrity = integrity,
            foreignKeyIssues = fkIssues,
            activeCount = count("SELECT COUNT(*) FROM assets WHERE status='active'"),
            missingCount = count("SELECT COUNT(*) FROM assets WHERE status='missing'"),
            offlineCount = count("SELECT COUNT(*) FROM assets WHERE status='offline'"),
            trashedCount = count("SELECT COUNT(*) FROM assets WHERE status='trashed'"),
            hashedCount = count(
                "SELECT COUNT(*) FROM assets WHERE status='active' AND sha256 IS NOT NULL",
            ),
            hashFailures = count(
                "SELECT COUNT(*) FROM assets WHERE status='active' AND hash_failures>0",
            ),
            orphanThumbnails = count(
                """SELECT COUNT(*) FROM thumbnails t
                   LEFT JOIN assets a ON a.id=t.asset_id WHERE a.id IS NULL""",
            ),
            dbBytes = fileSize(dataDir.resolve("reelisle.db")),
            walBytes = fileSize(dataDir.resolve("reelisle.db-wal")),
            diskFreeBytes = try {
                Files.getFileStore(dataDir).usableSpace
            } catch (e: Exception) { 0L },
            missingSample = query(
                "SELECT $assetColumns $assetFrom WHERE a.status='missing' ORDER BY a.id LIMIT 20",
            ) { mapAsset(it) },
        )
    }

    private fun fileSize(path: Path): Long =
        try { if (Files.exists(path)) Files.size(path) else 0L } catch (e: Exception) { 0L }

    override fun relocateRoot(rootId: Long, newPath: Path): RootFolder {
        val normalized = newPath.toAbsolutePath().normalize()
        require(Files.isDirectory(normalized)) { "新位置不是可访问的文件夹：$normalized" }
        val real = realPathOf(normalized)
        val dataReal = realPathOf(dataDir)
        require(!samePath(real, dataReal) && !pathStartsWith(dataReal, real)) {
            "根目录不能包含 ReelIsle 数据目录"
        }
        guardInternalDir(normalized, "根目录")
        val root = lock.withLock {
            val others = query(
                "SELECT id, abs_path FROM roots WHERE library_id=1 AND id<>?",
                listOf(rootId),
            ) { it.getLong(0) to it.getText(1) }
            for ((_, absPath) in others) {
                val existingReal = realPathOf(Path.of(absPath))
                require(
                    !samePath(real, existingReal) &&
                        !pathStartsWith(real, existingReal) &&
                        !pathStartsWith(existingReal, real),
                ) { "新位置与已有根目录重叠：$absPath" }
            }
            val old = rootsLocked().firstOrNull { it.id == rootId }
                ?: throw IllegalArgumentException("根目录不存在")
            tx {
                exec(
                    "UPDATE roots SET abs_path=?, display_name=?, status='online' WHERE id=?",
                    normalized.toString(),
                    normalized.fileName?.toString() ?: normalized.toString(),
                    rootId,
                )
                recordOperation(
                    "relocate", "desktop",
                    "根目录重新定位：${old.absPath} → $normalized（标签/相册保留）",
                    emptyList(),
                )
            }
            // FTS root name/path changed for every asset in the root.
            val ids = query(
                "SELECT id FROM assets WHERE root_id=?", listOf(rootId),
            ) { it.getLong(0) }
            ids.forEach { refreshFts(it) }
            bump()
            rootsLocked().first { it.id == rootId }
        }
        watcher?.unregisterRoot(rootId)
        watcher?.registerRoot(rootId, normalized)
        return root
    }

    override fun cacheStats(): CacheStats {
        val kinds = listOf(
            "thumbs" to "缩略图", "previews" to "预览图", "frames" to "视频帧",
            "transcode-cache" to "转码缓存",
        )
        return CacheStats(kinds.map { (kind, label) ->
            val dir = dataDir.resolve(kind)
            var bytes = 0L
            var files = 0
            if (Files.isDirectory(dir)) {
                Files.walk(dir).use { stream ->
                    stream.filter { Files.isRegularFile(it) }.forEach {
                        bytes += fileSize(it); files++
                    }
                }
            }
            CacheBucket(kind, label, bytes, files)
        })
    }

    override fun clearCache(kinds: Collection<String>): Long {
        // Whitelist only: never trash/, upload-tmp/, tls/, ai-models/, *.db.
        val allowed = setOf("thumbs", "previews", "frames", "transcode-cache")
        require(kinds.all { it in allowed }) { "不允许清理的目录" }
        var freed = 0L
        for (kind in kinds) {
            val dir = dataDir.resolve(kind).normalize()
            require(dir.parent == dataDir.normalize()) { "缓存路径异常" }
            if (Files.isDirectory(dir)) {
                Files.walk(dir).use { stream ->
                    stream.sorted(Comparator.reverseOrder()).forEach { path ->
                        if (Files.isRegularFile(path)) freed += fileSize(path)
                        if (path != dir) runCatching { Files.deleteIfExists(path) }
                    }
                }
            }
        }
        lock.withLock {
            if (kinds.any { it in setOf("thumbs", "previews", "frames") }) {
                exec("DELETE FROM thumbnails")
            }
            bump()
        }
        return freed
    }

    /** VACUUM INTO a timestamped backup + manifest; caller holds lock or is init. */
    private fun backupDatabaseFile(reason: String): BackupInfo {
        Files.createDirectories(backupDir(dataDir))
        val safeReason = reason.replace(Regex("[^A-Za-z0-9-]"), "-")
        var file = backupDir(dataDir)
            .resolve("reelisle-${backupStamp()}-$safeReason.db")
        var suffix = 2
        while (Files.exists(file)) {
            file = backupDir(dataDir)
                .resolve("reelisle-${backupStamp()}-$safeReason-${suffix++}.db")
        }
        val literal = "'" + file.toString().replace("'", "''") + "'"
        exec("VACUUM INTO $literal")
        val count = try {
            queryOne("SELECT COUNT(*) FROM assets WHERE status='active'") { it.getInt(0) } ?: 0
        } catch (e: Exception) { 0 }
        writeBackupManifest(file, System.currentTimeMillis(), count, SCHEMA_VERSION)
        // Also snapshot the AI index when present (same backup set).
        val aiDb = dataDir.resolve("ai.db")
        if (Files.exists(aiDb)) {
            // VACUUM INTO, not raw copy: AiStore runs WAL, a raw copy can
            // miss committed AI rows still in the -wal file.
            vacuumInto(aiDb, file.resolveSibling(file.fileName.toString() + ".ai.db"))
        }
        pruneBackups(dataDir)
        return readBackupInfo(file)
    }

    override fun createBackup(reason: String): BackupInfo = lock.withLock {
        val info = backupDatabaseFile(reason)
        setSettingLocked("lastBackupAt", System.currentTimeMillis().toString())
        info
    }

    override fun backups(): List<BackupInfo> {
        val dir = backupDir(dataDir)
        if (!Files.isDirectory(dir)) return emptyList()
        return Files.list(dir).use { stream ->
            stream.filter {
                val n = it.fileName.toString()
                n.endsWith(".db") && !n.endsWith(".ai.db")
            }.toList()
        }.map { readBackupInfo(it) }.sortedByDescending { it.createdAt }
    }

    override fun stageRestore(backupPath: Path) {
        require(validateBackupFile(backupPath)) {
            "备份校验失败（完整性或校验和不通过），已拒绝恢复"
        }
        Files.writeString(restoreMarker(dataDir), backupPath.toAbsolutePath().toString())
    }

    override fun pendingRestore(): String? =
        if (Files.exists(restoreMarker(dataDir))) {
            try { Files.readString(restoreMarker(dataDir)).trim() } catch (e: Exception) { null }
        } else null

    override fun cancelStagedRestore() {
        runCatching { Files.deleteIfExists(restoreMarker(dataDir)) }
    }

    override fun maybeAutoBackup(): BackupInfo? = lock.withLock {
        val last = getSettingLocked("lastBackupAt")?.toLongOrNull() ?: 0L
        if (System.currentTimeMillis() - last < 24L * 3600 * 1000) return@withLock null
        val info = backupDatabaseFile("auto")
        setSettingLocked("lastBackupAt", System.currentTimeMillis().toString())
        info
    }

    private fun getSettingLocked(key: String): String? =
        queryOne("SELECT value FROM schema_meta WHERE key=?", listOf(key)) { it.textOrNull(0) }

    private fun setSettingLocked(key: String, value: String?) {
        if (value == null) {
            exec("DELETE FROM schema_meta WHERE key=?", key)
        } else {
            exec(
                """INSERT INTO schema_meta(key, value) VALUES(?, ?)
                   ON CONFLICT(key) DO UPDATE SET value=excluded.value""",
                key, value,
            )
        }
    }

    override fun cancelScan() { scanCancelled = true }
    override fun cancelHashing() { hashCancelled = true }

    override fun close() {
        stopWatching()
        lock.withLock {
            if (!closed) {
                closed = true
                try {
                    conn.close()
                } catch (e: Exception) {
                    // closing twice / already closed
                }
                try { instanceLock?.release() } catch (e: Exception) {}
                try { instanceChannel?.close() } catch (e: Exception) {}
                instanceLock = null
                instanceChannel = null
            }
        }
    }
}

@Serializable
private data class ExportFile(
    val version: Int = 1,
    val exportedAt: Long = 0,
    val assets: List<ExportAsset> = emptyList(),
    val smartFolders: List<ExportSmartFolder> = emptyList(),
    val albums: List<ExportAlbum> = emptyList(),
    val tagGroups: List<ExportTagGroup> = emptyList(),
)

@Serializable
private data class ExportAlbum(
    val name: String,
    val description: String? = null,
    val memberPaths: List<String> = emptyList(),
    /** Secondary match keys per member (additive; old files lack it). */
    val members: List<ExportMemberRef> = emptyList(),
)

@Serializable
private data class ExportMemberRef(
    val path: String,
    val sha256: String? = null,
    val relPath: String? = null,
    val rootName: String? = null,
)

@Serializable
private data class ExportTagGroup(
    val name: String,
    val color: String? = null,
    val tags: List<String> = emptyList(),
)

@Serializable
private data class ExportAsset(
    val path: String,
    val tags: List<String> = emptyList(),
    val rating: Int = 0,
    val favorite: Boolean = false,
    val colorLabel: String? = null,
    // Secondary match keys (export v2, audit #7); absent in v1 files.
    val sha256: String? = null,
    val relPath: String? = null,
    val rootName: String? = null,
    val caption: String? = null,
    val takenAtOverrideMs: Long? = null,
)

@Serializable
private data class ExportSmartFolder(
    val name: String,
    val ruleJson: String,
)
