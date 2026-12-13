package dev.reelisle

import dev.reelisle.data.createRepository
import dev.reelisle.model.AssetFilter
import dev.reelisle.model.SearchSyntax
import dev.reelisle.model.SmartRule
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.awt.Color
import java.awt.image.BufferedImage
import java.nio.file.Files
import java.nio.file.Path
import javax.imageio.ImageIO

class OptimizationTest {
    @TempDir lateinit var tmp: Path

    private fun writeImage(dir: Path, name: String, color: Color, w: Int = 64, h: Int = 48): Path {
        Files.createDirectories(dir)
        val img = BufferedImage(w, h, BufferedImage.TYPE_INT_RGB)
        val g = img.createGraphics(); g.color = color; g.fillRect(0, 0, w, h); g.dispose()
        val p = dir.resolve(name); ImageIO.write(img, "jpg", p.toFile()); return p
    }

    @Test fun albumsTagGroupsCaptionTakenAndSearchSyntax() {
        val media = tmp.resolve("media")
        writeImage(media, "海边.jpg", Color.ORANGE, 800, 600)
        writeImage(media, "山.jpg", Color.BLUE)
        val repo = createRepository(tmp.resolve("data"))
        val root = repo.addRoot(media); repo.scanRoot(root.id)
        val sea = repo.assets(AssetFilter(query = "海边")).single()
        val mountain = repo.assets(AssetFilter(query = "山")).single()
        repo.setTags(listOf(sea.id), listOf("旅行", "日落"), emptyList())
        repo.setRating(listOf(sea.id), 5)

        // Album is a real collection, undoable membership.
        val album = repo.createAlbum("假期")
        repo.addToAlbum(album.id, listOf(sea.id, mountain.id))
        assertEquals(2, repo.assets(AssetFilter(albumId = album.id)).size)
        assertEquals(2, repo.albums().single().count)
        repo.removeFromAlbum(album.id, listOf(mountain.id))
        assertEquals(1, repo.assets(AssetFilter(albumName = "假期")).size)
        val albumOp = repo.operations().first { it.kind == "album" }
        assertTrue(repo.undoOperation(albumOp.id))
        assertEquals(2, repo.assets(AssetFilter(albumId = album.id)).size)

        // Tag groups + rename/merge/delete.
        val group = repo.createTagGroup("风景组")
        repo.setTagGroupMembers(group.id, listOf("旅行", "日落"))
        assertEquals(1, repo.tagGroups().single().count) // deduped by asset
        repo.renameTag("日落", "黄昏")
        assertTrue(repo.asset(sea.id)!!.tags.contains("黄昏"))
        repo.mergeTags("黄昏", "旅行")
        assertEquals(listOf("旅行"), repo.asset(sea.id)!!.tags)
        repo.deleteTagGroup(group.id)
        assertTrue(repo.tags().any { it.name == "旅行" }) // tags survive group delete

        // Caption + taken override survive rescan, searchable.
        repo.setCaption(listOf(sea.id), "青岛的傍晚")
        val taken = 1714521600000L // 2024-05-01 UTC-ish
        repo.setTakenAt(listOf(sea.id), taken)
        repo.scanRoot(root.id)
        val after = repo.asset(sea.id)!!
        assertEquals("青岛的傍晚", after.caption)
        assertEquals(taken, after.takenAtOverrideMs)
        assertEquals(1, repo.assets(AssetFilter(query = "青岛")).size)
        assertEquals(taken, repo.assetMeta(sea.id)!!.effectiveTakenAtMs)

        // Search syntax end to end.
        val parsed = SearchSyntax.parse("tag:旅行 rating:>=4 type:image album:假期 date:2024")
        assertTrue(parsed.errors.isEmpty(), parsed.errors.toString())
        assertEquals(1, repo.assets(parsed.filter).size)
        val bad = SearchSyntax.parse("rating:9 unknown:x 海边")
        assertEquals(2, bad.errors.size)
        assertTrue(bad.filter.query.contains("海边"))
        repo.close()
    }

    @Test fun duplicateMergeIgnoreAndKeeper() {
        val media = tmp.resolve("media2")
        val a = writeImage(media, "a.jpg", Color.RED, 800, 600)
        Files.copy(a, media.resolve("a-copy.jpg"))
        writeImage(media, "b.jpg", Color.GREEN)
        val repo = createRepository(tmp.resolve("data2"))
        val root = repo.addRoot(media); repo.scanRoot(root.id)
        repo.computeHashes()
        val group = repo.duplicateGroups("sha256").single()
        val keeper = group.assets.first()
        val loser = group.assets.last()
        repo.setTags(listOf(loser.id), listOf("珍藏"), emptyList())
        repo.setRating(listOf(loser.id), 4)
        val album = repo.createAlbum("精选集")
        repo.addToAlbum(album.id, listOf(loser.id))

        repo.mergeDuplicates(keeper.id, listOf(loser.id))
        val merged = repo.asset(keeper.id)!!
        assertTrue(merged.tags.contains("珍藏"))
        assertEquals(4, merged.rating)
        assertEquals(listOf(album.id), repo.albumIdsForAsset(keeper.id))
        assertEquals("trashed", repo.asset(loser.id)!!.status)
        assertTrue(Files.exists(Path.of(keeper.absolutePath)))

        // Ignore hides a group without deleting anything.
        val media3 = tmp.resolve("media3")
        val c = writeImage(media3, "c.jpg", Color.YELLOW)
        Files.copy(c, media3.resolve("c-copy.jpg"))
        val root3 = repo.addRoot(media3); repo.scanRoot(root3.id)
        repo.computeHashes()
        val groups = repo.duplicateGroups("sha256")
        assertEquals(1, groups.size)
        repo.ignoreDuplicateGroup("sha256", groups[0].key, groups[0].assets.map { it.id })
        assertEquals(0, repo.duplicateGroups("sha256").size)
        repo.close()
    }

