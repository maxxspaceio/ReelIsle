package dev.reelisle.ai

import androidx.sqlite.SQLiteConnection
import androidx.sqlite.SQLiteStatement
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

data class Suggestion(
    val assetId: Long,
    val category: String,
    val confidence: Double, // softmax over categories, 0..1
    val similarity: Double, // raw CLIP cosine
    val status: String, // pending | accepted | rejected
    val model: String,
    val updatedAt: Long,
    /** File version this suggestion was computed for (0 = legacy/unknown). */
    val fileMtimeMs: Long = 0L,
    val fileSizeBytes: Long = 0L,
)

data class Person(
    val id: Long,
    val name: String?,
    val faceCount: Int,
    val assetCount: Int,
    val coverAssetId: Long?,
    val coverBox: FloatArray?, // x,y,w,h normalized 0..1
)

data class FaceRecord(
    val id: Long,
    val assetId: Long,
    val personId: Long?,
    val x: Float, val y: Float, val w: Float, val h: Float, // normalized
    val score: Double,
    val excluded: Boolean,
)

data class OcrRecord(val assetId: Long, val text: String, val confidence: Double, val updatedAt: Long)

data class QueueStats(
    val queued: Int = 0,
    val running: Int = 0,
    val done: Int = 0,
    val failed: Int = 0,
) {
    val total: Int get() = queued + running + done + failed
    val pending: Int get() = queued + running
}

data class AiJob(
    val assetId: Long,
    val kind: String, // clip | face | ocr
    /** Attempt number of this run (1-based, incremented when picked up). */
    val attempts: Int = 0,
    /** File version the job was queued for (0 = unknown/legacy). */
    val fileMtimeMs: Long = 0L,
    val fileSizeBytes: Long = 0L,
)

/** Failed-job retry policy: bounded attempts with exponential backoff. */
object AiRetryPolicy {
    const val MAX_ATTEMPTS = 3
    const val BASE_BACKOFF_MS = 30_000L
    const val MAX_BACKOFF_MS = 30 * 60_000L

    /** Delay before the next automatic retry, or null when attempts are exhausted. */
    fun backoffMs(attempts: Int): Long? {
        if (attempts >= MAX_ATTEMPTS) return null
        val shift = (attempts - 1).coerceIn(0, 10)
        return minOf(BASE_BACKOFF_MS shl shift, MAX_BACKOFF_MS)
    }

    fun isTerminal(attempts: Int): Boolean = attempts >= MAX_ATTEMPTS
}

/**
 * AI index in its own SQLite file (`<dataDir>/ai.db`), deliberately separate
 * from the library database: deleting AI data never touches tags, ratings
 * or LAN state, and vice versa. All methods are blocking; call off-UI.
 *
 * Safety invariants:
 * - classification suggestions live here only; accepting one is the sole
 *   path that writes a formal tag (done by the caller via the repository);
 * - rejected suggestions and removed faces are persisted so re-scans do
 *   not resurrect them;
 * - OCR text stored here is already masked (long card/ID numbers).
 */
class AiStore(dataDir: Path) : AutoCloseable {
    private val lock = ReentrantLock()
    private val conn: SQLiteConnection
    val dbPath: Path = dataDir.resolve("ai.db")

    init {
        Files.createDirectories(dataDir)
        conn = BundledSQLiteDriver().open(dbPath.toString())
        lock.withLock { initSchema() }
    }

    private fun initSchema() {
        exec("PRAGMA journal_mode=WAL")
        exec("PRAGMA foreign_keys=ON")
        val ddl = listOf(
            """CREATE TABLE IF NOT EXISTS ai_meta(key TEXT PRIMARY KEY, value TEXT)""",
            """CREATE TABLE IF NOT EXISTS suggestions(
                 asset_id INTEGER NOT NULL, category TEXT NOT NULL,
                 confidence REAL NOT NULL, similarity REAL NOT NULL,
                 status TEXT NOT NULL DEFAULT 'pending',
                 model TEXT NOT NULL, updated_at INTEGER NOT NULL,
                 PRIMARY KEY(asset_id, category))""",
            "CREATE INDEX IF NOT EXISTS idx_sugg_cat ON suggestions(category, status)",
            "CREATE INDEX IF NOT EXISTS idx_sugg_status ON suggestions(status)",
            """CREATE TABLE IF NOT EXISTS embeddings(
                 asset_id INTEGER PRIMARY KEY, dim INTEGER NOT NULL,
                 vec BLOB NOT NULL, model TEXT NOT NULL, updated_at INTEGER NOT NULL)""",
            """CREATE TABLE IF NOT EXISTS persons(
                 id INTEGER PRIMARY KEY, name TEXT, created_at INTEGER NOT NULL)""",
            """CREATE TABLE IF NOT EXISTS faces(
                 id INTEGER PRIMARY KEY, asset_id INTEGER NOT NULL,
                 person_id INTEGER REFERENCES persons(id) ON DELETE SET NULL,
                 x REAL NOT NULL, y REAL NOT NULL, w REAL NOT NULL, h REAL NOT NULL,
                 score REAL NOT NULL, embedding BLOB,
                 excluded INTEGER NOT NULL DEFAULT 0,
                 created_at INTEGER NOT NULL)""",
            "CREATE INDEX IF NOT EXISTS idx_faces_asset ON faces(asset_id)",
            "CREATE INDEX IF NOT EXISTS idx_faces_person ON faces(person_id)",
            """CREATE TABLE IF NOT EXISTS ocr_text(
                 asset_id INTEGER PRIMARY KEY, text TEXT NOT NULL,
                 confidence REAL NOT NULL, model TEXT NOT NULL, updated_at INTEGER NOT NULL)""",
            // Background index queue; one row per asset+kind, survives restarts.
            """CREATE TABLE IF NOT EXISTS ai_jobs(
                 asset_id INTEGER NOT NULL, kind TEXT NOT NULL,
                 status TEXT NOT NULL DEFAULT 'queued',
                 attempts INTEGER NOT NULL DEFAULT 0, last_error TEXT,
                 updated_at INTEGER NOT NULL,
                 PRIMARY KEY(asset_id, kind))""",
            "CREATE INDEX IF NOT EXISTS idx_ai_jobs_status ON ai_jobs(status)",
            // What was processed at which file version (incremental indexing).
            """CREATE TABLE IF NOT EXISTS ai_processed(
                 asset_id INTEGER NOT NULL, kind TEXT NOT NULL,
                 mtime_ms INTEGER NOT NULL, size_bytes INTEGER NOT NULL,
                 status TEXT NOT NULL, updated_at INTEGER NOT NULL,
                 PRIMARY KEY(asset_id, kind))""",
        )
        tx { ddl.forEach { exec(it) } }
        // Additive migrations for databases created by older builds.
        addColumnIfMissing("ai_jobs", "next_attempt_at", "INTEGER NOT NULL DEFAULT 0")
        addColumnIfMissing("ai_jobs", "file_mtime_ms", "INTEGER NOT NULL DEFAULT 0")
        addColumnIfMissing("ai_jobs", "file_size_bytes", "INTEGER NOT NULL DEFAULT 0")
        addColumnIfMissing("suggestions", "file_mtime_ms", "INTEGER NOT NULL DEFAULT 0")
        addColumnIfMissing("suggestions", "file_size_bytes", "INTEGER NOT NULL DEFAULT 0")
        // Jobs left 'running' by a crash/quit become queued again (resume).
        exec("UPDATE ai_jobs SET status='queued' WHERE status='running'")
    }

