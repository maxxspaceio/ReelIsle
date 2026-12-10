package dev.reelisle

import dev.reelisle.data.createRepository
import dev.reelisle.model.AssetFilter
import dev.reelisle.model.SmartRule
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.awt.Color
import java.awt.image.BufferedImage
import java.nio.file.Files
import java.nio.file.Path
import javax.imageio.ImageIO

class RepositoryTest {
    @TempDir lateinit var tmp: Path

    private fun writeImage(dir: Path, name: String, color: Color, w: Int = 64, h: Int = 48): Path {
        Files.createDirectories(dir)
        val img = BufferedImage(w, h, BufferedImage.TYPE_INT_RGB)
        val g = img.createGraphics(); g.color = color; g.fillRect(0, 0, w, h); g.dispose()
        val p = dir.resolve(name); ImageIO.write(img, "jpg", p.toFile()); return p
    }

    private fun writeVideo(dir: Path, name: String): Path? {
        Files.createDirectories(dir)
        val p = dir.resolve(name)
        val proc = try {
            ProcessBuilder(
                "ffmpeg", "-y", "-f", "lavfi", "-i", "testsrc=duration=1:size=128x96:rate=10",
                "-c:v", "libx264", "-pix_fmt", "yuv420p", p.toString()
            ).redirectErrorStream(true).start()
        } catch (e: java.io.IOException) {
            return null // ffmpeg not installed (e.g. Windows CI): video fixture is optional
        }
        proc.inputStream.readAllBytes()
        return if (proc.waitFor() == 0 && Files.exists(p)) p else null
    }

    @Test fun scanIncrementalTagsSearchTrashUndo() {
        val media = tmp.resolve("media")
        writeImage(media, "海边日落.jpg", Color.ORANGE)
        writeImage(media.resolve("sub"), "mountain.jpg", Color.BLUE)
        val video = writeVideo(media, "clip.mp4")
        val repo = createRepository(tmp.resolve("data"))
        val root = repo.addRoot(media)
        val report = repo.scanRoot(root.id)
        assertEquals(if (video != null) 3 else 2, report.added, "scan report: $report")
        assertEquals(report.added, repo.assetCount())

        // incremental: no change -> nothing added
        val again = repo.scanRoot(root.id)
        assertEquals(0, again.added)

        // tags / favorite / rating / search
        val sunset = repo.assets(AssetFilter(query = "海边")).single()
        repo.setTags(listOf(sunset.id), listOf("旅行", "日落"), emptyList())
        repo.setFavorite(listOf(sunset.id), true)
        repo.setRating(listOf(sunset.id), 5)
        assertEquals(1, repo.assets(AssetFilter(tag = "旅行")).size)
        assertEquals(1, repo.assets(AssetFilter(favoriteOnly = true)).size)
        assertEquals(1, repo.assets(AssetFilter(minRating = 4)).size)
        assertTrue(repo.tags().any { it.name == "旅行" && it.count == 1 })

        // smart folder
        val smart = repo.saveSmartFolder("精选", SmartRule(favoriteOnly = true, minRating = 4))
        assertEquals(1, repo.smartFolderAssets(smart.id).size)

        // thumbnail
        val thumb = repo.thumbnailPath(repo.asset(sunset.id)!!, 256)
        assertNotNull(thumb); assertTrue(Files.exists(thumb!!))

        // trash + undo restores file
        val original = Path.of(sunset.absolutePath)
        val op = repo.trashAssets(listOf(sunset.id))
        assertFalse(Files.exists(original), "file should be moved to trash")
        assertEquals(0, repo.assets(AssetFilter(query = "海边")).size)
        assertTrue(repo.undoOperation(op.id), "undo trash should succeed")
        assertTrue(Files.exists(original), "file should be restored")
        assertEquals(1, repo.assets(AssetFilter(query = "海边")).size)

        // export / import round trip
        val json = repo.exportMetadataJson()
        assertTrue(json.contains("旅行"))
        repo.setTags(listOf(sunset.id), emptyList(), listOf("旅行"))
        val imp = repo.importMetadataJson(json)
        assertTrue(imp.matched >= 1)
        assertEquals(1, repo.assets(AssetFilter(tag = "旅行")).size)
        repo.close()
    }

