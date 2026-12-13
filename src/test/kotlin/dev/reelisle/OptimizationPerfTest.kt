package dev.reelisle

import dev.reelisle.data.createRepository
import dev.reelisle.model.AssetFilter
import dev.reelisle.model.SmartRule
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.awt.Color
import java.awt.image.BufferedImage
import java.nio.file.Files
import java.nio.file.Path
import javax.imageio.ImageIO
import kotlin.system.measureNanoTime

/**
 * 30k synthetic-library benchmark for the optimization loop.
 * Prints one OPTPERF line; assertions are loose sanity bounds only,
 * the before/after comparison lives in docs/optimization-loop-2026-12-13.md.
 */
class OptimizationPerfTest {
    @TempDir lateinit var tmp: Path

    private fun medianMs(repeat: Int = 5, block: () -> Unit): Long {
        val samples = ArrayList<Long>()
        repeat(repeat) {
            samples.add(measureNanoTime(block) / 1_000_000)
        }
        return samples.sorted()[samples.size / 2]
    }

    @Test fun perf30k() {
        val media = tmp.resolve("media"); Files.createDirectories(media)
        val img = BufferedImage(64, 48, BufferedImage.TYPE_INT_RGB)
        val g = img.createGraphics(); g.color = Color.GRAY; g.fillRect(0, 0, 64, 48); g.dispose()
        ImageIO.write(img, "jpg", media.resolve("seed.jpg").toFile())
        val data = tmp.resolve("data")
        var repo = createRepository(data)
        val root = repo.addRoot(media); repo.scanRoot(root.id)
        val smart = repo.saveSmartFolder("精选", SmartRule(favoriteOnly = true, minRating = 4))
        repo.close()

        val driver = androidx.sqlite.driver.bundled.BundledSQLiteDriver()
        val conn = driver.open(data.resolve("reelisle.db").toString())
        conn.prepare("BEGIN").use { it.step() }
        val stmt = conn.prepare(
            "INSERT INTO assets(library_id,root_id,rel_path,file_name,ext,media_type,size_bytes,mtime_ms,width,height,rating,favorite,color_label,status,added_at,updated_at,sha256) " +
                "VALUES(1,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
        )
        for (i in 1..30000) {
            stmt.bindLong(1, root.id)
            stmt.bindText(2, "bulk/${i % 50}/photo-$i.jpg")
            stmt.bindText(3, "photo-$i.jpg")
            stmt.bindText(4, "jpg")
            stmt.bindText(5, if (i % 5 == 0) "video" else "image")
            stmt.bindLong(6, 100000L + i * 37L)
            stmt.bindLong(7, 1700000000000L + i * 1000L)
            stmt.bindLong(8, 4000L); stmt.bindLong(9, 3000L)
            stmt.bindLong(10, (i % 6).toLong())
            stmt.bindLong(11, if (i % 10 == 0) 1 else 0)
            if (i % 7 == 0) stmt.bindText(12, "red") else stmt.bindNull(12)
            stmt.bindText(13, "active")
            stmt.bindLong(14, 1700000000000L + i)
            stmt.bindLong(15, 1700000000000L + i)
            // 100 exact-duplicate pairs, rest unique.
            stmt.bindText(16, if (i <= 200) "dup${i % 100}" else "sha$i")
            stmt.step(); stmt.reset()
        }
        stmt.close()
        // Tags on every third asset.
        conn.prepare("INSERT INTO tags(library_id,name,created_at) VALUES(1,'旅行',0)").use { it.step() }
        conn.prepare(
            "INSERT INTO asset_tags(asset_id,tag_id,created_at) " +
                "SELECT id,(SELECT id FROM tags WHERE name='旅行'),0 FROM assets WHERE id % 3 = 0",
        ).use { it.step() }
        conn.prepare("COMMIT").use { it.step() }
        conn.close()

        val openMs = medianMs(3) {
            val r = createRepository(data); r.assetCount(); r.close()
        }
        repo = createRepository(data)
        val runtime = Runtime.getRuntime()
        System.gc(); Thread.sleep(50)
        val memBefore = runtime.totalMemory() - runtime.freeMemory()
        var held: List<dev.reelisle.model.Asset> = emptyList()
        val listMs = medianMs { held = repo.assets(AssetFilter(limit = 30000)) }
        val memAfter = runtime.totalMemory() - runtime.freeMemory()
        assertTrue(held.size >= 30000)
        val firstPageMs = medianMs { repo.assets(AssetFilter(limit = 200)) }
        val searchMs = medianMs { repo.assets(AssetFilter(query = "photo-299", limit = 100)) }
        val filterMs = medianMs {
            repo.assets(AssetFilter(mediaType = "video", minRating = 4, favoriteOnly = true, limit = 500))
        }
        val tagMs = medianMs { repo.assets(AssetFilter(tag = "旅行", limit = 500)) }
        val sortSizeMs = medianMs { repo.assets(AssetFilter(sort = "size_desc", limit = 500)) }
        val sortNameMs = medianMs { repo.assets(AssetFilter(sort = "name", limit = 500)) }
        val smartMs = medianMs { repo.smartFolderAssets(smart.id) }
        val dupMs = medianMs(3) { repo.duplicateGroups("sha256") }
        val folderMs = medianMs { repo.folderCounts() }
        val totalMs = medianMs { repo.assetsTotal(AssetFilter(query = "photo-299")) }
        assertEquals(30001, repo.assetCount())
        println(
            "OPTPERF open=${openMs}ms firstPage=${firstPageMs}ms search=${searchMs}ms " +
                "filter=${filterMs}ms tag=${tagMs}ms sortSize=${sortSizeMs}ms sortName=${sortNameMs}ms " +
                "smart=${smartMs}ms dup=${dupMs}ms folder=${folderMs}ms total=${totalMs}ms " +
                "list30k=${listMs}ms memDeltaMB=${(memAfter - memBefore) / 1048576}",
        )
        repo.close()
    }
}
