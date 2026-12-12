package dev.reelisle.core

import java.net.URLEncoder
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter

/** Where a trashed file ended up; enough information to undo. */
data class TrashResult(
    /** Path inside the trash (null on Windows system recycle bin: location unknown). */
    val trashedPath: String?,
    /** XDG .trashinfo path, when applicable. */
    val infoPath: String?,
    /** "windows-recycle-bin" | "xdg-trash" | "app-trash" */
    val mechanism: String,
)

/**
 * Platform-isolated recycle-bin handling (spec 8.1: never permanent delete).
 *
 * - Windows: PowerShell + Microsoft.VisualBasic FileIO DeleteFile with
 *   SendToRecycleBin (SHFileOperation-equivalent recycle semantics).
 *   NOT verified on Windows in this environment; restore is best-effort via
 *   the Shell COM recycle-bin namespace and may fail (reported, not hidden).
 * - Linux: XDG Trash specification (~/.local/share/Trash/{files,info} with
 *   .trashinfo), falling back to dataDir/trash with the same layout when the
 *   XDG location is not writable. Fully undoable.
 * - Other platforms: dataDir/trash with the XDG layout. Fully undoable.
 */
object Trash {

    private val osName: String get() = System.getProperty("os.name", "").lowercase()
    val isWindows: Boolean get() = osName.contains("win")
    val isLinux: Boolean get() = osName.contains("linux")

    fun trashFile(source: Path, dataDir: Path): TrashResult? {
        if (!Files.exists(source)) return null
        return when {
            isWindows -> trashWindows(source)
            isLinux -> trashXdg(source, xdgTrashHome()) ?: trashXdg(source, dataDir.resolve("trash"))
            else -> trashXdg(source, dataDir.resolve("trash"))
        }
    }

    /**
     * Undo a trash operation. Returns false (without overwriting anything)
     * when the trashed file is gone or the original path is occupied.
     */
    fun restoreFile(originalPath: Path, result: TrashResult): Boolean {
        return when (result.mechanism) {
            "windows-recycle-bin" -> restoreWindows(originalPath, result)
            else -> {
                val trashed = result.trashedPath?.let { Path.of(it) } ?: return false
                if (!Files.exists(trashed)) return false
                if (Files.exists(originalPath)) return false
                try {
                    originalPath.parent?.let { Files.createDirectories(it) }
                    moveFile(trashed, originalPath)
                    result.infoPath?.let { Files.deleteIfExists(Path.of(it)) }
                    true
                } catch (e: Exception) {
                    false
                }
            }
        }
    }

    /**
     * Move without ever overwriting [dest]. Same-device: plain rename.
     * Cross-device (audit #18): copy to a temporary sibling name, verify
     * size (and SHA-256 for files up to 512 MiB), fsync, then atomically
     * rename the temp file onto [dest] and only then delete the source —
     * a crash mid-copy leaves a recognisable temp file, never a truncated
     * file at the destination name.
     */
    fun moveFile(source: Path, dest: Path) {
        if (Files.exists(dest)) {
            throw java.nio.file.FileAlreadyExistsException(dest.toString())
        }
        // Windows: transient locks (antivirus, indexer, thumbnailer) can
        // make a plain rename fail with AccessDenied for a few hundred ms;
        // retry briefly before falling through to the copy path.
        var lastMoveError: Exception? = null
        for (attempt in 0 until 6) {
            try {
                Files.move(source, dest)
                return
            } catch (e: java.nio.file.FileAlreadyExistsException) {
                throw e
            } catch (e: java.io.IOException) {
                lastMoveError = e
                if (!Files.exists(source)) throw e
                try { Thread.sleep(100L * (attempt + 1)) } catch (ignored: InterruptedException) {
                    Thread.currentThread().interrupt(); throw e
                }
            } catch (e: Exception) {
                lastMoveError = e
                break
            }
        }
        try {
            throw lastMoveError ?: java.io.IOException("move failed: $source -> $dest")
        } catch (e: Exception) {
            // Cross-device or unsupported: fall through to copy path.
            if (!Files.exists(source)) throw e
        }
        val parent = dest.toAbsolutePath().parent
            ?: throw java.io.IOException("destination has no parent: $dest")
        val tmp = parent.resolve(
            ".reelisle-tmp-${java.util.UUID.randomUUID()}-${dest.fileName}",
        )
        try {
            Files.copy(source, tmp, StandardCopyOption.COPY_ATTRIBUTES)
            val sourceSize = Files.size(source)
            if (Files.size(tmp) != sourceSize) {
                throw java.io.IOException("copy size mismatch for $dest")
            }
            if (sourceSize <= 512L * 1024 * 1024) {
                val a = Hashing.sha256File(source)
                val b = Hashing.sha256File(tmp)
                if (a == null || a != b) {
                    throw java.io.IOException("copy checksum mismatch for $dest")
                }
            }
            try {
                java.nio.channels.FileChannel.open(tmp, java.nio.file.StandardOpenOption.WRITE)
                    .use { it.force(true) }
            } catch (e: Exception) {
                // fsync is best-effort on exotic filesystems.
            }
            try {
                Files.move(tmp, dest, StandardCopyOption.ATOMIC_MOVE)
            } catch (e: Exception) {
                if (Files.exists(dest)) {
                    throw java.nio.file.FileAlreadyExistsException(dest.toString())
                }
                Files.move(tmp, dest)
            }
        } catch (e: Exception) {
            try { Files.deleteIfExists(tmp) } catch (ignored: Exception) {}
            throw e
        }
        try {
            Files.delete(source)
        } catch (e: Exception) {
            // Destination is complete; source leftover is a duplicate, not
            // data loss. Roll back the destination to keep move atomic
            // from the caller's point of view when possible.
            try { Files.deleteIfExists(dest) } catch (ignored: Exception) {}
            throw e
        }
    }

