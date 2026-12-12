package dev.reelisle.core

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.concurrent.TimeUnit
import javax.imageio.ImageIO

/** Supported extensions and media-type classification (spec 6.1 baseline). */
object MediaTypes {
    val imageExts = setOf(
        "jpg", "jpeg", "png", "gif", "webp", "bmp", "tif", "tiff",
        "heic", "heif", "avif", "raw", "cr2", "cr3", "nef", "arw", "dng",
    )
    val videoExts = setOf(
        "mp4", "mov", "mkv", "webm", "avi", "m4v", "mpg", "mpeg", "wmv", "flv", "3gp",
    )

    /** Returns "image" | "video" | "gif", or null for unsupported extensions. */
    fun mediaTypeOf(ext: String): String? = when (ext.lowercase()) {
        "gif" -> "gif"
        in imageExts -> "image"
        in videoExts -> "video"
        else -> null
    }

    fun extensionOf(fileName: String): String =
        fileName.substringAfterLast('.', "").lowercase()
}

/** Metadata extracted from a file; every field is nullable — never fabricated. */
data class ProbeResult(
    val width: Int? = null,
    val height: Int? = null,
    val durationMs: Long? = null,
    val takenAtMs: Long? = null,
    val cameraMake: String? = null,
    val cameraModel: String? = null,
    val lens: String? = null,
    val aperture: String? = null,
    val shutter: String? = null,
    val iso: Int? = null,
    val focalLength: String? = null,
    val hasGps: Boolean = false,
    val videoCodec: String? = null,
    val audioCodec: String? = null,
    val fps: Double? = null,
    val bitrate: Long? = null,
)

/** External tool locations; overridable for bundled builds. */
object ExternalTools {
    val ffmpeg: String get() = System.getenv("REELISLE_FFMPEG") ?: "ffmpeg"
    val ffprobe: String get() = System.getenv("REELISLE_FFPROBE") ?: "ffprobe"
}

data class ProcessResult(val exitCode: Int?, val stdout: String)

/**
 * Runs a process with output redirected to a temp file (no pipe deadlock),
 * stderr discarded. Returns exitCode=null on timeout / spawn failure.
 */
fun runProcess(args: List<String>, timeoutSeconds: Long = 60, captureStdout: Boolean = false): ProcessResult {
    var tmp: File? = null
    return try {
        val pb = ProcessBuilder(args)
        pb.redirectError(ProcessBuilder.Redirect.DISCARD)
        if (captureStdout) {
            tmp = File.createTempFile("reelisle-proc-", ".out")
            pb.redirectOutput(tmp)
        } else {
            pb.redirectOutput(ProcessBuilder.Redirect.DISCARD)
        }
        val proc = pb.start()
        val finished = proc.waitFor(timeoutSeconds, TimeUnit.SECONDS)
        if (!finished) {
            proc.destroyForcibly()
            ProcessResult(null, "")
        } else {
            ProcessResult(proc.exitValue(), if (captureStdout && tmp != null) tmp.readText() else "")
        }
    } catch (e: Exception) {
        ProcessResult(null, "")
    } finally {
        tmp?.delete()
    }
}

/**
 * Best-effort metadata extraction. Failures yield empty fields, never throw:
 * scanning must not be blocked by one unreadable file (spec 6.3).
 */
object MediaProbe {

    fun probe(path: Path, mediaType: String, ext: String): ProbeResult = try {
        when (mediaType) {
            "video" -> probeWithFfprobe(path) ?: ProbeResult()
            else -> probeImage(path, ext)
        }
    } catch (e: Exception) {
        ProbeResult()
    }