    @Test fun duplicatesAndPairing() {
        val media = tmp.resolve("media2")
        val a = writeImage(media, "a.jpg", Color.RED)
        Files.copy(a, media.resolve("a-copy.jpg"))
        writeImage(media, "b.jpg", Color.GREEN)
        val repo = createRepository(tmp.resolve("data2"))
        val root = repo.addRoot(media); repo.scanRoot(root.id)
        repo.computeHashes()
        val groups = repo.duplicateGroups("sha256")
        assertEquals(1, groups.size, "exact duplicate groups: $groups")
        assertEquals(2, groups[0].assets.size)
        val phashGroups = repo.duplicateGroups("phash", 5)
        assertTrue(phashGroups.isNotEmpty())

        // pairing: code single-use, token works, delete permission default off
        val code = repo.createPairingCode()
        val paired = repo.pair(code, "Maxx 的手机", "test-agent")
        assertNotNull(paired)
        assertFalse(paired!!.device.canDelete)
        assertNull(repo.pair(code, "again", null), "pairing code must be single-use")
        assertNotNull(repo.deviceByToken(paired.token))
        repo.setDeviceCanDelete(paired.device.id, true)
        assertTrue(repo.deviceByToken(paired.token)!!.canDelete)
        repo.revokeDevice(paired.device.id)
        assertNull(repo.deviceByToken(paired.token))
        repo.close()
    }

    @Test fun perfSmoke30kQuery() {
        val repo = createRepository(tmp.resolve("data3"))
        val media = tmp.resolve("media3"); Files.createDirectories(media)
        writeImage(media, "seed.jpg", Color.GRAY)
        val root = repo.addRoot(media); repo.scanRoot(root.id)
        repo.close()
        // bulk-insert 30k rows directly to simulate a large library
        val dbFile = tmp.resolve("data3/reelisle.db")
        val driver = androidx.sqlite.driver.bundled.BundledSQLiteDriver()
        val conn = driver.open(dbFile.toString())
        conn.prepare("BEGIN").use { it.step() }
        val stmt = conn.prepare(
            "INSERT INTO assets(library_id,root_id,rel_path,file_name,ext,media_type,size_bytes,mtime_ms,rating,favorite,status,added_at,updated_at) VALUES(1,?,?,?,?,?,?,?,?,?,?,?,?)"
        )
        for (i in 1..30000) {
            stmt.bindLong(1, root.id); stmt.bindText(2, "bulk/$i.jpg"); stmt.bindText(3, "photo-$i.jpg")
            stmt.bindText(4, "jpg"); stmt.bindText(5, "image"); stmt.bindLong(6, 100000L + i)
            stmt.bindLong(7, 1700000000000L + i); stmt.bindLong(8, (i % 6).toLong())
            stmt.bindLong(9, if (i % 10 == 0) 1 else 0); stmt.bindText(10, "active")
            stmt.bindLong(11, 1700000000000L + i); stmt.bindLong(12, 1700000000000L + i)
            stmt.step(); stmt.reset()
        }
        stmt.close(); conn.prepare("COMMIT").use { it.step() }; conn.close()

        val repo2 = createRepository(tmp.resolve("data3"))
        val t0 = System.nanoTime()
        val page = repo2.assets(AssetFilter(query = "photo-299", limit = 100))
        val searchMs = (System.nanoTime() - t0) / 1_000_000
        assertTrue(page.isNotEmpty())
        val t1 = System.nanoTime()
        val all = repo2.assets(AssetFilter(limit = 30000))
        val listMs = (System.nanoTime() - t1) / 1_000_000
        println("PERF 30k search=${searchMs}ms list30k=${listMs}ms count=${all.size}")
        assertTrue(all.size >= 30000)
        assertTrue(searchMs < 5000, "search too slow: ${searchMs}ms")
        repo2.close()
    }
}
