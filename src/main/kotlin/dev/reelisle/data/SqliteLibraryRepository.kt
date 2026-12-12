package dev.reelisle.data

import androidx.sqlite.SQLiteConnection
import androidx.sqlite.SQLiteStatement
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import dev.reelisle.core.DirectoryWatcher
import dev.reelisle.core.Hashing
import dev.reelisle.core.MediaProbe
import dev.reelisle.core.MediaTypes
import dev.reelisle.core.ProbeResult
import dev.reelisle.core.Thumbnailer
import dev.reelisle.core.Trash
import dev.reelisle.core.TrashResult
import dev.reelisle.model.Asset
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

    @Volatile
    private var watcher: DirectoryWatcher? = null

    private val _events = MutableSharedFlow<LibraryEvent>(extraBufferCapacity = 256)
    override val events: SharedFlow<LibraryEvent> = _events

    private val _version = MutableStateFlow(0L)
    override val version: StateFlow<Long> = _version

    init {
        Files.createDirectories(dataDir)
        Files.createDirectories(dataDir.resolve("thumbs"))
        Files.createDirectories(dataDir.resolve("previews"))
        conn = BundledSQLiteDriver().open(dataDir.resolve("reelisle.db").toString())
        lock.withLock { initSchema() }
    }

    // ------------------------------------------------------------------
    // Schema (spec 5.2)
    // ------------------------------------------------------------------

    private fun initSchema() {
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
        )
        tx {
            ddl.forEach { exec(it) }
            exec(
                "INSERT OR IGNORE INTO libraries(id, name, created_at) VALUES(1, 'ReelIsle', ?)",
                System.currentTimeMillis(),
            )
            exec("PRAGMA user_version=1")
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
        ftsAvailable = try {
            exec(
                """CREATE VIRTUAL TABLE IF NOT EXISTS assets_fts USING fts5(
                     file_name, rel_path, tags, asset_id UNINDEXED,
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
        if (ftsAvailable) {
            // Backfill rows created while FTS was unavailable.
            try {
                exec(
                    """INSERT INTO assets_fts(file_name, rel_path, tags, asset_id)
                       SELECT a.file_name, a.rel_path, '', a.id FROM assets a
                       WHERE a.id NOT IN (SELECT CAST(asset_id AS INTEGER) FROM assets_fts)""",
                )
            } catch (e: Exception) {
                // FTS is an accelerator only; LIKE search remains correct.
            }
        }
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
                """INSERT INTO assets_fts(file_name, rel_path, tags, asset_id)
                   SELECT a.file_name, a.rel_path,
                          COALESCE((SELECT GROUP_CONCAT(t.name, ' ')
                                    FROM asset_tags at JOIN tags t ON t.id=at.tag_id
                                    WHERE at.asset_id=a.id), ''),
                          a.id
                   FROM assets a WHERE a.id=?""",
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

    override fun addRoot(path: Path): RootFolder {
        val normalized = path.toAbsolutePath().normalize()
        val root = lock.withLock {
            val existing = queryOne("SELECT id FROM roots WHERE library_id=1 AND abs_path=?", listOf(normalized.toString())) {
                it.getLong(0)
            }
            val id = existing ?: insert(
                "INSERT INTO roots(library_id, abs_path, display_name, status) VALUES(1, ?, ?, ?)",
                normalized.toString(),
                normalized.fileName?.toString() ?: normalized.toString(),
                if (Files.isDirectory(normalized)) "online" else "offline",
            )
            if (existing == null) bump()
            rootsLocked().first { it.id == id }
        }
        // No automatic full scan here; the caller decides when to scanRoot.
        watcher?.registerRoot(root.id, normalized)
        return root
    }

    private fun rootsLocked(): List<RootFolder> = roots() // ReentrantLock: safe re-entry

    override fun removeRoot(rootId: Long) {
        lock.withLock {
            // Cascade removes asset index rows only; original files untouched.
            exec("DELETE FROM roots WHERE id=?", rootId)
            bump()
        }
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
        val fileName: String, val ext: String, val mediaType: String,
    )

    private data class ExistingAsset(
        val id: Long, val size: Long, val mtimeMs: Long, val status: String,
    )

    override fun scanRoot(rootId: Long, onProgress: (done: Int, total: Int) -> Unit): ScanReport =
        // Serialize scans: watcher-triggered and manual scans racing on a fresh
        // root would otherwise both see an empty index and double-insert.
        scanLock.withLock { scanRootLocked(rootId, onProgress) }

    private fun scanRootLocked(rootId: Long, onProgress: (done: Int, total: Int) -> Unit): ScanReport {
        val rootPath: Path
        val existing: Map<String, ExistingAsset>
        lock.withLock {
            val abs = queryOne("SELECT abs_path FROM roots WHERE id=?", listOf(rootId)) { it.getText(0) }
                ?: return ScanReport()
            rootPath = Path.of(abs)
            existing = query(
                "SELECT id, rel_path, size_bytes, mtime_ms, status FROM assets WHERE root_id=?",
                listOf(rootId),
            ) { stmt ->
                stmt.getText(1) to ExistingAsset(stmt.getLong(0), stmt.getLong(2), stmt.getLong(3), stmt.getText(4))
            }.toMap()
        }
        if (!Files.isDirectory(rootPath)) {
            // Offline root: never mark its assets missing (spec 8.3).
            lock.withLock {
                exec("UPDATE roots SET status='offline' WHERE id=?", rootId)
                bump()
            }
            return ScanReport(total = existing.values.count { it.status == "active" })
        }

        // Enumerate without following symbolic links.
        val found = ArrayList<FoundFile>()
        var skipped = 0
        Files.walkFileTree(rootPath, object : SimpleFileVisitor<Path>() {
            override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
                return if (dir != rootPath && Files.isSymbolicLink(dir)) {
                    FileVisitResult.SKIP_SUBTREE
                } else {
                    FileVisitResult.CONTINUE
                }
            }

            override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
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
                found.add(
                    FoundFile(
                        relPath = rel, path = file, size = attrs.size(),
                        mtimeMs = attrs.lastModifiedTime().toMillis(),
                        fileName = fileName, ext = ext, mediaType = mediaType,
                    ),
                )
                return FileVisitResult.CONTINUE
            }

            override fun visitFileFailed(file: Path, exc: java.io.IOException): FileVisitResult {
                skipped++
                return FileVisitResult.CONTINUE
            }
        })

        // Probe metadata only for new/changed files (outside the DB lock).
        val probes = HashMap<String, ProbeResult>()
        found.forEachIndexed { index, file ->
            val prev = existing[file.relPath]
            val unchanged = prev != null && prev.size == file.size &&
                prev.mtimeMs == file.mtimeMs && prev.status == "active"
            if (!unchanged) {
                probes[file.relPath] = MediaProbe.probe(file.path, file.mediaType, file.ext)
            }
            onProgress(index + 1, found.size)
        }

        var added = 0
        var updated = 0
        var missing = 0
        val now = System.currentTimeMillis()
        lock.withLock {
            tx {
                val foundRels = HashSet<String>()
                for (file in found) {
                    foundRels.add(file.relPath)
                    val prev = existing[file.relPath]
                    val probe = probes[file.relPath]
                    when {
                        prev == null -> {
                            val id = insert(
                                """INSERT INTO assets(library_id, root_id, rel_path, file_name, ext,
                                     media_type, size_bytes, mtime_ms, width, height, duration_ms,
                                     status, added_at, updated_at, last_seen_at)
                                   VALUES(1, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 'active', ?, ?, ?)""",
                                rootId, file.relPath, file.fileName, file.ext, file.mediaType,
                                file.size, file.mtimeMs, probe?.width, probe?.height,
                                probe?.durationMs, now, now, now,
                            )
                            upsertMeta(id, probe)
                            refreshFts(id)
                            added++
                        }
                        probe != null -> {
                            // Changed (or reappeared): hashes/thumbnails invalidated.
                            exec(
                                """UPDATE assets SET file_name=?, ext=?, media_type=?,
                                     size_bytes=?, mtime_ms=?, width=?, height=?, duration_ms=?,
                                     sha256=NULL, phash=NULL, status='active',
                                     updated_at=?, last_seen_at=? WHERE id=?""",
                                file.fileName, file.ext, file.mediaType, file.size, file.mtimeMs,
                                probe.width, probe.height, probe.durationMs, now, now, prev.id,
                            )
                            exec("DELETE FROM thumbnails WHERE asset_id=?", prev.id)
                            upsertMeta(prev.id, probe)
                            refreshFts(prev.id)
                            updated++
                        }
                        else -> {
                            // Unchanged: size+mtime match, skip re-probing.
                        }
                    }
                }
                for ((rel, prev) in existing) {
                    if (rel !in foundRels && (prev.status == "active" || prev.status == "offline")) {
                        exec("UPDATE assets SET status='missing', updated_at=? WHERE id=?", now, prev.id)
                        missing++
                    }
                }
                exec(
                    "UPDATE roots SET status='online', last_scan_at=? WHERE id=?",
                    now, rootId,
                )
            }
            bump()
        }
        return ScanReport(
            added = added, updated = updated, missing = missing,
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

    private val assetColumns =
        "a.id, a.root_id, a.rel_path, r.abs_path, a.file_name, a.ext, a.media_type, " +
            "a.size_bytes, a.mtime_ms, a.width, a.height, a.duration_ms, a.rating, " +
            "a.favorite, a.color_label, a.status, a.added_at, a.sha256, a.phash, " +
            "GROUP_CONCAT(t.name, char(31))"

    private val assetFrom =
        "FROM assets a JOIN roots r ON r.id=a.root_id " +
            "LEFT JOIN asset_tags at ON at.asset_id=a.id " +
            "LEFT JOIN tags t ON t.id=at.tag_id"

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
        )
    }

    private fun escapeLike(value: String): String =
        value.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_")

    override fun assets(filter: AssetFilter): List<Asset> = lock.withLock {
        val where = ArrayList<String>()
        val args = ArrayList<Any?>()
        where.add(
            if (filter.includeMissing) {
                "a.status IN ('active','missing','offline')"
            } else {
                "a.status='active'"
            },
        )
        if (filter.mediaType != null) {
            where.add("a.media_type=?"); args.add(filter.mediaType)
        }
        if (filter.favoriteOnly) where.add("a.favorite=1")
        if (filter.minRating > 0) {
            where.add("a.rating>=?"); args.add(filter.minRating)
        }
        if (filter.rootId != null) {
            where.add("a.root_id=?"); args.add(filter.rootId)
        }
        if (filter.colorLabel != null) {
            where.add("a.color_label=?"); args.add(filter.colorLabel)
        }
        if (!filter.tag.isNullOrBlank()) {
            // Hierarchical tags: selecting "旅行" also matches "旅行/日本".
            where.add(
                """EXISTS(SELECT 1 FROM asset_tags at2 JOIN tags t2 ON t2.id=at2.tag_id
                          WHERE at2.asset_id=a.id AND (t2.name=? OR t2.name LIKE ? ESCAPE '\'))""",
            )
            args.add(filter.tag)
            args.add(escapeLike(filter.tag) + "/%")
        }
        val queryText = filter.query.trim()
        if (queryText.isNotEmpty()) {
            val like = "%" + escapeLike(queryText) + "%"
            val likeClause =
                "(a.file_name LIKE ? ESCAPE '\\' OR a.rel_path LIKE ? ESCAPE '\\' OR " +
                    "EXISTS(SELECT 1 FROM asset_tags at3 JOIN tags t3 ON t3.id=at3.tag_id " +
                    "WHERE at3.asset_id=a.id AND t3.name LIKE ? ESCAPE '\\'))"
            val ftsMatch = if (ftsAvailable) ftsMatchExpression(queryText) else null
            if (ftsMatch != null) {
                where.add(
                    "(a.id IN (SELECT CAST(asset_id AS INTEGER) FROM assets_fts " +
                        "WHERE assets_fts MATCH ?) OR $likeClause)",
                )
                args.add(ftsMatch); args.add(like); args.add(like); args.add(like)
            } else {
                where.add(likeClause)
                args.add(like); args.add(like); args.add(like)
            }
        }
        val orderBy = when (filter.sort) {
            "added_asc" -> "a.added_at ASC, a.id ASC"
            "name" -> "a.file_name COLLATE NOCASE ASC, a.id ASC"
            "size_desc" -> "a.size_bytes DESC, a.id DESC"
            "mtime_desc" -> "a.mtime_ms DESC, a.id DESC"
            "rating_desc" -> "a.rating DESC, a.added_at DESC"
            else -> "a.added_at DESC, a.id DESC" // added_desc
        }
        val limit = if (filter.limit <= 0) 30000 else filter.limit
        val offset = maxOf(0, filter.offset)
        val sql = "SELECT $assetColumns $assetFrom WHERE ${where.joinToString(" AND ")} " +
            "GROUP BY a.id ORDER BY $orderBy LIMIT ? OFFSET ?"
        val allArgs = args + listOf(limit, offset)
        try {
            query(sql, allArgs) { mapAsset(it) }
        } catch (e: Exception) {
            // FTS MATCH can reject exotic input; retry LIKE-only.
            if (!ftsAvailable || queryText.isEmpty()) throw e
            val like = "%" + escapeLike(queryText) + "%"
            val fallbackWhere = where.dropLast(1) + listOf(
                "(a.file_name LIKE ? ESCAPE '\\' OR a.rel_path LIKE ? ESCAPE '\\' OR " +
                    "EXISTS(SELECT 1 FROM asset_tags at3 JOIN tags t3 ON t3.id=at3.tag_id " +
                    "WHERE at3.asset_id=a.id AND t3.name LIKE ? ESCAPE '\\'))",
            )
            val fallbackArgs = args.dropLast(4) + listOf(like, like, like, limit, offset)
            val fallbackSql = "SELECT $assetColumns $assetFrom " +
                "WHERE ${fallbackWhere.joinToString(" AND ")} " +
                "GROUP BY a.id ORDER BY $orderBy LIMIT ? OFFSET ?"
            query(fallbackSql, fallbackArgs) { mapAsset(it) }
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
            "SELECT $assetColumns $assetFrom WHERE a.id=? GROUP BY a.id",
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
                "SELECT $assetColumns $assetFrom WHERE a.id IN ($placeholders) GROUP BY a.id ORDER BY a.id",
                chunk,
            ) { mapAsset(it) }
        }
        return out
    }

    override fun assetMeta(id: Long): AssetMeta? = lock.withLock {
        queryOne(
            """SELECT asset_id, taken_at_ms, camera_make, camera_model, lens, aperture,
                      shutter, iso, focal_length, has_gps, video_codec, audio_codec, fps, bitrate
               FROM asset_meta WHERE asset_id=?""",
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
                hasGps = stmt.getInt(9) != 0,
                videoCodec = stmt.textOrNull(10),
                audioCodec = stmt.textOrNull(11),
                fps = stmt.doubleOrNull(12),
                bitrate = stmt.longOrNull(13),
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
        val counts = LinkedHashMap<String, Int>()
        val rows = query(
            """SELECT r.abs_path, a.rel_path FROM assets a JOIN roots r ON r.id=a.root_id
               WHERE a.status='active'""",
        ) { it.getText(0) to it.getText(1) }
        for ((rootAbs, rel) in rows) {
            val parentRel = rel.substringBeforeLast('/', "")
            val key = if (parentRel.isEmpty()) {
                rootAbs
            } else {
                Path.of(rootAbs).resolve(parentRel).toString()
            }
            counts[key] = (counts[key] ?: 0) + 1
        }
        counts
    }

    // ------------------------------------------------------------------
    // Organisation (tags / favorite / rating / color), all recorded
    // ------------------------------------------------------------------

    private data class OpItem(val assetId: Long, val before: JsonObject, val after: JsonObject)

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
                """INSERT OR REPLACE INTO operation_items(operation_id, asset_id, before_json, after_json)
                   VALUES(?, ?, ?, ?)""",
                opId, item.assetId, item.before.toString(), item.after.toString(),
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
        exec(
            "INSERT OR IGNORE INTO tags(library_id, name, created_at) VALUES(1, ?, ?)",
            name, System.currentTimeMillis(),
        )
        return queryOne("SELECT id FROM tags WHERE library_id=1 AND name=?", listOf(name)) {
            it.getLong(0)
        } ?: -1L
    }

    private fun setAssetTagsExactLocked(assetId: Long, target: Collection<String>) {
        val current = query(
            """SELECT t.name FROM asset_tags at JOIN tags t ON t.id=at.tag_id
               WHERE at.asset_id=?""",
            listOf(assetId),
        ) { it.getText(0) }.toSet()
        val targetSet = target.map { it.trim() }.filter { it.isNotEmpty() }.toSet()
        for (name in targetSet - current) {
            val tagId = ensureTagLocked(name)
            exec(
                "INSERT OR IGNORE INTO asset_tags(asset_id, tag_id, created_at) VALUES(?, ?, ?)",
                assetId, tagId, System.currentTimeMillis(),
            )
        }
        for (name in current - targetSet) {
            exec(
                """DELETE FROM asset_tags WHERE asset_id=? AND tag_id IN
                   (SELECT id FROM tags WHERE library_id=1 AND name=?)""",
                assetId, name,
            )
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
        val normalized = color?.trim()?.ifEmpty { null }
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
    }

    /** Saves by name: an existing folder with the same name is updated. */
    override fun saveSmartFolder(name: String, rule: SmartRule): SmartFolder = lock.withLock {
        val ruleJson = Json.encodeToString(SmartRule.serializer(), rule)
        val now = System.currentTimeMillis()
        val existingId = queryOne(
            "SELECT id FROM smart_folders WHERE library_id=1 AND name=?", listOf(name),
        ) { it.getLong(0) }
        val id = if (existingId != null) {
            exec("UPDATE smart_folders SET rule_json=?, updated_at=? WHERE id=?", ruleJson, now, existingId)
            existingId
        } else {
            insert(
                """INSERT INTO smart_folders(library_id, name, rule_json, created_at, updated_at)
                   VALUES(1, ?, ?, ?, ?)""",
                name, ruleJson, now, now,
            )
        }
        bump()
        SmartFolder(id, name, ruleJson)
    }

    override fun deleteSmartFolder(id: Long) {
        lock.withLock {
            exec("DELETE FROM smart_folders WHERE id=?", id)
            bump()
        }
    }

    override fun smartFolderAssets(id: Long): List<Asset> {
        val ruleJson = lock.withLock {
            queryOne("SELECT rule_json FROM smart_folders WHERE id=?", listOf(id)) { it.getText(0) }
        } ?: return emptyList()
        val rule = try {
            Json { ignoreUnknownKeys = true }.decodeFromString(SmartRule.serializer(), ruleJson)
        } catch (e: Exception) {
            return emptyList()
        }
        return assets(
            AssetFilter(
                query = rule.query, mediaType = rule.mediaType,
                favoriteOnly = rule.favoriteOnly, minRating = rule.minRating,
                tag = rule.tag, colorLabel = rule.colorLabel,
            ),
        )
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

    override fun trashAssets(assetIds: Collection<Long>, actor: String): OperationRecord =
        lock.withLock {
            val assets = assetsByIdsLocked(assetIds)
            val items = ArrayList<OpItem>()
            var trashed = 0
            var skipped = 0
            tx {
                for (asset in assets) {
                    val before = fileStateJson(asset)
                    val source = Path.of(asset.absolutePath)
                    val result = if (asset.status == "active" && Files.exists(source)) {
                        Trash.trashFile(source, dataDir)
                    } else {
                        null
                    }
                    if (result != null) {
                        exec(
                            "UPDATE assets SET status='trashed', updated_at=? WHERE id=?",
                            System.currentTimeMillis(), asset.id,
                        )
                        items.add(
                            OpItem(
                                asset.id, before,
                                buildJsonObject {
                                    put("path", asset.absolutePath)
                                    put("status", "trashed")
                                    put("trashPath", result.trashedPath)
                                    put("trashInfoPath", result.infoPath)
                                    put("mechanism", result.mechanism)
                                },
                            ),
                        )
                        trashed++
                    } else {
                        items.add(
                            OpItem(
                                asset.id, before,
                                buildJsonObject {
                                    put("path", asset.absolutePath)
                                    put("status", asset.status)
                                    put("skipped", true)
                                },
                            ),
                        )
                        skipped++
                    }
                }
            }
            val status = when {
                assets.isEmpty() || trashed == assets.size -> "done"
                trashed == 0 -> "failed"
                else -> "partial"
            }
            val summary = "将 $trashed 个素材移入回收站" +
                if (skipped > 0) "（跳过 $skipped 个）" else ""
            val opId = recordOperation("trash", actor, summary, items, status)
            assets.forEach { _events.tryEmit(LibraryEvent.AssetDeleted(it.id)) }
            bump()
            operationByIdLocked(opId)!!
        }

    override fun moveAssets(
        assetIds: Collection<Long>, targetDir: Path, actor: String,
    ): OperationRecord = lock.withLock {
        val target = targetDir.toAbsolutePath().normalize()
        try {
            Files.createDirectories(target)
        } catch (e: Exception) {
            // Per-item checks below will report the failures.
        }
        val assets = assetsByIdsLocked(assetIds)
        val allRoots = rootsLocked().map { it.id to Path.of(it.absPath).toAbsolutePath().normalize() }
        // Longest matching root wins when roots nest.
        val targetRoot = allRoots
            .filter { target.startsWith(it.second) }
            .maxByOrNull { it.second.nameCount }
        val items = ArrayList<OpItem>()
        var moved = 0
        var skipped = 0
        var leftIndex = 0
        tx {
            for (asset in assets) {
                val before = fileStateJson(asset)
                val source = Path.of(asset.absolutePath)
                val dest = target.resolve(asset.fileName)
                val newRel = targetRoot?.let {
                    it.second.relativize(dest).toString().replace('\\', '/')
                }
                val dbConflict = if (targetRoot != null && newRel != null) {
                    queryOne(
                        "SELECT COUNT(*) FROM assets WHERE root_id=? AND rel_path=? AND id<>?",
                        listOf(targetRoot.first, newRel, asset.id),
                    ) { it.getInt(0) }?.let { it > 0 } ?: false
                } else {
                    false
                }
                val canMove = asset.status == "active" && Files.exists(source) &&
                    !Files.exists(dest) && dest != source && !dbConflict
                var done = false
                if (canMove) {
                    try {
                        Trash.moveFile(source, dest)
                        done = true
                    } catch (e: Exception) {
                        done = false
                    }
                }
                if (done) {
                    if (targetRoot != null && newRel != null) {
                        exec(
                            """UPDATE assets SET root_id=?, rel_path=?, status='active',
                                 updated_at=? WHERE id=?""",
                            targetRoot.first, newRel, System.currentTimeMillis(), asset.id,
                        )
                        refreshFts(asset.id)
                        items.add(
                            OpItem(
                                asset.id, before,
                                buildJsonObject {
                                    put("path", dest.toString())
                                    put("rootId", targetRoot.first)
                                    put("relPath", newRel)
                                    put("fileName", asset.fileName)
                                    put("status", "active")
                                },
                            ),
                        )
                    } else {
                        // Moved outside every root: file leaves the index.
                        exec(
                            "UPDATE assets SET status='missing', updated_at=? WHERE id=?",
                            System.currentTimeMillis(), asset.id,
                        )
                        items.add(
                            OpItem(
                                asset.id, before,
                                buildJsonObject {
                                    put("path", dest.toString())
                                    put("rootId", asset.rootId)
                                    put("relPath", asset.relPath)
                                    put("fileName", asset.fileName)
                                    put("status", "missing")
                                    put("leftIndex", true)
                                },
                            ),
                        )
                        leftIndex++
                    }
                    moved++
                } else {
                    items.add(
                        OpItem(
                            asset.id, before,
                            buildJsonObject {
                                put("path", asset.absolutePath)
                                put("status", asset.status)
                                put("skipped", true)
                            },
                        ),
                    )
                    skipped++
                }
            }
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
        val opId = recordOperation("move", actor, summary, items, status)
        bump()
        operationByIdLocked(opId)!!
    }

    override fun renameAssets(newNames: Map<Long, String>, actor: String): OperationRecord =
        lock.withLock {
            val assets = assetsByIdsLocked(newNames.keys)
            val items = ArrayList<OpItem>()
            var renamed = 0
            var skipped = 0
            tx {
                for (asset in assets) {
                    val before = fileStateJson(asset)
                    val newName = newNames[asset.id]?.trim().orEmpty()
                    val source = Path.of(asset.absolutePath)
                    val validName = newName.isNotEmpty() &&
                        !newName.contains('/') && !newName.contains('\\') &&
                        newName != "." && newName != ".."
                    val dest = if (validName) source.resolveSibling(newName) else source
                    val newExt = MediaTypes.extensionOf(newName)
                    val parentRel = asset.relPath.substringBeforeLast('/', "")
                    val newRel = if (parentRel.isEmpty()) newName else "$parentRel/$newName"
                    val dbConflict = queryOne(
                        "SELECT COUNT(*) FROM assets WHERE root_id=? AND rel_path=? AND id<>?",
                        listOf(asset.rootId, newRel, asset.id),
                    ) { it.getInt(0) }?.let { it > 0 } ?: false
                    val canRename = validName && asset.status == "active" &&
                        Files.exists(source) && !Files.exists(dest) && !dbConflict
                    var done = false
                    if (canRename) {
                        try {
                            Trash.moveFile(source, dest)
                            done = true
                        } catch (e: Exception) {
                            done = false
                        }
                    }
                    if (done) {
                        val newMediaType = MediaTypes.mediaTypeOf(newExt) ?: asset.mediaType
                        exec(
                            """UPDATE assets SET rel_path=?, file_name=?, ext=?, media_type=?,
                                 updated_at=? WHERE id=?""",
                            newRel, newName, newExt, newMediaType,
                            System.currentTimeMillis(), asset.id,
                        )
                        refreshFts(asset.id)
                        items.add(
                            OpItem(
                                asset.id, before,
                                buildJsonObject {
                                    put("path", dest.toString())
                                    put("rootId", asset.rootId)
                                    put("relPath", newRel)
                                    put("fileName", newName)
                                    put("ext", newExt)
                                    put("mediaType", newMediaType)
                                    put("status", "active")
                                },
                            ),
                        )
                        renamed++
                    } else {
                        items.add(
                            OpItem(
                                asset.id, before,
                                buildJsonObject {
                                    put("path", asset.absolutePath)
                                    put("status", asset.status)
                                    put("skipped", true)
                                },
                            ),
                        )
                        skipped++
                    }
                }
            }
            val status = when {
                assets.isEmpty() || renamed == assets.size -> "done"
                renamed == 0 -> "failed"
                else -> "partial"
            }
            val summary = "重命名 $renamed 个素材" +
                if (skipped > 0) "（跳过 $skipped 个：冲突或名称无效）" else ""
            val opId = recordOperation("rename", actor, summary, items, status)
            bump()
            operationByIdLocked(opId)!!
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
     * Rolls back tag/favorite/rating/color/trash/move/rename operations from
     * their recorded before/after JSON. File restores never overwrite an
     * occupied path. Returns true only when every item was restored; the
     * operation status becomes undone / partial / failed accordingly.
     */
    override fun undoOperation(operationId: Long): Boolean = lock.withLock {
        val op = queryOne(
            "SELECT kind, status FROM operations WHERE id=?", listOf(operationId),
        ) { it.getText(0) to it.getText(1) } ?: return false
        val (kind, opStatus) = op
        if (opStatus == "undone") return false
        if (kind !in setOf("tag", "favorite", "rating", "color", "trash", "move", "rename")) {
            return false
        }
        val items = query(
            """SELECT asset_id, before_json, after_json FROM operation_items
               WHERE operation_id=? ORDER BY asset_id""",
            listOf(operationId),
        ) { stmt ->
            Triple(
                stmt.getLong(0),
                parseJsonObject(stmt.textOrNull(1)),
                parseJsonObject(stmt.textOrNull(2)),
            )
        }
        var succeeded = 0
        var failed = 0
        tx {
            for ((assetId, before, after) in items) {
                val ok = try {
                    undoItem(kind, assetId, before, after)
                } catch (e: Exception) {
                    false
                }
                if (ok) succeeded++ else failed++
            }
            val newStatus = when {
                failed == 0 -> "undone"
                succeeded == 0 -> "failed"
                else -> "partial"
            }
            exec(
                "UPDATE operations SET status=?, undone_at=? WHERE id=?",
                newStatus,
                if (newStatus == "undone") System.currentTimeMillis() else null,
                operationId,
            )
        }
        bump()
        failed == 0
    }

    /** Caller holds lock (inside undo transaction). */
    private fun undoItem(kind: String, assetId: Long, before: JsonObject, after: JsonObject): Boolean {
        val now = System.currentTimeMillis()
        return when (kind) {
            "tag" -> {
                val tags = before["tags"]?.jsonArray
                    ?.mapNotNull { it.jsonPrimitive.contentOrNull } ?: emptyList()
                setAssetTagsExactLocked(assetId, tags)
                true
            }
            "favorite" -> {
                exec("UPDATE assets SET favorite=?, updated_at=? WHERE id=?",
                    before.bool("favorite") ?: false, now, assetId)
                true
            }
            "rating" -> {
                exec("UPDATE assets SET rating=?, updated_at=? WHERE id=?",
                    (before.long("rating") ?: 0L).toInt().coerceIn(0, 5), now, assetId)
                true
            }
            "color" -> {
                exec("UPDATE assets SET color_label=?, updated_at=? WHERE id=?",
                    before.str("colorLabel"), now, assetId)
                true
            }
            "trash" -> {
                if (after.bool("skipped") == true) {
                    true // nothing was trashed
                } else {
                    val original = before.str("path")?.let { Path.of(it) } ?: return false
                    val restored = Trash.restoreFile(
                        original,
                        TrashResult(
                            trashedPath = after.str("trashPath"),
                            infoPath = after.str("trashInfoPath"),
                            mechanism = after.str("mechanism") ?: "app-trash",
                        ),
                    )
                    if (restored) {
                        exec(
                            "UPDATE assets SET status=?, updated_at=? WHERE id=?",
                            before.str("status") ?: "active", now, assetId,
                        )
                    }
                    restored
                }
            }
            "move", "rename" -> {
                if (after.bool("skipped") == true) {
                    true
                } else {
                    val from = after.str("path")?.let { Path.of(it) } ?: return false
                    val to = before.str("path")?.let { Path.of(it) } ?: return false
                    if (from == to) {
                        true
                    } else if (!Files.exists(from) || Files.exists(to)) {
                        false
                    } else {
                        to.parent?.let { Files.createDirectories(it) }
                        Trash.moveFile(from, to)
                        exec(
                            """UPDATE assets SET root_id=?, rel_path=?, file_name=?, ext=?,
                                 media_type=?, status=?, updated_at=? WHERE id=?""",
                            before.long("rootId"), before.str("relPath"),
                            before.str("fileName"), before.str("ext"),
                            before.str("mediaType"), before.str("status") ?: "active",
                            now, assetId,
                        )
                        refreshFts(assetId)
                        true
                    }
                }
            }
            else -> false
        }
    }

    // ------------------------------------------------------------------
    // Duplicates
    // ------------------------------------------------------------------

    override fun computeHashes(onProgress: (done: Int, total: Int) -> Unit) {
        val pending = lock.withLock {
            query(
                "SELECT $assetColumns $assetFrom WHERE a.status='active' " +
                    "AND (a.sha256 IS NULL OR a.phash IS NULL) GROUP BY a.id ORDER BY a.id",
            ) { mapAsset(it) }
        }
        var updated = 0
        pending.forEachIndexed { index, asset ->
            val source = Path.of(asset.absolutePath)
            var sha = asset.sha256
            var phash = asset.phash
            if (Files.isRegularFile(source)) {
                if (sha == null) sha = Hashing.sha256File(source)
                if (phash == null) {
                    phash = if (asset.mediaType == "video") {
                        thumbnailPath(asset, 256)?.let { Hashing.phashImageFile(it) }
                    } else {
                        Hashing.phashImageFile(source)
                            ?: thumbnailPath(asset, 256)?.let { Hashing.phashImageFile(it) }
                    }
                }
            }
            if (sha != asset.sha256 || phash != asset.phash) {
                lock.withLock {
                    exec(
                        """UPDATE assets SET sha256=COALESCE(?, sha256),
                             phash=COALESCE(?, phash), updated_at=? WHERE id=?""",
                        sha, phash, System.currentTimeMillis(), asset.id,
                    )
                }
                updated++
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
            groups.map { (key, ids) ->
                DupGroup(groupKind, key, assetsByIdsLocked(ids))
            }.filter { it.assets.size > 1 }
                .sortedByDescending { it.assets.size }
        }
    }

    /**
     * Near-duplicate clustering by pHash Hamming distance (union-find).
     * Candidate pairs come from segment bucketing: with distance <= k, at
     * least one of k+1 bit-segments must be identical (pigeonhole), which
     * avoids the O(n^2) scan for the usual small thresholds.
     */
    private fun phashGroups(threshold: Int): List<Pair<String, List<Long>>> {
        val entries = lock.withLock {
            query(
                """SELECT id, phash FROM assets
                   WHERE status='active' AND phash IS NOT NULL ORDER BY id""",
            ) { it.getLong(0) to it.getText(1) }
        }.mapNotNull { (id, hex) -> hex.toULongOrNull(16)?.let { Triple(id, hex, it) } }
        if (entries.size < 2) return emptyList()

        val parent = IntArray(entries.size) { it }
        fun find(x: Int): Int {
            var root = x
            while (parent[root] != root) root = parent[root]
            var cur = x
            while (parent[cur] != root) {
                val next = parent[cur]; parent[cur] = root; cur = next
            }
            return root
        }
        fun union(a: Int, b: Int) {
            val ra = find(a); val rb = find(b)
            if (ra != rb) parent[ra] = rb
        }
        fun checkPair(i: Int, j: Int) {
            val distance = (entries[i].third xor entries[j].third).countOneBits()
            if (distance <= threshold) union(i, j)
        }

        if (threshold > 16) {
            for (i in entries.indices) {
                for (j in i + 1 until entries.size) checkPair(i, j)
            }
        } else {
            val segments = threshold + 1
            val buckets = HashMap<Pair<Int, ULong>, MutableList<Int>>()
            entries.forEachIndexed { index, entry ->
                for (s in 0 until segments) {
                    val start = s * 64 / segments
                    val end = (s + 1) * 64 / segments
                    val width = end - start
                    val mask = if (width >= 64) ULong.MAX_VALUE else (1uL shl width) - 1uL
                    val segmentValue = (entry.third shr start) and mask
                    buckets.getOrPut(s to segmentValue) { ArrayList() }.add(index)
                }
            }
            val seenPairs = HashSet<Long>()
            for (bucket in buckets.values) {
                if (bucket.size < 2) continue
                for (a in bucket.indices) {
                    for (b in a + 1 until bucket.size) {
                        val i = minOf(bucket[a], bucket[b])
                        val j = maxOf(bucket[a], bucket[b])
                        val packed = (i.toLong() shl 32) or j.toLong()
                        if (seenPairs.add(packed)) checkPair(i, j)
                    }
                }
            }
        }

        val byRoot = HashMap<Int, MutableList<Int>>()
        entries.indices.forEach { byRoot.getOrPut(find(it)) { ArrayList() }.add(it) }
        return byRoot.values
            .filter { it.size > 1 }
            .map { memberIdx ->
                val key = memberIdx.minOf { entries[it].second }
                key to memberIdx.map { entries[it].first }
            }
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

    override fun notifyTranscodeProgress(jobId: String, progress: Double, done: Boolean) {
        bump(LibraryEvent.TranscodeProgress(jobId, progress, done))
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

    override fun exportMetadataJson(): String = lock.withLock {
        val assets = query(
            "SELECT $assetColumns $assetFrom WHERE a.status<>'trashed' GROUP BY a.id ORDER BY a.id",
        ) { mapAsset(it) }
        val folders = query(
            "SELECT name, rule_json FROM smart_folders ORDER BY sort_order, id",
        ) { it.getText(0) to it.getText(1) }
        val export = ExportFile(
            version = 1,
            exportedAt = System.currentTimeMillis(),
            assets = assets.map { asset ->
                ExportAsset(
                    path = asset.absolutePath, tags = asset.tags,
                    rating = asset.rating, favorite = asset.favorite,
                    colorLabel = asset.colorLabel,
                )
            },
            smartFolders = folders.map { (name, ruleJson) -> ExportSmartFolder(name, ruleJson) },
        )
        exportJson.encodeToString(ExportFile.serializer(), export)
    }

    /**
     * Restores organisation data by absolute-path match. Tags/rating/
     * favorite/color overwrite current values; smart folders upsert by name.
     * @throws IllegalArgumentException when [json] is not a valid export.
     */
    override fun importMetadataJson(json: String): ImportReport = lock.withLock {
        val parsed = try {
            exportJson.decodeFromString(ExportFile.serializer(), json)
        } catch (e: Exception) {
            throw IllegalArgumentException("invalid ReelIsle metadata export", e)
        }
        val byPath = HashMap<String, Asset>()
        val all = query(
            "SELECT $assetColumns $assetFrom WHERE a.status<>'trashed' GROUP BY a.id",
        ) { mapAsset(it) }
        for (asset in all) {
            byPath[pathKey(asset.absolutePath)] = asset
        }
        var matched = 0
        var unmatched = 0
        var tagsApplied = 0
        val items = ArrayList<OpItem>()
        tx {
            for (entry in parsed.assets) {
                val asset = byPath[pathKey(entry.path)]
                if (asset == null) {
                    unmatched++
                    continue
                }
                matched++
                tagsApplied += entry.tags.size
                items.add(
                    OpItem(
                        asset.id,
                        buildJsonObject {
                            put("tags", tagsJson(asset.tags))
                            put("rating", asset.rating)
                            put("favorite", asset.favorite)
                            put("colorLabel", asset.colorLabel)
                        },
                        buildJsonObject {
                            put("tags", tagsJson(entry.tags))
                            put("rating", entry.rating.coerceIn(0, 5))
                            put("favorite", entry.favorite)
                            put("colorLabel", entry.colorLabel)
                        },
                    ),
                )
                setAssetTagsExactLocked(asset.id, entry.tags)
                exec(
                    """UPDATE assets SET rating=?, favorite=?, color_label=?, updated_at=?
                       WHERE id=?""",
                    entry.rating.coerceIn(0, 5), entry.favorite, entry.colorLabel,
                    System.currentTimeMillis(), asset.id,
                )
            }
            val now = System.currentTimeMillis()
            for (folder in parsed.smartFolders) {
                val existingId = queryOne(
                    "SELECT id FROM smart_folders WHERE library_id=1 AND name=?",
                    listOf(folder.name),
                ) { it.getLong(0) }
                if (existingId != null) {
                    exec(
                        "UPDATE smart_folders SET rule_json=?, updated_at=? WHERE id=?",
                        folder.ruleJson, now, existingId,
                    )
                } else {
                    insert(
                        """INSERT INTO smart_folders(library_id, name, rule_json, created_at, updated_at)
                           VALUES(1, ?, ?, ?, ?)""",
                        folder.name, folder.ruleJson, now, now,
                    )
                }
            }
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
)

@Serializable
private data class ExportAsset(
    val path: String,
    val tags: List<String> = emptyList(),
    val rating: Int = 0,
    val favorite: Boolean = false,
    val colorLabel: String? = null,
)

@Serializable
private data class ExportSmartFolder(
    val name: String,
    val ruleJson: String,
)