    @Test fun storageHealthRelocateCacheBackupRestore() {
        val media = tmp.resolve("media4")
        writeImage(media.resolve("sub"), "x.jpg", Color.CYAN)
        writeImage(media, "y.jpg", Color.MAGENTA)
        val data = tmp.resolve("data4")
        var repo = createRepository(data)
        val root = repo.addRoot(media); repo.scanRoot(root.id)
        val asset = repo.assets().first()
        repo.setTags(listOf(asset.id), listOf("保留"), emptyList())
        repo.thumbnailPath(asset, 256)

        val stats = repo.storageStats()
        assertEquals(2, stats.totalCount)
        assertTrue(stats.totalBytes > 0)
        assertTrue(stats.byFolder.isNotEmpty() && stats.byType.isNotEmpty())
        val health = repo.healthReport()
        assertEquals("ok", health.integrity)
        assertEquals(2, health.activeCount)
        assertTrue(repo.cacheStats().totalBytes >= 0)
        val freed = repo.clearCache(listOf("thumbs"))
        assertTrue(freed >= 0)
        assertThrows(IllegalArgumentException::class.java) { repo.clearCache(listOf("trash")) }

        // Relocate keeps organisation.
        val moved = tmp.resolve("media4-moved")
        Files.move(media, moved)
        val relocated = repo.relocateRoot(root.id, moved)
        assertEquals(moved.toString(), relocated.absPath)
        repo.scanRoot(root.id)
        assertTrue(repo.asset(asset.id)!!.tags.contains("保留"))
        assertEquals(2, repo.assetCount())

        // Backup + staged restore round trip.
        val backup = repo.createBackup("test")
        assertTrue(backup.valid && Files.exists(Path.of(backup.path)))
        repo.setTags(listOf(asset.id), listOf("恢复后不应有"), emptyList())
        repo.stageRestore(Path.of(backup.path))
        assertNotNull(repo.pendingRestore())
        repo.close()
        repo = createRepository(data) // restore applies before open
        assertNull(repo.pendingRestore())
        assertFalse(repo.asset(asset.id)!!.tags.contains("恢复后不应有"))
        assertTrue(repo.asset(asset.id)!!.tags.contains("保留"))
        // Corrupt backup refused.
        val corrupt = tmp.resolve("corrupt.db")
        Files.writeString(corrupt, "not a database")
        assertThrows(IllegalArgumentException::class.java) { repo.stageRestore(corrupt) }
        repo.close()
    }

    @Test fun savedViewV2AndExportV3() {
        val media = tmp.resolve("media5")
        writeImage(media, "v.jpg", Color.PINK)
        val repo = createRepository(tmp.resolve("data5"))
        val root = repo.addRoot(media); repo.scanRoot(root.id)
        val asset = repo.assets().single()
        repo.setCaption(listOf(asset.id), "说明文字")
        val album = repo.createAlbum("相册A")
        repo.addToAlbum(album.id, listOf(asset.id))
        val group = repo.createTagGroup("组A")
        repo.setTags(listOf(asset.id), listOf("标签A"), emptyList())
        repo.setTagGroupMembers(group.id, listOf("标签A"))

        val view = repo.saveSmartFolder(
            "我的视图",
            SmartRule(albumId = album.id, rootId = root.id, sort = "taken_desc", layout = "grid"),
        )
        assertEquals("taken_desc", view.sort)
        assertEquals("grid", repo.smartFolders().single().layout)
        assertEquals(1, repo.smartFolderAssets(view.id).size)
        val copy = repo.duplicateSmartFolder(view.id)
        assertNotNull(copy)
        repo.renameSmartFolder(copy!!.id, "视图副本")

        val json = repo.exportMetadataJson()
        assertTrue(json.contains("\"version\": 3") || json.contains("\"version\":3"))
        assertTrue(json.contains("相册A") && json.contains("说明文字") && json.contains("组A"))
        // Import into a fresh library over the same media.
        val repo2 = createRepository(tmp.resolve("data5b"))
        val root2 = repo2.addRoot(media); repo2.scanRoot(root2.id)
        val report = repo2.importMetadataJson(json)
        assertEquals(1, report.matched)
        assertEquals("说明文字", repo2.assets().single().caption)
        assertEquals(1, repo2.albums().single().count)
        assertEquals(1, repo2.tagGroups().size)
        repo.close(); repo2.close()
    }

    @Test fun migrationFromV1BacksUp() {
        val media = tmp.resolve("media6")
        writeImage(media, "m.jpg", Color.BLACK)
        val data = tmp.resolve("data6")
        var repo = createRepository(data)
        val root = repo.addRoot(media); repo.scanRoot(root.id)
        repo.close()
        // Simulate a v1 database: drop v2 tables, reset version.
        val driver = androidx.sqlite.driver.bundled.BundledSQLiteDriver()
        val conn = driver.open(data.resolve("reelisle.db").toString())
        for (sql in listOf(
            "DROP TABLE IF EXISTS album_assets", "DROP TABLE IF EXISTS albums",
            "DROP TABLE IF EXISTS tag_group_members", "DROP TABLE IF EXISTS tag_groups",
            "DROP TABLE IF EXISTS asset_user_meta", "DROP TABLE IF EXISTS dup_ignores",
            "DROP TABLE IF EXISTS assets_fts", "PRAGMA user_version=1",
        )) conn.prepare(sql).use { it.step() }
        conn.close()
        repo = createRepository(data)
        assertEquals(1, repo.assetCount())
        assertTrue(repo.backups().any { it.path.contains("pre-migration") })
        assertTrue(repo.albums().isEmpty())
        repo.close()
    }
}
