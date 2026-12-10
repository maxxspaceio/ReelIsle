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

    /** Move with cross-device copy fallback (size-verified before deleting source). */
    fun moveFile(source: Path, dest: Path) {
        try {
            Files.move(source, dest)
        } catch (e: Exception) {
            Files.copy(source, dest, StandardCopyOption.COPY_ATTRIBUTES)
            if (Files.size(source) != Files.size(dest)) {
                Files.deleteIfExists(dest)
                throw e
            }
            Files.delete(source)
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
            var candidate = filesDir.resolve(baseName)
            var info = infoDir.resolve("$baseName.trashinfo")
            var suffix = 1
            while (Files.exists(candidate) || Files.exists(info)) {
                val stem = baseName.substringBeforeLast('.', baseName)
                val ext = baseName.substringAfterLast('.', "")
                val name = if (ext.isEmpty()) "$stem.$suffix" else "$stem.$suffix.$ext"
                candidate = filesDir.resolve(name)
                info = infoDir.resolve("$name.trashinfo")
                suffix++
            }
            val absolute = source.toAbsolutePath().normalize().toString()
            val infoContent = buildString {
                append("[Trash Info]\n")
                append("Path=").append(percentEncodePath(absolute)).append('\n')
                append("DeletionDate=")
                    .append(LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss")))
                    .append('\n')
            }
            Files.writeString(info, infoContent)
            try {
                moveFile(source, candidate)
            } catch (e: Exception) {
                Files.deleteIfExists(info)
                throw e
            }
            val mechanism = if (trashHome.fileName?.toString() == "Trash" &&
                trashHome.parent?.fileName?.toString() == "share"
            ) "xdg-trash" else "app-trash"
            TrashResult(candidate.toString(), info.toString(), mechanism)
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
        val ok = runPowerShell(script, mapOf("REELISLE_TRASH_PATH" to abs.toString()))
        if (!ok || Files.exists(source)) return null
        // Locate the $R payload via its $I metadata (which records the original
        // path) so undo can move it back deterministically instead of relying
        // on Shell COM display names / DeletedFrom formatting.
        val payload = findRecyclePayload(abs)
        return TrashResult(
            trashedPath = payload?.toString(),
            infoPath = null,
            mechanism = "windows-recycle-bin",
        )
    }

    /** Find the $Recycle.Bin $R file whose $I metadata names [originalPath]. */
    private fun findRecyclePayload(originalPath: Path): Path? {
        val root = originalPath.root ?: return null
        val bin = root.resolve("\$Recycle.Bin")
        if (!Files.isDirectory(bin)) return null
        val target = originalPath.toString()
        var best: Path? = null
        var bestTime = Long.MIN_VALUE
        try {
            Files.walk(bin, 2).use { stream ->
                stream.filter { Files.isRegularFile(it) && it.fileName.toString().startsWith("\$I") }
                    .forEach { info ->
                        try {
                            val text = String(Files.readAllBytes(info), Charsets.UTF_16LE)
                            if (text.contains(target, ignoreCase = true)) {
                                val payload = info.resolveSibling(
                                    "\$R" + info.fileName.toString().substring(2),
                                )
                                if (Files.exists(payload)) {
                                    val t = Files.getLastModifiedTime(info).toMillis()
                                    if (t >= bestTime) { bestTime = t; best = payload }
                                }
                            }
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
