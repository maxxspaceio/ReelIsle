package dev.reelisle.core

import java.awt.Color
import java.awt.Graphics2D
import java.awt.RenderingHints
import java.awt.geom.AffineTransform
import java.awt.image.BufferedImage
import java.nio.file.Path
import javax.imageio.ImageIO
import javax.imageio.ImageReadParam

/**
 * Unified image pre-processing for thumbnails and pHash (audit #13/#15):
 * sampled decode (never materialises a huge bitmap), a hard pixel cap on
 * the header-declared dimensions, EXIF orientation applied, and alpha
 * flattened onto white. Both consumers therefore see the same pixels.
 */
object ImagePrep {

    /** Header-declared pixel ceiling (16384x16384); beyond this we refuse. */
    const val MAX_SOURCE_PIXELS: Long = 268_435_456L

    /** Decoded-bitmap pixel ceiling after subsampling. */
    const val MAX_DECODED_PIXELS: Long = 16_777_216L

    /**
     * Decode [path] subsampled so the long edge is roughly <= [maxDim]
     * (never upscaled), apply EXIF orientation (JPEG), flatten alpha on
     * white. Returns null when ImageIO has no reader, the header claims
     * more than [MAX_SOURCE_PIXELS], or decoding fails.
     */
    fun decodeSampled(path: Path, maxDim: Int): BufferedImage? {
        val raw = decodeRawSampled(path, maxDim) ?: return null
        val orientation = try {
            ExifParser.parseJpeg(path).orientation ?: 1
        } catch (e: Exception) {
            1
        }
        return orientAndFlatten(raw, orientation)
    }

    private fun decodeRawSampled(path: Path, maxDim: Int): BufferedImage? {
        return try {
            ImageIO.createImageInputStream(path.toFile())?.use { input ->
                val readers = ImageIO.getImageReaders(input)
                if (!readers.hasNext()) return null
                val reader = readers.next()
                try {
                    reader.input = input
                    val w = reader.getWidth(0)
                    val h = reader.getHeight(0)
                    if (w <= 0 || h <= 0) return null
                    if (w.toLong() * h.toLong() > MAX_SOURCE_PIXELS) return null
                    val longEdge = maxOf(w, h)
                    var factor = if (longEdge > maxDim) {
                        (longEdge + maxDim - 1) / maxDim
                    } else {
                        1
                    }
                    // Keep the decoded bitmap under the pixel ceiling even
                    // when maxDim is generous (e.g. 1600 preview of a pano).
                    while (factor > 1 &&
                        (w / factor).toLong() * (h / factor).toLong() > MAX_DECODED_PIXELS
                    ) {
                        factor++
                    }
                    if ((w / factor).toLong() * (h / factor).toLong() > MAX_DECODED_PIXELS) {
                        // factor==1 but still huge: subsample harder.
                        while ((w / factor).toLong() * (h / factor).toLong() > MAX_DECODED_PIXELS) {
                            factor++
                        }
                    }
                    val param: ImageReadParam = reader.defaultReadParam
                    if (factor > 1) param.setSourceSubsampling(factor, factor, 0, 0)
                    reader.read(0, param)
                } finally {
                    reader.dispose()
                }
            }
        } catch (e: Exception) {
            null
        }
    }

    /**
     * Apply EXIF [orientation] (1-8) and flatten alpha onto white,
     * returning an opaque RGB image. Orientation 1 still flattens.
     */
    fun orientAndFlatten(source: BufferedImage, orientation: Int): BufferedImage {
        val w = source.width
        val h = source.height
        val swap = orientation in 5..8
        val outW = if (swap) h else w
        val outH = if (swap) w else h
        val out = BufferedImage(outW, outH, BufferedImage.TYPE_INT_RGB)
        val g: Graphics2D = out.createGraphics()
        try {
            g.color = Color.WHITE
            g.fillRect(0, 0, outW, outH)
            g.setRenderingHint(
                RenderingHints.KEY_INTERPOLATION,
                RenderingHints.VALUE_INTERPOLATION_BILINEAR,
            )
            val tx = when (orientation) {
                2 -> AffineTransform(-1.0, 0.0, 0.0, 1.0, w.toDouble(), 0.0) // flip H
                3 -> AffineTransform(-1.0, 0.0, 0.0, -1.0, w.toDouble(), h.toDouble()) // rot 180
                4 -> AffineTransform(1.0, 0.0, 0.0, -1.0, 0.0, h.toDouble()) // flip V
                5 -> AffineTransform(0.0, 1.0, 1.0, 0.0, 0.0, 0.0) // transpose
                6 -> AffineTransform(0.0, 1.0, -1.0, 0.0, h.toDouble(), 0.0) // rot 90 CW
                7 -> AffineTransform(0.0, -1.0, -1.0, 0.0, h.toDouble(), w.toDouble()) // transverse
                8 -> AffineTransform(0.0, -1.0, 1.0, 0.0, 0.0, w.toDouble()) // rot 90 CCW
                else -> AffineTransform()
            }
            g.drawImage(source, tx, null)
        } finally {
            g.dispose()
        }
        return out
    }
}
