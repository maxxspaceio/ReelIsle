package dev.reelisle.data

import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import dev.reelisle.core.Hashing
import dev.reelisle.model.BackupInfo
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

internal const val SCHEMA_VERSION = 2

internal fun backupDir(dataDir: Path): Path = dataDir.resolve("backups")

internal fun backupStamp(): String =
    DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss")
        .withZone(ZoneId.systemDefault()).format(Instant.now())

internal fun manifestPath(backupFile: Path): Path =
    backupFile.resolveSibling(backupFile.fileName.toString() + ".json")

internal fun writeBackupManifest(
    backupFile: Path, createdAt: Long, assetCount: Int, schemaVersion: Int,
) {
    val sha = Hashing.sha256File(backupFile) ?: ""
    val bytes = try { Files.size(backupFile) } catch (e: Exception) { 0L }
    val json = """{"createdAt":$createdAt,"assetCount":$assetCount,""" +
        """"schemaVersion":$schemaVersion,"bytes":$bytes,"sha256":"$sha"}"""
    Files.writeString(manifestPath(backupFile), json)
}

internal fun readBackupInfo(backupFile: Path): BackupInfo {
    var createdAt = try {
        Files.getLastModifiedTime(backupFile).toMillis()
    } catch (e: Exception) { 0L }
    var assetCount = 0
    var schemaVersion = 0
    var valid = true
    val manifest = manifestPath(backupFile)
    if (Files.exists(manifest)) {
        try {
            val text = Files.readString(manifest)
            fun longField(name: String): Long? =
                Regex(""""$name"\s*:\s*(\d+)""").find(text)?.groupValues?.get(1)?.toLongOrNull()
            createdAt = longField("createdAt") ?: createdAt
            assetCount = (longField("assetCount") ?: 0).toInt()
            schemaVersion = (longField("schemaVersion") ?: 0).toInt()
            val expectedSha = Regex(""""sha256"\s*:\s*"([0-9a-fA-F]*)"""")
                .find(text)?.groupValues?.get(1).orEmpty()
            if (expectedSha.isNotEmpty() &&
                !expectedSha.equals(Hashing.sha256File(backupFile) ?: "", ignoreCase = true)
            ) {
                valid = false
            }
        } catch (e: Exception) {
            valid = false
        }
    }
    return BackupInfo(
        path = backupFile.toString(), createdAt = createdAt,
        bytes = try { Files.size(backupFile) } catch (e: Exception) { 0L },
        assetCount = assetCount, schemaVersion = schemaVersion, valid = valid,
    )
}

/** Opens a backup read-only-ish and checks integrity + core tables. */
internal fun validateBackupFile(backupFile: Path): Boolean {
    if (!Files.isRegularFile(backupFile) || Files.size(backupFile) == 0L) return false
    if (!readBackupInfo(backupFile).valid) return false
    return try {
        val conn = BundledSQLiteDriver().open(backupFile.toString())
        try {
            var ok = false
            conn.prepare("PRAGMA quick_check").use { stmt ->
                if (stmt.step()) ok = stmt.getText(0) == "ok"
            }
            var tables = 0
            conn.prepare(
                "SELECT COUNT(*) FROM sqlite_master WHERE type='table' " +
                    "AND name IN ('assets','roots','tags','smart_folders')",
            ).use { stmt -> if (stmt.step()) tables = stmt.getInt(0) }
            var userVersion = 0
            conn.prepare("PRAGMA user_version").use { stmt ->
                if (stmt.step()) userVersion = stmt.getInt(0)
            }
            // Refuse backups from a newer schema than this build knows.
            ok && tables == 4 && userVersion <= SCHEMA_VERSION
        } finally {
            conn.close()
        }
    } catch (e: Exception) {
        false
    }
}

/** Keep the newest [keep] backups; never delete the last valid one. */
internal fun pruneBackups(dataDir: Path, keep: Int = 7) {
    val dir = backupDir(dataDir)
    if (!Files.isDirectory(dir)) return
    val files = Files.list(dir).use { stream ->
        stream.filter {
            val n = it.fileName.toString()
            n.endsWith(".db") && !n.endsWith(".ai.db")
        }.toList()
    }.sortedByDescending {
        try { Files.getLastModifiedTime(it).toMillis() } catch (e: Exception) { 0L }
    }
    if (files.size <= keep) return
    val newestValid = files.firstOrNull { readBackupInfo(it).valid }
    for (file in files.drop(keep)) {
        if (file == newestValid) continue
        runCatching { Files.deleteIfExists(file) }
        runCatching { Files.deleteIfExists(manifestPath(file)) }
        runCatching {
            Files.deleteIfExists(file.resolveSibling(file.fileName.toString() + ".ai.db"))
        }
    }
}

internal fun restoreMarker(dataDir: Path): Path = dataDir.resolve("restore-pending.txt")

/** Consistent snapshot via VACUUM INTO (includes WAL content). */
internal fun vacuumInto(src: Path, dst: Path): Boolean = try {
    Files.deleteIfExists(dst)
    val conn = BundledSQLiteDriver().open(src.toString())
    try {
        val literal = "'" + dst.toString().replace("'", "''") + "'"
        conn.prepare("VACUUM INTO $literal").use { it.step() }
    } finally {
        conn.close()
    }
    Files.isRegularFile(dst) && Files.size(dst) > 0
} catch (e: Exception) {
    false
}

/** Replace [dst] with [src] via temp file + atomic rename. */
internal fun atomicReplace(src: Path, dst: Path) {
    val tmp = dst.resolveSibling(dst.fileName.toString() + ".restore-tmp")
    Files.copy(src, tmp, StandardCopyOption.REPLACE_EXISTING)
    try {
        Files.move(tmp, dst, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
    } catch (e: Exception) {
        Files.move(tmp, dst, StandardCopyOption.REPLACE_EXISTING)
    }
}

/**
 * Applies a staged restore before the database is opened. The current
 * database is first copied to backups/pre-restore-*, so a bad restore
 * is itself reversible. Invalid backups are refused and the marker is
 * cleared with a note in restore-failed.txt.
 */
internal fun applyStagedRestoreIfAny(dataDir: Path) {
    val marker = restoreMarker(dataDir)
    if (!Files.exists(marker)) return
    val backupPath = try {
        Path.of(Files.readString(marker).trim())
    } catch (e: Exception) {
        null
    }
    try {
        if (backupPath == null || !validateBackupFile(backupPath)) {
            Files.writeString(
                dataDir.resolve("restore-failed.txt"),
                "备份校验失败，已取消恢复：$backupPath",
            )
            return
        }
        val db = dataDir.resolve("reelisle.db")
        Files.createDirectories(backupDir(dataDir))
        if (Files.exists(db)) {
            val safety = backupDir(dataDir)
                .resolve("reelisle-${backupStamp()}-pre-restore.db")
            // VACUUM INTO captures committed WAL content; raw copy of the
            // main file alone would silently drop it.
            if (!vacuumInto(db, safety)) {
                Files.copy(db, safety, StandardCopyOption.REPLACE_EXISTING)
                val wal = dataDir.resolve("reelisle.db-wal")
                if (Files.exists(wal)) {
                    Files.copy(
                        wal,
                        safety.resolveSibling(safety.fileName.toString() + "-wal"),
                        StandardCopyOption.REPLACE_EXISTING,
                    )
                }
            }
            writeBackupManifest(safety, System.currentTimeMillis(), 0, SCHEMA_VERSION)
            val aiDb = dataDir.resolve("ai.db")
            if (Files.exists(aiDb)) {
                vacuumInto(aiDb, safety.resolveSibling(safety.fileName.toString() + ".ai.db"))
            }
        }
        atomicReplace(backupPath, db)
        Files.deleteIfExists(dataDir.resolve("reelisle.db-wal"))
        Files.deleteIfExists(dataDir.resolve("reelisle.db-shm"))
        // Paired AI index: restore the companion snapshot when present so
        // asset ids and AI rows stay at the same point in time.
        val aiCompanion = backupPath.resolveSibling(
            backupPath.fileName.toString() + ".ai.db",
        )
        if (Files.isRegularFile(aiCompanion)) {
            atomicReplace(aiCompanion, dataDir.resolve("ai.db"))
            Files.deleteIfExists(dataDir.resolve("ai.db-wal"))
            Files.deleteIfExists(dataDir.resolve("ai.db-shm"))
        }
    } catch (e: Exception) {
        runCatching {
            Files.writeString(
                dataDir.resolve("restore-failed.txt"),
                "恢复失败，保留原库：${e.message}",
            )
        }
    } finally {
        runCatching { Files.deleteIfExists(marker) }
    }
}
