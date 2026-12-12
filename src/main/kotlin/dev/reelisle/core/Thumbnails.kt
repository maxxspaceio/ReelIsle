package dev.reelisle.core

import dev.reelisle.model.Asset
import java.awt.Color
import java.awt.Graphics2D
import java.awt.RenderingHints
import java.awt.image.BufferedImage
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.util.Locale
import javax.imageio.IIOImage
import javax.imageio.ImageIO
import javax.imageio.ImageWriteParam

/**
 * Disk thumbnail / preview cache under the app data directory.
 * Cache files are stamped with the source mtime after generation, so a
 * changed source (newer mtime) automatically invalidates the entry.
 */
class Thumbnailer(private val dataDir: Path) {

    /**
     * Cache key includes a source fingerprint (size+mtime, audit #14):
     * a file replaced in place — even with the mtime restored — maps to
     * a different cache file instead of serving the stale thumbnail.
     * (Asset ids are also reused after removeRoot+re-add, which the
     * fingerprint disambiguates.)
     */
    private fun fingerprint(asset: Asset): String {
        val raw = "${asset.sizeBytes}:${asset.mtimeMs}:${asset.absolutePath}"
        return Hashing.sha256Hex(raw.toByteArray(Charsets.UTF_8)).substring(0, 12)
    }

    fun thumbFile(asset: Asset, size: Int): Path =
        dataDir.resolve("thumbs").resolve("${asset.id}_${size}_${fingerprint(asset)}.jpg")

    fun previewFile(asset: Asset): Path =
        dataDir.resolve("previews").resolve("${asset.id}_1600_${fingerprint(asset)}.jpg")

    /** Delete every cached derivative of [assetIds] (removeRoot, #14). */
    fun purgeAssets(assetIds: Collection<Long>) {
        if (assetIds.isEmpty()) return
        val prefixes = assetIds.map { "${it}_" }
        for (dirName in listOf("thumbs", "previews", "frames")) {
            val dir = dataDir.resolve(dirName)
            if (!Files.isDirectory(dir)) continue
            try {
                Files.list(dir).use { stream ->
                    stream.filter { f ->
                        prefixes.any { f.fileName.toString().startsWith(it) }
                    }.forEach { f ->
                        try { Files.deleteIfExists(f) } catch (e: Exception) {}
                    }
                }
            } catch (e: Exception) {
                // Cache cleanup is best-effort.
            }
        }
    }

    /**
     * Thumbnail with long edge <= [size] px. Images via ImageIO, formats
     * ImageIO cannot decode (HEIC/RAW/WebP/AVIF...) and videos via ffmpeg.
     * Video poster frame: 10% into the duration when known, else 1s.
     * Returns null when generation is impossible (caller shows placeholder).
     */
    fun thumbnail(asset: Asset, size: Int): Path? {
        val cache = thumbFile(asset, size)
        val source = Path.of(asset.absolutePath)
        if (isFresh(cache, source, asset.mtimeMs)) return cache
        if (!Files.isRegularFile(source)) return if (Files.isRegularFile(cache)) cache else null
        val ok = generate(source, cache, size, asset)
        return if (ok) cache else null
    }

    /**
     * 1600px preview. Ordinary browser/desktop-decodable images return the
     * original path directly; TIFF/HEIC/RAW/AVIF and videos get a generated
     * JPEG preview / poster.
     */
    fun preview(asset: Asset): Path? {
        val source = Path.of(asset.absolutePath)
        if (!Files.isRegularFile(source)) {
            val cache = previewFile(asset)
            return if (Files.isRegularFile(cache)) cache else null
        }
        if (asset.mediaType != "video" && asset.ext in DIRECT_PREVIEW_EXTS) return source
        val cache = previewFile(asset)
        if (isFresh(cache, source, asset.mtimeMs)) return cache
        val ok = generate(source, cache, 1600, asset)
        return if (ok) cache else null
    }

    private fun isFresh(cache: Path, source: Path, assetMtimeMs: Long): Boolean {
        if (!Files.isRegularFile(cache)) return false
        return try {
            if (Files.size(cache) == 0L) return false
            val sourceMtime = if (Files.exists(source)) {
                Files.getLastModifiedTime(source).toMillis()
            } else {
                assetMtimeMs
            }
            Files.getLastModifiedTime(cache).toMillis() >= sourceMtime
        } catch (e: Exception) {
            false
        }
    }

    private fun generate(source: Path, cache: Path, size: Int, asset: Asset): Boolean {
        return try {
            Files.createDirectories(cache.parent)
            val tmp = cache.resolveSibling(cache.fileName.toString() + ".tmp-${Thread.currentThread().id}.jpg")
            val ok = when {
                asset.mediaType == "video" -> ffmpegFrame(source, tmp, size, seekSeconds(asset))
                    || ffmpegFrame(source, tmp, size, 0.0)
                else -> imageIoScale(source, tmp, size) || ffmpegFrame(source, tmp, size, 0.0)
            }
            if (!ok || !Files.isRegularFile(tmp) || Files.size(tmp) == 0L) {
                Files.deleteIfExists(tmp)
                return false
            }
            Files.move(tmp, cache, StandardCopyOption.REPLACE_EXISTING)
            // Stamp cache with source mtime for invalidation checks.
            try {
                Files.setLastModifiedTime(cache, Files.getLastModifiedTime(source))
            } catch (e: Exception) {
                // non-fatal: freshness check falls back to generation time
            }
            true
        } catch (e: Exception) {
            false
        }
    }