    // ---- XDG trash -------------------------------------------------------

    private fun xdgTrashHome(): Path {
        val xdgData = System.getenv("XDG_DATA_HOME")?.takeIf { it.isNotBlank() }
        val base = if (xdgData != null) Path.of(xdgData)
        else Path.of(System.getProperty("user.home"), ".local", "share")
        return base.resolve("Trash")
    }

    private fun trashXdg(source: Path, trashHome: Path): TrashResult? {
        return try {
            val filesDir = trashHome.resolve("files")
            val infoDir = trashHome.resolve("info")
            Files.createDirectories(filesDir)
            Files.createDirectories(infoDir)
            val baseName = source.fileName.toString()
            val absolute = source.toAbsolutePath().normalize().toString()
            val infoContent = buildString {
                append("[Trash Info]\n")
                append("Path=").append(percentEncodePath(absolute)).append('\n')
                append("DeletionDate=")
                    .append(LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss")))
                    .append('\n')
            }
            // Reserve the name atomically via CREATE_NEW on the .trashinfo
            // (audit #26): two concurrent trashes of the same file name can
            // no longer both pick the same candidate and overwrite.
            var candidate: Path? = null
            var info: Path? = null
            var suffix = 0
            while (candidate == null) {
                val name = if (suffix == 0) {
                    baseName
                } else {
                    val stem = baseName.substringBeforeLast('.', baseName)
                    val ext = baseName.substringAfterLast('.', "")
                    if (ext.isEmpty()) "$stem.$suffix" else "$stem.$suffix.$ext"
                }
                val infoCandidate = infoDir.resolve("$name.trashinfo")
                val fileCandidate = filesDir.resolve(name)
                if (!Files.exists(fileCandidate)) {
                    try {
                        Files.writeString(
                            infoCandidate, infoContent,
                            java.nio.file.StandardOpenOption.CREATE_NEW,
                            java.nio.file.StandardOpenOption.WRITE,
                        )
                        candidate = fileCandidate
                        info = infoCandidate
                    } catch (e: java.nio.file.FileAlreadyExistsException) {
                        // Lost the race for this name; try the next suffix.
                    }
                }
                suffix++
                if (suffix > 10000) return null
            }
            val reservedCandidate = candidate
            val reservedInfo = info!!
            try {
                moveFile(source, reservedCandidate)
            } catch (e: Exception) {
                Files.deleteIfExists(reservedInfo)
                throw e
            }
            val mechanism = if (trashHome.fileName?.toString() == "Trash" &&
                trashHome.parent?.fileName?.toString() == "share"
            ) "xdg-trash" else "app-trash"
            TrashResult(reservedCandidate.toString(), reservedInfo.toString(), mechanism)
        } catch (e: Exception) {
            null
        }
    }

    /** XDG spec: percent-encode the absolute path, keeping '/' separators. */
    private fun percentEncodePath(path: String): String =
        path.split('/').joinToString("/") { segment ->
            URLEncoder.encode(segment, Charsets.UTF_8).replace("+", "%20")
        }

    // ---- Windows recycle bin (unverified on Windows) ---------------------

    private fun trashWindows(source: Path): TrashResult? {
        // Path passed via environment variable to avoid quoting/injection issues.
        val script = """
            Add-Type -AssemblyName Microsoft.VisualBasic
            [Microsoft.VisualBasic.FileIO.FileSystem]::DeleteFile(
                ${'$'}env:REELISLE_TRASH_PATH,
                [Microsoft.VisualBasic.FileIO.UIOption]::OnlyErrorDialogs,
                [Microsoft.VisualBasic.FileIO.RecycleOption]::SendToRecycleBin)
        """.trimIndent()
        val abs = source.toAbsolutePath()
        val sizeBefore = try { Files.size(source) } catch (e: Exception) { null }
        val ok = runPowerShell(script, mapOf("REELISLE_TRASH_PATH" to abs.toString()))
        if (!ok || Files.exists(source)) return null
        // Locate the $R payload via its $I metadata (which records the original
        // path) so undo can move it back deterministically instead of relying
        // on Shell COM display names / DeletedFrom formatting.
        val payload = findRecyclePayload(abs, sizeBefore)
        return TrashResult(
            trashedPath = payload?.toString(),
            infoPath = null,
            mechanism = "windows-recycle-bin",
        )
    }

    /** Parsed $I metadata: original path + recorded payload size. */
    internal data class RecycleInfo(val originalPath: String, val sizeBytes: Long)

    /**
     * Parse a Windows $Recycle.Bin $I file exactly (audit #19) instead of
     * substring-searching its UTF-16 text (which matched e.g. "a.jpg"
     * inside "xa.jpg" or a parent folder name). Layout: int64 version
     * (1 = Vista..8.1 fixed 260-char path, 2 = Win10+ length-prefixed),
     * int64 original size, int64 deletion FILETIME, then the UTF-16LE
     * original path (v2 preceded by an int32 char count).
     */
    internal fun parseRecycleInfo(bytes: ByteArray): RecycleInfo? {
        if (bytes.size < 24) return null
        fun le64(off: Int): Long {
            var v = 0L
            for (i in 7 downTo 0) v = (v shl 8) or (bytes[off + i].toLong() and 0xFF)
            return v
        }
        fun le32(off: Int): Int {
            var v = 0
            for (i in 3 downTo 0) v = (v shl 8) or (bytes[off + i].toInt() and 0xFF)
            return v
        }
        val version = le64(0)
        val size = le64(8)
        val (charCount, pathOff) = when (version) {
            1L -> 260 to 24
            2L -> {
                if (bytes.size < 28) return null
                le32(24) to 28
            }
            else -> return null
        }
        if (charCount <= 0 || charCount > 32768) return null
        val available = (bytes.size - pathOff) / 2
        val take = minOf(charCount, available)
        if (take <= 0) return null
        val path = String(bytes, pathOff, take * 2, Charsets.UTF_16LE)
            .trimEnd('\u0000')
        if (path.isEmpty()) return null
        return RecycleInfo(path, size)
    }

    /**
     * Find the $Recycle.Bin $R payload whose $I metadata records exactly
     * [originalPath] (case-insensitive, as Windows paths compare) and,
     * when [expectedSize] is known, the same file size; the payload's
     * actual size is cross-checked too. Newest match wins.
     */
    private fun findRecyclePayload(originalPath: Path, expectedSize: Long? = null): Path? {
        val root = originalPath.root ?: return null
        val bin = root.resolve("\$Recycle.Bin")
        if (!Files.isDirectory(bin)) return null
        val target = originalPath.toAbsolutePath().normalize().toString()
        var best: Path? = null
        var bestTime = Long.MIN_VALUE
        try {
            Files.walk(bin, 2).use { stream ->
                stream.filter { Files.isRegularFile(it) && it.fileName.toString().startsWith("\$I") }
                    .forEach { info ->
                        try {
                            val parsed = parseRecycleInfo(Files.readAllBytes(info))
                                ?: return@forEach
                            val recorded = try {
                                Path.of(parsed.originalPath).toAbsolutePath().normalize().toString()
                            } catch (e: Exception) {
                                parsed.originalPath
                            }
                            if (!recorded.equals(target, ignoreCase = true)) return@forEach
                            if (expectedSize != null && parsed.sizeBytes != expectedSize) {
                                return@forEach
                            }
                            val payload = info.resolveSibling(
                                "\$R" + info.fileName.toString().substring(2),
                            )
                            if (!Files.exists(payload)) return@forEach
                            if (Files.isRegularFile(payload) &&
                                Files.size(payload) != parsed.sizeBytes
                            ) {
                                return@forEach
                            }
                            val t = Files.getLastModifiedTime(info).toMillis()
                            if (t >= bestTime) { bestTime = t; best = payload }
                        } catch (e: Exception) {
                            // unreadable $I entry (other user / locked): skip
                        }
                    }
            }
        } catch (e: Exception) {
            return null
        }
        return best
    }

    private fun restoreWindows(originalPath: Path, result: TrashResult): Boolean {
        if (Files.exists(originalPath)) return false
        // Preferred: move the recorded $R payload straight back, and remove
        // its $I metadata so the recycle bin stays consistent.
        val payload = result.trashedPath?.let { Path.of(it) }
            ?: findRecyclePayload(originalPath.toAbsolutePath())
        if (payload != null && Files.exists(payload)) {
            // Cross-check the $I metadata: never restore a payload whose
            // recorded original path / size does not match (audit #19).
            val infoFile = payload.resolveSibling("\$I" + payload.fileName.toString().substring(2))
            if (Files.isRegularFile(infoFile)) {
                val parsed = try {
                    parseRecycleInfo(Files.readAllBytes(infoFile))
                } catch (e: Exception) {
                    null
                }
                if (parsed != null) {
                    val recorded = try {
                        Path.of(parsed.originalPath).toAbsolutePath().normalize().toString()
                    } catch (e: Exception) {
                        parsed.originalPath
                    }
                    val wanted = originalPath.toAbsolutePath().normalize().toString()
                    if (!recorded.equals(wanted, ignoreCase = true)) return false
                    if (Files.isRegularFile(payload) && Files.size(payload) != parsed.sizeBytes) {
                        return false
                    }
                }
            }
            return try {
                originalPath.parent?.let { Files.createDirectories(it) }
                moveFile(payload, originalPath)
                val info = payload.resolveSibling("\$I" + payload.fileName.toString().substring(2))
                Files.deleteIfExists(info)
                Files.exists(originalPath)
            } catch (e: Exception) {
                false
            }
        }
        // Fallback: Shell COM restore verb. Display name may omit the
        // extension and DeletedFrom formatting varies (short vs long paths),
        // so match on name/base plus the parent folder name.
        val script = """
            ${'$'}shell = New-Object -ComObject Shell.Application
            ${'$'}bin = ${'$'}shell.NameSpace(10)
            ${'$'}targetDir = Split-Path ${'$'}env:REELISLE_RESTORE_PATH -Parent
            ${'$'}targetDirLeaf = Split-Path ${'$'}targetDir -Leaf
            ${'$'}targetName = Split-Path ${'$'}env:REELISLE_RESTORE_PATH -Leaf
            ${'$'}targetBase = [System.IO.Path]::GetFileNameWithoutExtension(${'$'}targetName)
            foreach (${'$'}item in ${'$'}bin.Items()) {
                ${'$'}from = ${'$'}item.ExtendedProperty('System.Recycle.DeletedFrom')
                ${'$'}fromLeaf = if (${'$'}from) { Split-Path ${'$'}from -Leaf } else { '' }
                if ((${'$'}from -eq ${'$'}targetDir -or ${'$'}fromLeaf -eq ${'$'}targetDirLeaf) -and (${'$'}item.Name -eq ${'$'}targetName -or ${'$'}item.Name -eq ${'$'}targetBase)) {
                    ${'$'}item.InvokeVerb('undelete')
                    exit 0
                }
            }
            exit 1
        """.trimIndent()
        val ok = runPowerShell(
            script,
            mapOf("REELISLE_RESTORE_PATH" to originalPath.toAbsolutePath().toString()),
        )
        if (!ok) return false
        // Shell restore is asynchronous; give it a few seconds to land.
        repeat(50) {
            if (Files.exists(originalPath)) return true
            Thread.sleep(100)
        }
        return Files.exists(originalPath)
    }

    private fun runPowerShell(script: String, env: Map<String, String>): Boolean {
        return try {
            val pb = ProcessBuilder(
                "powershell.exe", "-NoProfile", "-NonInteractive",
                "-ExecutionPolicy", "Bypass", "-Command", script,
            )
            pb.environment().putAll(env)
            pb.redirectOutput(ProcessBuilder.Redirect.DISCARD)
            pb.redirectError(ProcessBuilder.Redirect.DISCARD)
            val proc = pb.start()
            val finished = proc.waitFor(60, java.util.concurrent.TimeUnit.SECONDS)
            if (!finished) {
                proc.destroyForcibly()
                false
            } else {
                proc.exitValue() == 0
            }
        } catch (e: Exception) {
            false
        }
    }
}