    private fun probeImage(path: Path, ext: String): ProbeResult {
        var width: Int? = null
        var height: Int? = null
        // ImageIO reader header read: dimensions without full decode.
        try {
            ImageIO.createImageInputStream(path.toFile())?.use { input ->
                val readers = ImageIO.getImageReaders(input)
                if (readers.hasNext()) {
                    val reader = readers.next()
                    try {
                        reader.input = input
                        width = reader.getWidth(0)
                        height = reader.getHeight(0)
                    } finally {
                        reader.dispose()
                    }
                }
            }
        } catch (e: Exception) {
            // fall through to ffprobe / EXIF below
        }
        val exif = if (ext == "jpg" || ext == "jpeg") ExifParser.parseJpeg(path) else ExifData()
        if (width == null || height == null) {
            // HEIC/RAW/AVIF/WebP etc. that ImageIO cannot read: ask ffprobe.
            probeWithFfprobe(path)?.let { fp ->
                return fp.copy(
                    takenAtMs = exif.takenAtMs ?: fp.takenAtMs,
                    cameraMake = exif.cameraMake, cameraModel = exif.cameraModel,
                    lens = exif.lens, aperture = exif.aperture, shutter = exif.shutter,
                    iso = exif.iso, focalLength = exif.focalLength, hasGps = exif.hasGps,
                )
            }
        }
        // EXIF orientation 5-8 transposes the displayed image.
        if (exif.orientation in 5..8 && width != null && height != null) {
            val w = width; width = height; height = w
        }
        return ProbeResult(
            width = width, height = height,
            takenAtMs = exif.takenAtMs,
            cameraMake = exif.cameraMake, cameraModel = exif.cameraModel,
            lens = exif.lens, aperture = exif.aperture, shutter = exif.shutter,
            iso = exif.iso, focalLength = exif.focalLength, hasGps = exif.hasGps,
        )
    }

    /** ffprobe JSON: streams + format. Also used for stills ImageIO cannot read. */
    fun probeWithFfprobe(path: Path): ProbeResult? {
        val result = runProcess(
            listOf(
                ExternalTools.ffprobe, "-v", "error",
                "-show_streams", "-show_format", "-of", "json",
                path.toAbsolutePath().toString(),
            ),
            timeoutSeconds = 30, captureStdout = true,
        )
        if (result.exitCode != 0 || result.stdout.isBlank()) return null
        return try {
            val root = Json.parseToJsonElement(result.stdout).jsonObject
            val streams = root["streams"]?.jsonArray?.map { it.jsonObject } ?: emptyList()
            val format = root["format"]?.jsonObject
            val video = streams.firstOrNull { it.str("codec_type") == "video" }
            val audio = streams.firstOrNull { it.str("codec_type") == "audio" }
            val durationSec = format?.str("duration")?.toDoubleOrNull()
                ?: video?.str("duration")?.toDoubleOrNull()
            val fps = video?.str("avg_frame_rate")?.let { rate ->
                val parts = rate.split("/")
                val num = parts.getOrNull(0)?.toDoubleOrNull()
                val den = parts.getOrNull(1)?.toDoubleOrNull()
                if (num != null && den != null && den != 0.0) num / den else null
            }?.takeIf { it > 0 }
            val creation = format?.get("tags")?.jsonObject?.str("creation_time")
                ?: video?.get("tags")?.jsonObject?.str("creation_time")
            // Display rotation (audit #23): side_data rotation (modern
            // ffprobe, signed degrees) or legacy tags.rotate. A quarter
            // turn swaps the displayed width/height.
            val rotation = video?.get("side_data_list")?.jsonArray
                ?.mapNotNull { it.jsonObject["rotation"]?.jsonPrimitive?.contentOrNull?.toIntOrNull() }
                ?.firstOrNull()
                ?: video?.get("tags")?.jsonObject?.str("rotate")?.toIntOrNull()
                ?: 0
            val rawWidth = video?.str("width")?.toIntOrNull()
            val rawHeight = video?.str("height")?.toIntOrNull()
            val quarterTurn = ((rotation % 180) + 180) % 180 == 90
            ProbeResult(
                width = if (quarterTurn) rawHeight else rawWidth,
                height = if (quarterTurn) rawWidth else rawHeight,
                durationMs = durationSec?.let { (it * 1000).toLong() },
                takenAtMs = parseIsoTime(creation),
                videoCodec = video?.str("codec_name"),
                audioCodec = audio?.str("codec_name"),
                fps = fps,
                bitrate = format?.str("bit_rate")?.toLongOrNull()
                    ?: video?.str("bit_rate")?.toLongOrNull(),
            )
        } catch (e: Exception) {
            null
        }
    }

    private fun JsonObject.str(key: String): String? =
        this[key]?.jsonPrimitive?.contentOrNull