    private fun addColumnIfMissing(table: String, column: String, definition: String) {
        val columns = query("PRAGMA table_info($table)") { it.getText(1) }
        if (column !in columns) exec("ALTER TABLE $table ADD COLUMN $column $definition")
    }

    // ------------------------------------------------------------ low level

    private fun bindAll(stmt: SQLiteStatement, args: List<Any?>) {
        args.forEachIndexed { i, arg ->
            val index = i + 1
            when (arg) {
                null -> stmt.bindNull(index)
                is String -> stmt.bindText(index, arg)
                is Int -> stmt.bindInt(index, arg)
                is Long -> stmt.bindLong(index, arg)
                is Double -> stmt.bindDouble(index, arg)
                is Float -> stmt.bindDouble(index, arg.toDouble())
                is Boolean -> stmt.bindInt(index, if (arg) 1 else 0)
                is ByteArray -> stmt.bindBlob(index, arg)
                else -> stmt.bindText(index, arg.toString())
            }
        }
    }

    private fun exec(sql: String, vararg args: Any?) {
        conn.prepare(sql).use { stmt -> bindAll(stmt, args.toList()); stmt.step() }
    }

    private fun <T> query(sql: String, args: List<Any?> = emptyList(), mapper: (SQLiteStatement) -> T): List<T> {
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

    private var txDepth = 0
    private fun <T> tx(block: () -> T): T {
        if (txDepth > 0) return block()
        exec("BEGIN IMMEDIATE"); txDepth++
        try {
            val r = block(); exec("COMMIT"); return r
        } catch (e: Throwable) {
            try { exec("ROLLBACK") } catch (ignored: Exception) {}
            throw e
        } finally { txDepth-- }
    }

    private fun SQLiteStatement.textOrNull(i: Int): String? = if (isNull(i)) null else getText(i)
    private fun SQLiteStatement.longOrNull(i: Int): Long? = if (isNull(i)) null else getLong(i)
    private fun SQLiteStatement.blobOrNull(i: Int): ByteArray? = if (isNull(i)) null else getBlob(i)

    fun getMeta(key: String): String? = lock.withLock {
        queryOne("SELECT value FROM ai_meta WHERE key=?", listOf(key)) { it.textOrNull(0) }
    }

    fun setMeta(key: String, value: String?) = lock.withLock {
        if (value == null) exec("DELETE FROM ai_meta WHERE key=?", key)
        else exec(
            "INSERT INTO ai_meta(key,value) VALUES(?,?) ON CONFLICT(key) DO UPDATE SET value=excluded.value",
            key, value,
        )
    }

    /** Wipe every AI index table (models are deleted separately). */
    fun clearAll() = lock.withLock {
        tx {
            listOf("suggestions", "embeddings", "faces", "persons", "ocr_text", "ai_jobs", "ai_processed")
                .forEach { exec("DELETE FROM $it") }
            // Also forget persisted flags (paused etc.): a later re-enable
            // must start unpaused, not inherit the pre-wipe state.
            exec("DELETE FROM ai_meta")
        }
    }

    fun counts(): Map<String, Int> = lock.withLock {
        mapOf(
            "suggestions" to countOf("suggestions"),
            "embeddings" to countOf("embeddings"),
            "faces" to countOf("faces WHERE excluded=0"),
            // Same口径 as persons(): named groups plus groups with faces;
            // empty unnamed orphans are not counted (and are cleaned up).
            "persons" to countOf(
                "persons p WHERE p.name IS NOT NULL OR EXISTS " +
                    "(SELECT 1 FROM faces f WHERE f.person_id=p.id AND f.excluded=0)",
            ),
            "ocr" to countOf("ocr_text"),
        )
    }

    private fun countOf(tableWhere: String): Int =
        queryOne("SELECT COUNT(*) FROM $tableWhere") { it.getLong(0).toInt() } ?: 0

    // ------------------------------------------------------------ queue

    /**
     * Enqueue [kinds] for assets whose file version differs from the last
     * processed version (or that were never processed). Returns how many
     * jobs were newly queued.
     *
     * Batched: two chunked IN queries load processed/job state for the
     * whole library instead of 2 queries per asset+kind (N+1), and only
     * rows that actually change are written — calling this on every UI
     * refresh is cheap when nothing changed.
     *
     * Failure policy: a job that failed terminally (attempts exhausted)
     * for the *same* file version is never auto re-queued; it needs a
     * file change or the manual "retry failed" action. A job waiting out
     * its backoff (status queued, next_attempt_at in the future) is left
     * alone. Queued/running jobs only get their target version refreshed
     * when the file changed underneath them.
     */
    fun enqueueChanged(
        assets: List<Triple<Long, Long, Long>>, // id, mtimeMs, sizeBytes
        kinds: List<String>,
    ): Int = lock.withLock {
        if (assets.isEmpty() || kinds.isEmpty()) return@withLock 0
        val now = System.currentTimeMillis()
        val ids = assets.map { it.first }
        // (assetId, kind) -> (mtime, size) last processed successfully.
        val processed = HashMap<Pair<Long, String>, Pair<Long, Long>>()
        // (assetId, kind) -> (status, attempts, fileMtime, fileSize)
        val jobs = HashMap<Pair<Long, String>, JobRow>()
        for (chunk in ids.chunked(400)) {
            val marks = chunk.joinToString(",") { "?" }
            query(
                "SELECT asset_id, kind, mtime_ms, size_bytes FROM ai_processed WHERE asset_id IN ($marks)",
                chunk,
            ) { Triple(it.getLong(0), it.getText(1), it.getLong(2) to it.getLong(3)) }
                .forEach { (id, kind, version) -> processed[id to kind] = version }
            query(
                "SELECT asset_id, kind, status, attempts, file_mtime_ms, file_size_bytes " +
                    "FROM ai_jobs WHERE asset_id IN ($marks)",
                chunk,
            ) {
                Triple(
                    it.getLong(0), it.getText(1),
                    JobRow(it.getText(2), it.getLong(3).toInt(), it.getLong(4), it.getLong(5)),
                )
            }.forEach { (id, kind, row) -> jobs[id to kind] = row }
        }
        var added = 0
        tx {
            for ((assetId, mtime, size) in assets) {
                for (kind in kinds) {
                    val key = assetId to kind
                    val done = processed[key]
                    if (done != null && done.first == mtime && done.second == size) continue
                    val existing = jobs[key]
                    when {
                        existing == null -> {
                            exec(
                                """INSERT INTO ai_jobs(asset_id,kind,status,attempts,last_error,updated_at,
                                     next_attempt_at,file_mtime_ms,file_size_bytes)
                                   VALUES(?,?,'queued',0,NULL,?,0,?,?)""",
                                assetId, kind, now, mtime, size,
                            )
                            added++
                        }
                        existing.status == "queued" || existing.status == "running" -> {
                            // Refresh the target version only; attempts and
                            // backoff are preserved.
                            if (existing.fileMtimeMs != mtime || existing.fileSizeBytes != size) {
                                exec(
                                    "UPDATE ai_jobs SET file_mtime_ms=?, file_size_bytes=? WHERE asset_id=? AND kind=?",
                                    mtime, size, assetId, kind,
                                )
                            }
                        }
                        existing.status == "failed" &&
                            existing.fileMtimeMs == mtime && existing.fileSizeBytes == size &&
                            AiRetryPolicy.isTerminal(existing.attempts) -> {
                            // Same version, attempts exhausted: manual retry only.
                        }
                        else -> {
                            // Done-but-file-changed, or failed for an older
                            // version: queue afresh with attempts reset.
                            exec(
                                """UPDATE ai_jobs SET status='queued', attempts=0, last_error=NULL,
                                     updated_at=?, next_attempt_at=0, file_mtime_ms=?, file_size_bytes=?
                                   WHERE asset_id=? AND kind=?""",
                                now, mtime, size, assetId, kind,
                            )
                            added++
                        }
                    }
                }
            }
        }
        added
    }

    private data class JobRow(
        val status: String, val attempts: Int, val fileMtimeMs: Long, val fileSizeBytes: Long,
    )

    /** Force re-queue everything for [kinds] (e.g. after model download). Batched like [enqueueChanged]. */
    fun enqueueAll(assetIds: List<Long>, kinds: List<String>, onlyMissing: Boolean): Int = lock.withLock {
        if (assetIds.isEmpty() || kinds.isEmpty()) return@withLock 0
        val now = System.currentTimeMillis()
        val processedDone = HashSet<Pair<Long, String>>()
        val jobStatus = HashMap<Pair<Long, String>, String>()
        for (chunk in assetIds.chunked(400)) {
            val marks = chunk.joinToString(",") { "?" }
            if (onlyMissing) {
                query(
                    "SELECT asset_id, kind FROM ai_processed WHERE status='done' AND asset_id IN ($marks)",
                    chunk,
                ) { it.getLong(0) to it.getText(1) }.forEach { processedDone.add(it) }
            }
            query(
                "SELECT asset_id, kind, status FROM ai_jobs WHERE asset_id IN ($marks)", chunk,
            ) { Triple(it.getLong(0), it.getText(1), it.getText(2)) }
                .forEach { (id, kind, status) -> jobStatus[id to kind] = status }
        }
        var added = 0
        tx {
            for (assetId in assetIds) for (kind in kinds) {
                val key = assetId to kind
                if (onlyMissing && key in processedDone) continue
                val existing = jobStatus[key]
                if (existing == "queued" || existing == "running") continue
                exec(
                    """INSERT INTO ai_jobs(asset_id,kind,status,attempts,last_error,updated_at,next_attempt_at)
                       VALUES(?,?,'queued',0,NULL,?,0)
                       ON CONFLICT(asset_id,kind) DO UPDATE SET status='queued', attempts=0,
                         last_error=NULL, updated_at=excluded.updated_at, next_attempt_at=0""",
                    assetId, kind, now,
                )
                added++
            }
        }
        added
    }

    /**
     * Pick the next due job (backoff elapsed), marking it running and
     * incrementing its attempt counter.
     */
    fun nextJob(nowMs: Long = System.currentTimeMillis()): AiJob? = lock.withLock {
        val job = queryOne(
            """SELECT asset_id, kind, attempts, file_mtime_ms, file_size_bytes FROM ai_jobs
               WHERE status='queued' AND next_attempt_at<=? ORDER BY updated_at, asset_id LIMIT 1""",
            listOf(nowMs),
        ) {
            AiJob(
                it.getLong(0), it.getText(1), it.getLong(2).toInt() + 1,
                it.getLong(3), it.getLong(4),
            )
        } ?: return null
        exec(
            "UPDATE ai_jobs SET status='running', attempts=attempts+1, updated_at=? WHERE asset_id=? AND kind=?",
            nowMs, job.assetId, job.kind,
        )
        job
    }

    /** Earliest time a queued job becomes due again (for worker wake-up), null when none waiting. */
    fun nextDueAt(): Long? = lock.withLock {
        queryOne(
            "SELECT MIN(next_attempt_at) FROM ai_jobs WHERE status='queued' AND next_attempt_at>0",
        ) { it.longOrNull(0) }
    }

    fun finishJob(job: AiJob, mtimeMs: Long, sizeBytes: Long, error: String?) = lock.withLock {
        val now = System.currentTimeMillis()
        tx {
            if (error == null) {
                exec(
                    """UPDATE ai_jobs SET status='done', last_error=NULL, next_attempt_at=0,
                         file_mtime_ms=?, file_size_bytes=?, updated_at=? WHERE asset_id=? AND kind=?""",
                    mtimeMs, sizeBytes, now, job.assetId, job.kind,
                )
                exec(
                    """INSERT INTO ai_processed(asset_id,kind,mtime_ms,size_bytes,status,updated_at)
                       VALUES(?,?,?,?, 'done', ?)
                       ON CONFLICT(asset_id,kind) DO UPDATE SET mtime_ms=excluded.mtime_ms,
                         size_bytes=excluded.size_bytes, status='done', updated_at=excluded.updated_at""",
                    job.assetId, job.kind, mtimeMs, sizeBytes, now,
                )
            } else {
                // Bounded automatic retry with backoff; once attempts are
                // exhausted the job stays 'failed' for this file version
                // until the file changes or the user retries manually.
                val backoff = AiRetryPolicy.backoffMs(job.attempts)
                if (backoff != null) {
                    exec(
                        """UPDATE ai_jobs SET status='queued', last_error=?, next_attempt_at=?,
                             file_mtime_ms=?, file_size_bytes=?, updated_at=?
                           WHERE asset_id=? AND kind=?""",
                        error.take(300), now + backoff, mtimeMs, sizeBytes, now,
                        job.assetId, job.kind,
                    )
                } else {
                    exec(
                        """UPDATE ai_jobs SET status='failed', last_error=?, next_attempt_at=0,
                             file_mtime_ms=?, file_size_bytes=?, updated_at=?
                           WHERE asset_id=? AND kind=?""",
                        error.take(300), mtimeMs, sizeBytes, now, job.assetId, job.kind,
                    )
                }
            }
        }
    }

    /**
     * Mark a job as not-processed because its model is missing: back to
     * queued (due immediately, attempt not counted) instead of 'done', so
     * it runs once the model is downloaded. Never records ai_processed.
     */
    fun deferJob(job: AiJob, reason: String) = lock.withLock {
        exec(
            // Deferred into the future so other kinds keep flowing
            // instead of the missing-model kind head-of-line blocking.
            """UPDATE ai_jobs SET status='queued', attempts=MAX(0, attempts-1),
                 last_error=?, next_attempt_at=?, updated_at=? WHERE asset_id=? AND kind=?""",
            reason.take(300), System.currentTimeMillis() + 60_000,
            System.currentTimeMillis(), job.assetId, job.kind,
        )
    }

    fun queueStats(): QueueStats = lock.withLock {
        val rows = query("SELECT status, COUNT(*) FROM ai_jobs GROUP BY status") {
            it.getText(0) to it.getLong(1).toInt()
        }.toMap()
        QueueStats(
            queued = rows["queued"] ?: 0,
            running = rows["running"] ?: 0,
            done = rows["done"] ?: 0,
            failed = rows["failed"] ?: 0,
        )
    }

    /** Manual retry: reset attempts/backoff for terminally failed jobs. */
    fun requeueFailed(): Int = lock.withLock {
        val n = countOf("ai_jobs WHERE status='failed'")
        exec(
            "UPDATE ai_jobs SET status='queued', attempts=0, next_attempt_at=0, updated_at=? WHERE status='failed'",
            System.currentTimeMillis(),
        )
        n
    }

    // ------------------------------------------------------------ suggestions

    /**
     * Store fresh suggestions for an asset. Categories the user already
     * rejected stay rejected (never re-suggested); accepted ones stay
     * accepted. Pending rows for categories no longer suggested are dropped.
     */
    fun saveSuggestions(
        assetId: Long,
        fresh: List<Suggestion>,
        fileMtimeMs: Long = 0L,
        fileSizeBytes: Long = 0L,
    ) = lock.withLock {
        tx {
            val existing = query(
                "SELECT category, status FROM suggestions WHERE asset_id=?", listOf(assetId),
            ) { it.getText(0) to it.getText(1) }.toMap()
            val freshCats = fresh.map { it.category }.toSet()
            for ((cat, status) in existing) {
                if (status == "pending" && cat !in freshCats) {
                    exec("DELETE FROM suggestions WHERE asset_id=? AND category=?", assetId, cat)
                }
            }
            for (s in fresh) {
                val prev = existing[s.category]
                if (prev == "rejected" || prev == "accepted") {
                    // Refresh scores but keep the user's decision.
                    exec(
                        "UPDATE suggestions SET confidence=?, similarity=?, model=?, updated_at=?, " +
                            "file_mtime_ms=?, file_size_bytes=? WHERE asset_id=? AND category=?",
                        s.confidence, s.similarity, s.model, s.updatedAt,
                        fileMtimeMs, fileSizeBytes, assetId, s.category,
                    )
                } else {
                    exec(
                        """INSERT INTO suggestions(asset_id,category,confidence,similarity,status,model,updated_at,
                             file_mtime_ms,file_size_bytes)
                           VALUES(?,?,?,?, 'pending', ?, ?, ?, ?)
                           ON CONFLICT(asset_id,category) DO UPDATE SET confidence=excluded.confidence,
                             similarity=excluded.similarity, model=excluded.model, updated_at=excluded.updated_at,
                             file_mtime_ms=excluded.file_mtime_ms, file_size_bytes=excluded.file_size_bytes""",
                        assetId, s.category, s.confidence, s.similarity, s.model, s.updatedAt,
                        fileMtimeMs, fileSizeBytes,
                    )
                }
            }
        }
    }

    private fun mapSuggestion(stmt: SQLiteStatement) = Suggestion(
        assetId = stmt.getLong(0), category = stmt.getText(1),
        confidence = stmt.getDouble(2), similarity = stmt.getDouble(3),
        status = stmt.getText(4), model = stmt.getText(5), updatedAt = stmt.getLong(6),
        fileMtimeMs = stmt.getLong(7), fileSizeBytes = stmt.getLong(8),
    )

    private val suggestionColumns =
        "asset_id,category,confidence,similarity,status,model,updated_at,file_mtime_ms,file_size_bytes"

    /**
     * Pending rows below [SuggestionGate.SIMILARITY_FLOOR] are legacy
     * forced guesses stored before the absolute floor existed; they are
     * filtered at read time everywhere pending suggestions surface, so
     * upgrading hides them without deleting data. Accepted/rejected rows
     * are the user's decisions and are never hidden by the floor.
     */
    fun suggestionsForAsset(assetId: Long): List<Suggestion> = lock.withLock {
        query(
            "SELECT $suggestionColumns FROM suggestions WHERE asset_id=? " +
                "AND (status!='pending' OR similarity>=?) ORDER BY confidence DESC",
            listOf(assetId, SuggestionGate.SIMILARITY_FLOOR), ::mapSuggestion,
        )
    }

    fun pendingSuggestions(
        category: String? = null,
        limit: Int = 500,
        offset: Int = 0,
    ): List<Suggestion> = lock.withLock {
        if (category == null) query(
            "SELECT $suggestionColumns FROM suggestions WHERE status='pending' " +
                "AND similarity>=? " +
                "ORDER BY confidence DESC, asset_id, category LIMIT ? OFFSET ?",
            listOf(SuggestionGate.SIMILARITY_FLOOR, limit, offset), ::mapSuggestion,
        ) else query(
            "SELECT $suggestionColumns FROM suggestions WHERE status='pending' AND category=? " +
                "AND similarity>=? " +
                "ORDER BY confidence DESC, asset_id, category LIMIT ? OFFSET ?",
            listOf(category, SuggestionGate.SIMILARITY_FLOOR, limit, offset), ::mapSuggestion,
        )
    }

    /** Every pending suggestion (paged internally), for batch accept/reject. */
    fun allPendingSuggestions(category: String? = null): List<Suggestion> {
        val out = ArrayList<Suggestion>()
        var offset = 0
        while (true) {
            val page = pendingSuggestions(category, 500, offset)
            out.addAll(page)
            if (page.size < 500) return out
            offset += page.size
        }
    }

    fun pendingCountByCategory(): Map<String, Int> = lock.withLock {
        query(
            "SELECT category, COUNT(*) FROM suggestions WHERE status='pending' " +
                "AND similarity>=? GROUP BY category",
            listOf(SuggestionGate.SIMILARITY_FLOOR),
        ) { it.getText(0) to it.getLong(1).toInt() }.toMap()
    }

    /** Assets having a suggestion (pending or accepted) in [category]. */
    fun assetIdsForCategory(category: String): List<Long> = lock.withLock {
        query(
            """SELECT asset_id FROM suggestions
               WHERE category=? AND (status='accepted'
                 OR (status='pending' AND similarity>=?))
               ORDER BY confidence DESC""",
            listOf(category, SuggestionGate.SIMILARITY_FLOOR),
        ) { it.getLong(0) }
    }

    fun setSuggestionStatus(assetId: Long, category: String, status: String) = lock.withLock {
        exec(
            "UPDATE suggestions SET status=?, updated_at=? WHERE asset_id=? AND category=?",
            status, System.currentTimeMillis(), assetId, category,
        )
    }

    /** Batch status update in one transaction; returns rows actually updated. */
    fun setSuggestionStatuses(items: Collection<Pair<Long, String>>, status: String): Int =
        lock.withLock {
            var updated = 0
            val now = System.currentTimeMillis()
            tx {
                for ((assetId, category) in items) {
                    val exists = queryOne(
                        "SELECT COUNT(*) FROM suggestions WHERE asset_id=? AND category=? AND status='pending'",
                        listOf(assetId, category),
                    ) { it.getLong(0) } ?: 0
                    if (exists > 0) {
                        exec(
                            "UPDATE suggestions SET status=?, updated_at=? WHERE asset_id=? AND category=?",
                            status, now, assetId, category,
                        )
                        updated++
                    }
                }
            }
            updated
        }

    /**
     * Keep suggestion state in sync with manual tag edits: adding a tag
     * that matches a category marks the suggestion accepted (even if it
     * was rejected — the user just applied it by hand); removing such a
     * tag returns an accepted suggestion to pending so it can be
     * re-decided instead of claiming "accepted" with no tag present.
     */
    fun syncTagDecision(assetIds: Collection<Long>, category: String, tagPresent: Boolean) =
        lock.withLock {
            if (assetIds.isEmpty()) return@withLock
            val now = System.currentTimeMillis()
            tx {
                for (chunk in assetIds.chunked(400)) {
                    val marks = chunk.joinToString(",") { "?" }
                    if (tagPresent) {
                        exec(
                            "UPDATE suggestions SET status='accepted', updated_at=? " +
                                "WHERE category=? AND status!='accepted' AND asset_id IN ($marks)",
                            now, category, *chunk.map { it as Any? }.toTypedArray(),
                        )
                    } else {
                        exec(
                            "UPDATE suggestions SET status='pending', updated_at=? " +
                                "WHERE category=? AND status='accepted' AND asset_id IN ($marks)",
                            now, category, *chunk.map { it as Any? }.toTypedArray(),
                        )
                    }
                }
            }
        }

    // ------------------------------------------------------------ embeddings

    fun saveEmbedding(assetId: Long, vec: FloatArray, model: String) = lock.withLock {
        exec(
            """INSERT INTO embeddings(asset_id,dim,vec,model,updated_at) VALUES(?,?,?,?,?)
               ON CONFLICT(asset_id) DO UPDATE SET dim=excluded.dim, vec=excluded.vec,
                 model=excluded.model, updated_at=excluded.updated_at""",
            assetId, vec.size, floatsToBytes(vec), model, System.currentTimeMillis(),
        )
    }

    fun allEmbeddings(): List<Pair<Long, FloatArray>> = lock.withLock {
        query("SELECT asset_id, vec FROM embeddings") { it.getLong(0) to bytesToFloats(it.getBlob(1)) }
    }

    fun embeddingCount(): Int = lock.withLock { countOf("embeddings") }

    // ------------------------------------------------------------ persons / faces

    fun persons(): List<Person> = lock.withLock {
        query(
            """SELECT p.id, p.name,
                      (SELECT COUNT(*) FROM faces f WHERE f.person_id=p.id AND f.excluded=0),
                      (SELECT COUNT(DISTINCT f.asset_id) FROM faces f WHERE f.person_id=p.id AND f.excluded=0)
               FROM persons p
               WHERE p.name IS NOT NULL OR EXISTS
                 (SELECT 1 FROM faces f WHERE f.person_id=p.id AND f.excluded=0)
               ORDER BY p.name IS NULL, p.name, p.id""",
        ) { stmt ->
            val id = stmt.getLong(0)
            val cover = queryOne(
                """SELECT asset_id, x, y, w, h FROM faces
                   WHERE person_id=? AND excluded=0 ORDER BY score DESC LIMIT 1""",
                listOf(id),
            ) {
                it.getLong(0) to floatArrayOf(
                    it.getDouble(1).toFloat(), it.getDouble(2).toFloat(),
                    it.getDouble(3).toFloat(), it.getDouble(4).toFloat(),
                )
            }
            Person(
                id = id, name = stmt.textOrNull(1),
                faceCount = stmt.getLong(2).toInt(), assetCount = stmt.getLong(3).toInt(),
                coverAssetId = cover?.first, coverBox = cover?.second,
            )
        }
    }

    fun createPerson(name: String? = null): Long = lock.withLock {
        insert("INSERT INTO persons(name, created_at) VALUES(?,?)", name, System.currentTimeMillis())
    }

    fun renamePerson(personId: Long, name: String?) = lock.withLock {
        exec("UPDATE persons SET name=? WHERE id=?", name?.trim()?.ifBlank { null }, personId)
    }

    /** Merge [fromId] into [intoId]; the source person row is removed. */
    fun mergePersons(intoId: Long, fromId: Long) = lock.withLock {
        if (intoId == fromId) return@withLock
        tx {
            // Keep a name if the target has none.
            val intoName = queryOne("SELECT name FROM persons WHERE id=?", listOf(intoId)) { it.textOrNull(0) }
            val fromName = queryOne("SELECT name FROM persons WHERE id=?", listOf(fromId)) { it.textOrNull(0) }
            if (intoName.isNullOrBlank() && !fromName.isNullOrBlank()) {
                exec("UPDATE persons SET name=? WHERE id=?", fromName, intoId)
            }
            exec("UPDATE faces SET person_id=? WHERE person_id=?", intoId, fromId)
            exec("DELETE FROM persons WHERE id=?", fromId)
        }
    }

    /**
     * Split selected faces into a new unnamed person. Returns new id, or
     * -1 (changing nothing) when any face is missing/excluded or — when
     * [expectedPersonId] is given — does not belong to that person. This
     * guards against stale UI selections splitting another person's faces.
     */
    fun splitFaces(faceIds: Collection<Long>, expectedPersonId: Long? = null): Long =
        lock.withLock {
            val ids = faceIds.distinct()
            if (ids.isEmpty()) return@withLock -1L
            tx {
                val owners = ArrayList<Long>()
                for (faceId in ids) {
                    val owner = queryOne(
                        "SELECT person_id FROM faces WHERE id=? AND excluded=0", listOf(faceId),
                    ) { it.longOrNull(0) }
                    // queryOne returns null both for "no row" and NULL owner;
                    // distinguish via a count check.
                    val exists = queryOne(
                        "SELECT COUNT(*) FROM faces WHERE id=? AND excluded=0", listOf(faceId),
                    ) { it.getLong(0) } ?: 0
                    if (exists == 0L) return@tx -1L
                    if (expectedPersonId != null && owner != expectedPersonId) return@tx -1L
                    if (owner != null) owners.add(owner)
                }
                val newId = insert(
                    "INSERT INTO persons(name, created_at) VALUES(NULL,?)", System.currentTimeMillis(),
                )
                for (faceId in ids) {
                    exec("UPDATE faces SET person_id=? WHERE id=? AND excluded=0", newId, faceId)
                }
                // Only the source persons can have been emptied by the split.
                cleanupOrphanPersons(owners)
                newId
            }
        }

    /**
     * Delete the given unnamed persons if they have no remaining
     * (non-excluded) faces, so exclusions/splits/re-detection never
     * leave orphan groups behind. Named persons are kept even when
     * empty (user-created identity). Caller must hold [lock].
     *
     * Deliberately scoped to [candidateIds] (the persons the current
     * operation may have emptied) instead of sweeping the whole table:
     * a global sweep also deleted freshly created unnamed persons that
     * simply had no faces YET — e.g. createPerson() for two groups,
     * then replaceFaces() for the first group deleted the second
     * group, and replaceFaces() for it then failed the faces.person_id
     * FOREIGN KEY. Empty unnamed rows are invisible in persons() /
     * counts() anyway, so not sweeping unrelated rows is harmless.
     */
    private fun cleanupOrphanPersons(candidateIds: Collection<Long>) {
        for (personId in candidateIds.distinct()) {
            if (personId <= 0) continue
            exec(
                """UPDATE faces SET person_id=NULL WHERE excluded=1 AND person_id=?
                     AND EXISTS (SELECT 1 FROM persons p WHERE p.id=? AND p.name IS NULL)
                     AND NOT EXISTS
                        (SELECT 1 FROM faces f WHERE f.person_id=? AND f.excluded=0)""",
                personId, personId, personId,
            )
            exec(
                """DELETE FROM persons WHERE id=? AND name IS NULL AND NOT EXISTS
                     (SELECT 1 FROM faces f WHERE f.person_id=persons.id AND f.excluded=0)""",
                personId,
            )
        }
    }

    /** Excluded face boxes for an asset (with the person they were removed from). */
    fun excludedBoxes(assetId: Long): List<Pair<FloatArray, Long?>> = lock.withLock {
        query(
            "SELECT x,y,w,h,person_id FROM faces WHERE asset_id=? AND excluded=1",
            listOf(assetId),
        ) {
            floatArrayOf(
                it.getDouble(0).toFloat(), it.getDouble(1).toFloat(),
                it.getDouble(2).toFloat(), it.getDouble(3).toFloat(),
            ) to it.longOrNull(4)
        }
    }

    fun deletePerson(personId: Long) = lock.withLock {
        tx {
            exec("UPDATE faces SET person_id=NULL WHERE person_id=?", personId)
            exec("DELETE FROM persons WHERE id=?", personId)
        }
    }

    /** Person centroids (mean embedding, normalized) for clustering. */
    fun personCentroids(): Map<Long, FloatArray> = lock.withLock {
        val rows = query(
            "SELECT person_id, embedding FROM faces WHERE person_id IS NOT NULL AND excluded=0 AND embedding IS NOT NULL",
        ) { it.getLong(0) to bytesToFloats(it.getBlob(1)) }
        rows.groupBy({ it.first }, { it.second }).mapValues { (_, vecs) ->
            val dim = vecs.first().size
            val mean = FloatArray(dim)
            for (v in vecs) for (i in 0 until dim) mean[i] += v[i]
            normalize(mean)
            mean
        }
    }

    /**
     * Replace detected faces of an asset with [fresh] (personId/embedding
     * already assigned by the clustering step). Faces the user removed
     * (excluded) are kept and suppress overlapping fresh detections, so a
     * removed photo is never re-added to a person on re-detection.
     */
    fun replaceFaces(assetId: Long, fresh: List<FaceRecord>, embeddings: List<FloatArray?>) = lock.withLock {
        tx {
            val excluded = query(
                "SELECT x,y,w,h FROM faces WHERE asset_id=? AND excluded=1", listOf(assetId),
            ) {
                floatArrayOf(
                    it.getDouble(0).toFloat(), it.getDouble(1).toFloat(),
                    it.getDouble(2).toFloat(), it.getDouble(3).toFloat(),
                )
            }
            // Persons owning this asset's current faces: re-detection may
            // empty their group, so they are orphan-cleanup candidates.
            val previousOwners = query(
                "SELECT DISTINCT person_id FROM faces " +
                    "WHERE asset_id=? AND excluded=0 AND person_id IS NOT NULL",
                listOf(assetId),
            ) { it.getLong(0) }
            exec("DELETE FROM faces WHERE asset_id=? AND excluded=0", assetId)
            val now = System.currentTimeMillis()
            fresh.forEachIndexed { i, face ->
                val suppressed = excluded.any { box ->
                    iou(box, floatArrayOf(face.x, face.y, face.w, face.h)) > 0.3f
                }
                if (suppressed) return@forEachIndexed
                // Only positive ids are persons; 0/negative means unassigned.
                val personId = face.personId?.takeIf { it > 0 }
                if (personId != null) {
                    // The clustering step assigns person ids before this
                    // call (createPerson / centroid match), but the row
                    // may be gone by now (merged/deleted from the UI
                    // while inference ran, or never created by the
                    // caller). Recreate it as an unnamed group instead
                    // of failing the whole replace on the
                    // faces.person_id FOREIGN KEY and losing the faces.
                    exec(
                        "INSERT OR IGNORE INTO persons(id,name,created_at) VALUES(?,NULL,?)",
                        personId, now,
                    )
                }
                exec(
                    """INSERT INTO faces(asset_id,person_id,x,y,w,h,score,embedding,excluded,created_at)
                       VALUES(?,?,?,?,?,?,?,?,0,?)""",
                    assetId, personId, face.x.toDouble(), face.y.toDouble(),
                    face.w.toDouble(), face.h.toDouble(), face.score,
                    embeddings.getOrNull(i)?.let { floatsToBytes(it) }, now,
                )
            }
            // Re-detection may have emptied a group (faces moved/suppressed):
            // do not leave orphan unnamed persons behind. Scoped to the
            // previous owners plus the fresh assignments (a fresh person
            // whose only face was suppressed is an orphan too) — never a
            // global sweep, which would delete unrelated persons that
            // were created but have no faces yet.
            cleanupOrphanPersons(
                previousOwners + fresh.mapNotNull { it.personId?.takeIf { id -> id > 0 } },
            )
        }
    }

    private fun mapFace(stmt: SQLiteStatement) = FaceRecord(
        id = stmt.getLong(0), assetId = stmt.getLong(1), personId = stmt.longOrNull(2),
        x = stmt.getDouble(3).toFloat(), y = stmt.getDouble(4).toFloat(),
        w = stmt.getDouble(5).toFloat(), h = stmt.getDouble(6).toFloat(),
        score = stmt.getDouble(7), excluded = stmt.getLong(8) != 0L,
    )

    fun facesForAsset(assetId: Long): List<FaceRecord> = lock.withLock {
        query(
            """SELECT id,asset_id,person_id,x,y,w,h,score,excluded FROM faces
               WHERE asset_id=? AND excluded=0 ORDER BY score DESC""",
            listOf(assetId), ::mapFace,
        )
    }

    fun facesForPerson(personId: Long): List<FaceRecord> = lock.withLock {
        query(
            """SELECT id,asset_id,person_id,x,y,w,h,score,excluded FROM faces
               WHERE person_id=? AND excluded=0 ORDER BY score DESC""",
            listOf(personId), ::mapFace,
        )
    }

    fun assetIdsForPerson(personId: Long): List<Long> = lock.withLock {
        query(
            "SELECT DISTINCT asset_id FROM faces WHERE person_id=? AND excluded=0",
            listOf(personId),
        ) { it.getLong(0) }
    }

    /**
     * Remove a face from its person permanently (persisted exclusion).
     * person_id is kept on the excluded row so re-detection can match the
     * exclusion to that person before clustering; all person queries
     * filter excluded=0.
     */
    fun excludeFace(faceId: Long) = lock.withLock {
        tx {
            val owner = queryOne(
                "SELECT person_id FROM faces WHERE id=?", listOf(faceId),
            ) { it.longOrNull(0) }
            exec("UPDATE faces SET excluded=1 WHERE id=?", faceId)
            cleanupOrphanPersons(listOfNotNull(owner))
        }
    }

    /** Remove all faces of [assetId] from [personId] permanently. */
    fun excludeAssetFromPerson(assetId: Long, personId: Long) = lock.withLock {
        tx {
            exec(
                "UPDATE faces SET excluded=1 WHERE asset_id=? AND person_id=?",
                assetId, personId,
            )
            cleanupOrphanPersons(listOf(personId))
        }
    }

    // ------------------------------------------------------------ OCR

    fun saveOcr(assetId: Long, maskedText: String, confidence: Double, model: String) = lock.withLock {
        exec(
            """INSERT INTO ocr_text(asset_id,text,confidence,model,updated_at) VALUES(?,?,?,?,?)
               ON CONFLICT(asset_id) DO UPDATE SET text=excluded.text,
                 confidence=excluded.confidence, model=excluded.model, updated_at=excluded.updated_at""",
            assetId, maskedText, confidence, model, System.currentTimeMillis(),
        )
    }

    fun ocrForAsset(assetId: Long): OcrRecord? = lock.withLock {
        queryOne(
            "SELECT asset_id,text,confidence,updated_at FROM ocr_text WHERE asset_id=?",
            listOf(assetId),
        ) { OcrRecord(it.getLong(0), it.getText(1), it.getDouble(2), it.getLong(3)) }
    }

    fun searchOcr(queryText: String, limit: Int = 200): List<Long> = lock.withLock {
        val q = queryText.trim()
        if (q.isEmpty()) return@withLock emptyList()
        query(
            "SELECT asset_id FROM ocr_text WHERE text LIKE ? ESCAPE '\\' LIMIT ?",
            listOf("%" + q.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%", limit),
        ) { it.getLong(0) }
    }

    override fun close() = lock.withLock {
        try { conn.close() } catch (ignored: Exception) {}
    }

    companion object {
        fun floatsToBytes(vec: FloatArray): ByteArray {
            val buf = ByteBuffer.allocate(vec.size * 4).order(ByteOrder.LITTLE_ENDIAN)
            vec.forEach { buf.putFloat(it) }
            return buf.array()
        }

        fun bytesToFloats(bytes: ByteArray): FloatArray {
            val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
            return FloatArray(bytes.size / 4) { buf.getFloat(it * 4) }
        }

        fun normalize(vec: FloatArray): FloatArray {
            var norm = 0.0
            for (v in vec) norm += v.toDouble() * v
            norm = kotlin.math.sqrt(norm)
            if (norm > 0) for (i in vec.indices) vec[i] = (vec[i] / norm).toFloat()
            return vec
        }

        fun cosine(a: FloatArray, b: FloatArray): Double {
            var dot = 0.0
            val n = minOf(a.size, b.size)
            for (i in 0 until n) dot += a[i].toDouble() * b[i]
            return dot // inputs are normalized
        }

        fun iou(a: FloatArray, b: FloatArray): Float {
            val x1 = maxOf(a[0], b[0]); val y1 = maxOf(a[1], b[1])
            val x2 = minOf(a[0] + a[2], b[0] + b[2]); val y2 = minOf(a[1] + a[3], b[1] + b[3])
            val inter = maxOf(0f, x2 - x1) * maxOf(0f, y2 - y1)
            val union = a[2] * a[3] + b[2] * b[3] - inter
            return if (union > 0) inter / union else 0f
        }
    }
}
