package dev.reelisle.core

import java.awt.RenderingHints
import java.awt.image.BufferedImage
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import javax.imageio.ImageIO
import kotlin.math.PI
import kotlin.math.cos

object Hashing {

    fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).toHex()

    /** Streaming SHA-256 (1 MiB chunks); null when the file cannot be read. */
    fun sha256File(path: Path): String? = try {
        val digest = MessageDigest.getInstance("SHA-256")
        Files.newInputStream(path).use { input ->
            val buffer = ByteArray(1024 * 1024)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                digest.update(buffer, 0, read)
            }
        }
        digest.digest().toHex()
    } catch (e: Exception) {
        null
    }

    private fun ByteArray.toHex(): String =
        joinToString("") { "%02x".format(it.toInt() and 0xFF) }

    /**
     * 64-bit perceptual hash (pHash), returned as 16 lowercase hex chars.
     *
     * Algorithm: decode -> scale to 32x32 grayscale (luminance
     * 0.299R+0.587G+0.114B) -> 2D DCT-II (separable) -> take the 8x8
     * low-frequency block -> median of the 63 AC coefficients (DC excluded)
     * -> bit i (row-major, MSB first) is 1 when coefficient i > median.
     * Similar images differ in few bits; duplicate detection compares
     * Hamming distance against a threshold (default 5).
     */
    fun phashImageFile(path: Path): String? {
        val image = try {
            ImageIO.read(path.toFile())
        } catch (e: Exception) {
            null
        } ?: return null
        return phash(image)
    }

    fun phash(source: BufferedImage): String {
        val size = 32
        val gray = BufferedImage(size, size, BufferedImage.TYPE_BYTE_GRAY)
        val g = gray.createGraphics()
        try {
            g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR)
            g.drawImage(source, 0, 0, size, size, null)
        } finally {
            g.dispose()
        }
        val pixels = Array(size) { y ->
            DoubleArray(size) { x -> gray.raster.getSample(x, y, 0).toDouble() }
        }
        val dct = dct2d(pixels)
        val low = DoubleArray(64) { i -> dct[i / 8][i % 8] }
        val acSorted = low.drop(1).sorted()
        val median = acSorted[acSorted.size / 2]
        var bits = 0uL
        for (i in 0 until 64) {
            bits = bits shl 1
            if (low[i] > median) bits = bits or 1uL
        }
        return bits.toString(16).padStart(16, '0')
    }

    /** Separable DCT-II over a square matrix. */
    private fun dct2d(input: Array<DoubleArray>): Array<DoubleArray> {
        val n = input.size
        val cosTable = Array(n) { u -> DoubleArray(n) { x -> cos((2 * x + 1) * u * PI / (2 * n)) } }
        // Rows.
        val tmp = Array(n) { y ->
            DoubleArray(n) { u ->
                var sum = 0.0
                for (x in 0 until n) sum += input[y][x] * cosTable[u][x]
                sum
            }
        }
        // Columns.
        return Array(n) { v ->
            DoubleArray(n) { u ->
                var sum = 0.0
                for (y in 0 until n) sum += tmp[y][u] * cosTable[v][y]
                sum
            }
        }
    }

    fun hammingDistance(aHex: String, bHex: String): Int {
        val a = aHex.toULongOrNull(16) ?: return Int.MAX_VALUE
        val b = bHex.toULongOrNull(16) ?: return Int.MAX_VALUE
        return (a xor b).countOneBits()
    }
}