    private fun parseIsoTime(value: String?): Long? {
        if (value.isNullOrBlank()) return null
        return try {
            java.time.Instant.parse(value).toEpochMilli()
        } catch (e: Exception) {
            try {
                LocalDateTime.parse(value, DateTimeFormatter.ISO_LOCAL_DATE_TIME)
                    .atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
            } catch (e2: Exception) {
                null
            }
        }
    }
}

data class ExifData(
    val takenAtMs: Long? = null,
    val cameraMake: String? = null,
    val cameraModel: String? = null,
    val lens: String? = null,
    val aperture: String? = null,
    val shutter: String? = null,
    val iso: Int? = null,
    val focalLength: String? = null,
    val hasGps: Boolean = false,
    val orientation: Int? = null,
)

/**
 * Minimal clean-room JPEG EXIF (TIFF IFD) reader: only the fields the library
 * stores. GPS is reported as presence only — coordinates are never read out
 * (spec 11.1). All offsets are bounds-checked; malformed files yield empty data.
 */
object ExifParser {

    fun parseJpeg(path: Path): ExifData {
        return try {
            val bytes = Files.newInputStream(path).use { it.readNBytes(512 * 1024) }
            val tiff = findExifSegment(bytes) ?: return ExifData()
            parseTiff(tiff)
        } catch (e: Exception) {
            ExifData()
        }
    }

    private fun findExifSegment(b: ByteArray): ByteArray? {
        if (b.size < 4 || b[0] != 0xFF.toByte() || b[1] != 0xD8.toByte()) return null
        var i = 2
        while (i + 4 <= b.size) {
            if (b[i] != 0xFF.toByte()) return null
            val marker = b[i + 1].toInt() and 0xFF
            if (marker == 0xDA || marker == 0xD9) return null // SOS / EOI: no EXIF found
            val len = ((b[i + 2].toInt() and 0xFF) shl 8) or (b[i + 3].toInt() and 0xFF)
            if (len < 2 || i + 2 + len > b.size) return null
            if (marker == 0xE1 && len >= 8 &&
                b.copyOfRange(i + 4, i + 10).contentEquals("Exif\u0000\u0000".toByteArray(Charsets.US_ASCII))
            ) {
                return b.copyOfRange(i + 10, i + 2 + len)
            }
            i += 2 + len
        }
        return null
    }

    private fun parseTiff(t: ByteArray): ExifData {
        if (t.size < 8) return ExifData()
        val littleEndian = when {
            t[0] == 'I'.code.toByte() && t[1] == 'I'.code.toByte() -> true
            t[0] == 'M'.code.toByte() && t[1] == 'M'.code.toByte() -> false
            else -> return ExifData()
        }
        val r = TiffReader(t, littleEndian)
        if (r.u16(2) != 42) return ExifData()
        val ifd0 = r.readIfd(r.u32(4).toInt())
        val exifIfd = ifd0[0x8769]?.let { r.readIfd(it.longValue(r)) } ?: emptyMap()
        val hasGps = ifd0.containsKey(0x8825)

        val takenRaw = exifIfd[0x9003]?.ascii(r) ?: ifd0[0x0132]?.ascii(r)
        // OffsetTimeOriginal (0x9011) pairs with DateTimeOriginal; fall
        // back to OffsetTimeDigitized/OffsetTime (audit #23).
        val offsetRaw = exifIfd[0x9011]?.ascii(r)
            ?: exifIfd[0x9012]?.ascii(r) ?: exifIfd[0x9010]?.ascii(r)
        val aperture = exifIfd[0x829D]?.rational(r)?.let { "f/${trimNum(it)}" }
        val shutter = exifIfd[0x829A]?.rational(r)?.let { sec ->
            if (sec >= 1.0) "${trimNum(sec)}s" else "1/${(1.0 / sec).toInt()}"
        }
        val focal = exifIfd[0x920A]?.rational(r)?.let { "${trimNum(it)}mm" }
        return ExifData(
            takenAtMs = parseExifTime(takenRaw, offsetRaw),
            cameraMake = ifd0[0x010F]?.ascii(r)?.trim()?.ifEmpty { null },
            cameraModel = ifd0[0x0110]?.ascii(r)?.trim()?.ifEmpty { null },
            lens = exifIfd[0xA434]?.ascii(r)?.trim()?.ifEmpty { null },
            aperture = aperture,
            shutter = shutter,
            iso = exifIfd[0x8827]?.shortValue(r),
            focalLength = focal,
            hasGps = hasGps,
            orientation = ifd0[0x0112]?.shortValue(r),
        )
    }