    /** Frame at a specific timestamp for scrub previews; cached in 2s buckets. */
    fun frameAt(asset: Asset, seconds: Double, size: Int = 320): Path? {
        if (asset.mediaType != "video") return null
        val source = Path.of(asset.absolutePath)
        if (!Files.isRegularFile(source)) return null
        val bucket = (seconds / 2.0).toInt().coerceAtLeast(0)
        val cache = dataDir.resolve("frames").resolve("${asset.id}_${bucket}_${fingerprint(asset)}.jpg")
        if (isFresh(cache, source, asset.mtimeMs)) return cache
        return try {
            Files.createDirectories(cache.parent)
            val tmp = cache.resolveSibling(cache.fileName.toString() + ".tmp-${Thread.currentThread().id}.jpg")
            val ok = ffmpegFrame(source, tmp, size, bucket * 2.0 + 0.5)
            if (!ok || !Files.isRegularFile(tmp) || Files.size(tmp) == 0L) {
                Files.deleteIfExists(tmp); null
            } else {
                Files.move(tmp, cache, StandardCopyOption.REPLACE_EXISTING)
                try { Files.setLastModifiedTime(cache, Files.getLastModifiedTime(source)) } catch (e: Exception) {}
                cache
            }
        } catch (e: Exception) { null }
    }

    private fun seekSeconds(asset: Asset): Double {
        val durationMs = asset.durationMs ?: return 1.0
        if (durationMs < 2000) return 0.0
        return (durationMs * 0.10) / 1000.0
    }

    private fun ffmpegFrame(source: Path, out: Path, size: Int, seekSec: Double): Boolean {
        val scale = "scale=w='min($size,iw)':h='min($size,ih)':force_original_aspect_ratio=decrease"
        val args = mutableListOf(ExternalTools.ffmpeg, "-v", "error", "-y")
        if (seekSec > 0) {
            args += listOf("-ss", String.format(Locale.US, "%.3f", seekSec))
        }
        args += listOf(
            "-i", source.toAbsolutePath().toString(),
            "-frames:v", "1", "-vf", scale, "-q:v", "3",
            out.toAbsolutePath().toString(),
        )
        val result = runProcess(args, timeoutSeconds = 60)
        return result.exitCode == 0
    }

    private fun imageIoScale(source: Path, out: Path, size: Int): Boolean {
        // Sampled decode + EXIF orientation + alpha-on-white, identical
        // pre-processing to pHash (audit #13/#15); no full-size bitmap.
        val image = ImagePrep.decodeSampled(source, maxOf(size * 2, 512)) ?: return false
        val scaled = scaleToFit(image, size)
        return writeJpeg(scaled, out.toFile())
    }

    /** Downscale (never upscale) preserving aspect; alpha flattened on white. */
    private fun scaleToFit(image: BufferedImage, size: Int): BufferedImage {
        var current = image
        // Halve repeatedly for better quality on large reductions.
        while (maxOf(current.width, current.height) > size * 2) {
            current = drawScaled(current, maxOf(1, current.width / 2), maxOf(1, current.height / 2))
        }
        val scale = minOf(1.0, size.toDouble() / maxOf(current.width, current.height))
        val w = maxOf(1, (current.width * scale).toInt())
        val h = maxOf(1, (current.height * scale).toInt())
        return drawScaled(current, w, h)
    }

    private fun drawScaled(image: BufferedImage, w: Int, h: Int): BufferedImage {
        val out = BufferedImage(w, h, BufferedImage.TYPE_INT_RGB)
        val g: Graphics2D = out.createGraphics()
        try {
            g.color = Color.WHITE
            g.fillRect(0, 0, w, h)
            g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR)
            g.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY)
            g.drawImage(image, 0, 0, w, h, null)
        } finally {
            g.dispose()
        }
        return out
    }

    private fun writeJpeg(image: BufferedImage, file: File): Boolean {
        val writers = ImageIO.getImageWritersByFormatName("jpg")
        if (!writers.hasNext()) return false
        val writer = writers.next()
        return try {
            ImageIO.createImageOutputStream(file)?.use { output ->
                writer.output = output
                val param = writer.defaultWriteParam
                if (param.canWriteCompressed()) {
                    param.compressionMode = ImageWriteParam.MODE_EXPLICIT
                    param.compressionQuality = 0.85f
                }
                writer.write(null, IIOImage(image, null, null), param)
            } ?: return false
            true
        } catch (e: Exception) {
            false
        } finally {
            writer.dispose()
        }
    }

    companion object {
        private val DIRECT_PREVIEW_EXTS = setOf("jpg", "jpeg", "png", "gif", "webp")
    }
}
