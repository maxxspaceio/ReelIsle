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
            ok && tables == 4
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
        stream.filter { it.fileName.toString().endsWith(".db") }.toList()
    }.sortedByDescending {
        try { Files.getLastModifiedTime(it).toMillis() } catch (e: Exception) { 0L }
    }
    if (files.size <= keep) return
    val newestValid = files.firstOrNull { readBackupInfo(it).valid }
    for (file in files.drop(keep)) {
        if (file == newestValid) continue
        runCatching { Files.deleteIfExists(file) }
        runCatching { Files.deleteIfExists(manifestPath(file)) }
    }
}

internal fun restoreMarker(dataDir: Path): Path = dataDir.resolve("restore-pending.txt")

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
            Files.copy(db, safety, StandardCopyOption.REPLACE_EXISTING)
            writeBackupManifest(safety, System.currentTimeMillis(), 0, SCHEMA_VERSION)
        }
        Files.copy(backupPath, db, StandardCopyOption.REPLACE_EXISTING)
        Files.deleteIfExists(dataDir.resolve("reelisle.db-wal"))
        Files.deleteIfExists(dataDir.resolve("reelisle.db-shm"))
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