    private fun trimNum(v: Double): String =
        if (v == v.toLong().toDouble()) v.toLong().toString()
        else String.format(java.util.Locale.US, "%.1f", v)

    private fun parseExifTime(value: String?, offset: String? = null): Long? {
        if (value.isNullOrBlank()) return null
        return try {
            val local = LocalDateTime.parse(
                value.trim(),
                DateTimeFormatter.ofPattern("yyyy:MM:dd HH:mm:ss"),
            )
            // Prefer the recorded UTC offset ("+08:00"); without one the
            // EXIF time is zone-less and read in the local zone.
            val zoneOffset = offset?.trim()?.takeIf { it.isNotEmpty() }?.let {
                try { java.time.ZoneOffset.of(it) } catch (e: Exception) { null }
            }
            if (zoneOffset != null) {
                local.atOffset(zoneOffset).toInstant().toEpochMilli()
            } else {
                local.atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
            }
        } catch (e: Exception) {
            null
        }
    }

    private class TiffEntry(val type: Int, val count: Long, val valueOffset: Int)

    private class TiffReader(val t: ByteArray, val le: Boolean) {
        fun u16(off: Int): Int {
            if (off < 0 || off + 2 > t.size) return 0
            val a = t[off].toInt() and 0xFF
            val b = t[off + 1].toInt() and 0xFF
            return if (le) a or (b shl 8) else (a shl 8) or b
        }

        fun u32(off: Int): Long {
            if (off < 0 || off + 4 > t.size) return 0
            var v = 0L
            if (le) {
                for (i in 3 downTo 0) v = (v shl 8) or (t[off + i].toLong() and 0xFF)
            } else {
                for (i in 0..3) v = (v shl 8) or (t[off + i].toLong() and 0xFF)
            }
            return v
        }

        fun readIfd(offset: Int): Map<Int, TiffEntry> {
            if (offset < 0 || offset + 2 > t.size) return emptyMap()
            val count = u16(offset)
            val out = HashMap<Int, TiffEntry>()
            for (i in 0 until count) {
                val e = offset + 2 + i * 12
                if (e + 12 > t.size) break
                val tag = u16(e)
                out[tag] = TiffEntry(type = u16(e + 2), count = u32(e + 4), valueOffset = e + 8)
            }
            return out
        }

        /** Offset of the actual value bytes (inline when they fit in 4 bytes). */
        fun dataOffset(entry: TiffEntry): Int {
            val typeSize = when (entry.type) {
                1, 2, 6, 7 -> 1
                3, 8 -> 2
                4, 9, 11 -> 4
                5, 10, 12 -> 8
                else -> 1
            }
            val total = typeSize * entry.count
            return if (total <= 4) entry.valueOffset else u32(entry.valueOffset).toInt()
        }
    }

    private fun TiffEntry.ascii(r: TiffReader): String? {
        if (type != 2 || count <= 0) return null
        val off = r.dataOffset(this)
        val len = minOf(count, (r.t.size - off).toLong()).toInt()
        if (off < 0 || len <= 0) return null
        return String(r.t, off, len, Charsets.US_ASCII).trimEnd('\u0000')
    }

    private fun TiffEntry.shortValue(r: TiffReader): Int? {
        val off = r.dataOffset(this)
        return when (type) {
            3 -> r.u16(off)
            4 -> r.u32(off).toInt()
            else -> null
        }
    }

    private fun TiffEntry.longValue(r: TiffReader): Int = r.u32(r.dataOffset(this)).toInt()

    private fun TiffEntry.rational(r: TiffReader): Double? {
        if (type != 5 && type != 10) return null
        val off = r.dataOffset(this)
        val num = r.u32(off).toDouble()
        val den = r.u32(off + 4).toDouble()
        if (den == 0.0) return null
        return num / den
    }
}
