package dev.reelisle

import dev.reelisle.core.Hashing
import dev.reelisle.core.Trash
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

/**
 * Regression tests for the data-layer audit fixes. Each test names the
 * audit item it covers.
 */
class AuditDataTest {
    @TempDir lateinit var tmp: Path

    private fun writeImage(
        dir: Path, name: String, color: Color = Color.ORANGE,
        w: Int = 64, h: Int = 48, pattern: Boolean = true,
    ): Path {
        Files.createDirectories(dir)
        val img = BufferedImage(w, h, BufferedImage.TYPE_INT_RGB)
        val g = img.createGraphics()
        g.color = color; g.fillRect(0, 0, w, h)
        if (pattern) {
            g.color = Color.BLACK; g.fillRect(0, 0, w / 2, h / 2)
            g.color = Color.WHITE; g.fillOval(w / 3, h / 3, w / 3, h / 3)
        }
        g.dispose()
        val p = dir.resolve(name)
        ImageIO.write(img, if (name.endsWith(".png")) "png" else "jpg", p.toFile())
        return p
    }

    /** #3: external move within a root keeps tags/rating (same row). */
    @Test fun externalMoveKeepsOrganisation() {
        val media = tmp.resolve("media")
        val file = writeImage(media, "sunset.jpg")
        val repo = createRepository(tmp.resolve("data"))
        val root = repo.addRoot(media)
        repo.scanRoot(root.id)
        val asset = repo.assets().single()
        repo.setTags(listOf(asset.id), listOf("旅行"), emptyList())
        repo.setRating(listOf(asset.id), 5)
        repo.setFavorite(listOf(asset.id), true)

        // External move into a subfolder, then rescan.
        val sub = media.resolve("2024")
        Files.createDirectories(sub)
        Files.move(file, sub.resolve("sunset.jpg"))
        repo.scanRoot(root.id)

        val after = repo.assets().single()
        assertEquals(asset.id, after.id, "row should be reused, not recreated")
        assertEquals("2024/sunset.jpg", after.relPath)
        assertEquals(listOf("旅行"), after.tags)
        assertEquals(5, after.rating)
        assertTrue(after.favorite)
        repo.close()
    }

    /** #3: external rename matched by sha256 keeps organisation. */
    @Test fun externalRenameRelinksBySha256() {
        val media = tmp.resolve("media")
        val file = writeImage(media, "IMG_0001.jpg")
        val repo = createRepository(tmp.resolve("data"))
        val root = repo.addRoot(media)
        repo.scanRoot(root.id)
        val asset = repo.assets().single()
        repo.setTags(listOf(asset.id), listOf("家人"), emptyList())
        repo.computeHashes()

        Files.move(file, media.resolve("birthday.jpg"))
        repo.scanRoot(root.id)

        val after = repo.assets().single()
        assertEquals(asset.id, after.id)
        assertEquals("birthday.jpg", after.fileName)
        assertEquals(listOf("家人"), after.tags)
        repo.close()
    }

    /** #17: move out of a root, scan (missing), move into a new root. */
    @Test fun moveToNewRootRelinks() {
        val mediaA = tmp.resolve("a")
        val mediaB = tmp.resolve("b")
        val file = writeImage(mediaA, "photo.jpg")
        writeImage(mediaA, "keep.jpg", Color.BLUE)
        Files.createDirectories(mediaB)
        val repo = createRepository(tmp.resolve("data"))
        val rootA = repo.addRoot(mediaA)
        repo.scanRoot(rootA.id)
        // Two assets (photo + keep): pick photo explicitly.
        val asset = repo.assets().first { it.fileName == "photo.jpg" }
        repo.setTags(listOf(asset.id), listOf("精选"), emptyList())

        val outside = tmp.resolve("outside.jpg")
        Files.move(file, outside)
        repo.scanRoot(rootA.id)
        assertEquals(1, repo.assets().size) // only keep.jpg remains active

        Files.move(outside, mediaB.resolve("photo.jpg"))
        val rootB = repo.addRoot(mediaB)
        repo.scanRoot(rootB.id)

        val after = repo.assets().first { it.fileName == "photo.jpg" }
        assertEquals(asset.id, after.id)
        assertEquals(rootB.id, after.rootId)
        assertEquals(listOf("精选"), after.tags)
        // Relinked, not duplicated: still just photo + keep.
        assertEquals(2, repo.assets().size)
        repo.close()
    }

    /** #4: overlapping / aliased / dataDir-containing roots rejected. */
    @Test fun rootOverlapRejected() {
        val media = tmp.resolve("media")
        Files.createDirectories(media.resolve("sub"))
        val data = tmp.resolve("data")
        val repo = createRepository(data)
        val root = repo.addRoot(media)

        // Same directory again (alias) returns the existing root.
        assertEquals(root.id, repo.addRoot(media).id)
        assertEquals(root.id, repo.addRoot(media.resolve("sub").resolve("..")).id)
        // Descendant and ancestor overlap are rejected.
        assertThrows(IllegalArgumentException::class.java) {
            repo.addRoot(media.resolve("sub"))
        }
        assertThrows(IllegalArgumentException::class.java) {
            repo.addRoot(tmp)
        }
        // A root containing the data directory is rejected.
        val repo2Data = tmp.resolve("other").resolve("data")
        val repo2 = createRepository(repo2Data)
        assertThrows(IllegalArgumentException::class.java) {
            repo2.addRoot(tmp.resolve("other"))
        }
        assertThrows(IllegalArgumentException::class.java) {
            repo2.addRoot(repo2Data)
        }
        repo.close(); repo2.close()
    }

    /** #5: empty enumeration over a populated root marks nothing missing. */
    @Test fun emptyMountDoesNotMarkMissing() {
        val media = tmp.resolve("media")
        val file = writeImage(media, "a.jpg")
        writeImage(media, "b.jpg", Color.BLUE)
        val repo = createRepository(tmp.resolve("data"))
        val root = repo.addRoot(media)
        repo.scanRoot(root.id)
        assertEquals(2, repo.assets().size)

        // Simulate an empty mount point: directory exists, files gone.
        Files.delete(file)
        Files.delete(media.resolve("b.jpg"))
        val report = repo.scanRoot(root.id)
        assertEquals(0, report.missing)
        assertEquals(2, repo.assets().size, "assets must survive empty mount")
        repo.close()
    }

    /** #1: a trashed asset is not resurrected by a rescan. */
    @Test fun scanDoesNotResurrectTrashed() {
        val media = tmp.resolve("media")
        writeImage(media, "a.jpg")
        val repo = createRepository(tmp.resolve("data"))
        val root = repo.addRoot(media)
        repo.scanRoot(root.id)
        val asset = repo.assets().single()
        repo.trashAssets(listOf(asset.id))
        assertEquals(0, repo.assets().size)
        repo.scanRoot(root.id)
        assertEquals(0, repo.assets().size)
        assertEquals("trashed", repo.asset(asset.id)?.status)
        repo.close()
    }

    /** #7: import is undoable; version validated; sha256 match works. */
    @Test fun importUndoableAndVersionChecked() {
        val media = tmp.resolve("media")
        writeImage(media, "a.jpg")
        val repo = createRepository(tmp.resolve("data"))
        val root = repo.addRoot(media)
        repo.scanRoot(root.id)
        val asset = repo.assets().single()
        repo.computeHashes()
        val exported = repo.exportMetadataJson()
        assertTrue(exported.contains("\"sha256\""), "export carries sha256")
        assertTrue(exported.contains("\"relPath\""), "export carries relPath")

        // Mutate, then import a hand-built v2 export matched by sha256
        // (path deliberately wrong, as after a library relocation).
        val sha = repo.asset(asset.id)!!.sha256!!
        val json = """
            {"version":2,"exportedAt":0,"assets":[
              {"path":"/nonexistent/a.jpg","tags":["导入"],"rating":4,
               "favorite":true,"colorLabel":"red","sha256":"$sha",
               "relPath":"a.jpg","rootName":"media"}],
             "smartFolders":[]}
        """.trimIndent()
        val report = repo.importMetadataJson(json)
        assertEquals(1, report.matched)
        val imported = repo.asset(asset.id)!!
        assertEquals(listOf("导入"), imported.tags)
        assertEquals(4, imported.rating)
        assertTrue(imported.favorite)
        assertEquals("red", imported.colorLabel)

        val importOp = repo.operations().first { it.kind == "import" }
        assertTrue(repo.undoOperation(importOp.id), "import undo should succeed")
        val restored = repo.asset(asset.id)!!
        assertEquals(emptyList<String>(), restored.tags)
        assertEquals(0, restored.rating)
        assertFalse(restored.favorite)
        assertNull(restored.colorLabel)

        assertThrows(IllegalArgumentException::class.java) {
            repo.importMetadataJson(
                """{"version":99,"exportedAt":0,"assets":[],"smartFolders":[]}""",
            )
        }
        repo.close()
    }

    /** #8: undo does not overwrite a later edit (conflict), retryable. */
    @Test fun undoConflictKeepsLaterEdit() {
        val media = tmp.resolve("media")
        writeImage(media, "a.jpg")
        val repo = createRepository(tmp.resolve("data"))
        val root = repo.addRoot(media)
        repo.scanRoot(root.id)
        val asset = repo.assets().single()

        repo.setRating(listOf(asset.id), 3)
        val ratingOp = repo.operations().first { it.kind == "rating" }
        repo.setRating(listOf(asset.id), 5) // later edit

        assertFalse(repo.undoOperation(ratingOp.id), "conflicting undo must fail")
        assertEquals(5, repo.asset(asset.id)!!.rating, "later edit preserved")

        // Put the value back to the recorded 'after' and retry: the
        // partial/conflict state must allow a successful retry.
        repo.setRating(listOf(asset.id), 3)
        assertTrue(repo.undoOperation(ratingOp.id))
        assertEquals(0, repo.asset(asset.id)!!.rating)
        repo.close()
    }

    /**
     * #11: near-uniform images get no pHash, and different solid
     * colours must not collide into a phash group. (Byte-identical
     * copies of a solid image still group via sha256 — see
     * RepositoryTest.duplicatesAndPairing.)
     */
    @Test fun phashSolidColourExcluded() {
        val solid = BufferedImage(64, 64, BufferedImage.TYPE_INT_RGB)
        val g = solid.createGraphics(); g.color = Color.WHITE
        g.fillRect(0, 0, 64, 64); g.dispose()
        assertNull(Hashing.phash(solid), "solid image must have no pHash")

        val media = tmp.resolve("media")
        writeImage(media, "white.png", Color.WHITE, pattern = false)
        writeImage(media, "black.png", Color.BLACK, pattern = false)
        writeImage(media, "pattern.png", Color.ORANGE)
        val repo = createRepository(tmp.resolve("data"))
        val root = repo.addRoot(media)
        repo.scanRoot(root.id)
        repo.computeHashes()
        val groups = repo.duplicateGroups("phash", 5)
        assertTrue(
            groups.none { group ->
                group.assets.any { it.fileName == "white.png" || it.fileName == "black.png" }
            },
            "different solid colours must not form a phash group: $groups",
        )
        repo.close()
    }

    /** #16: rename rejects extension change / reserved / trailing dot. */
    @Test fun renameValidation() {
        val media = tmp.resolve("media")
        writeImage(media, "photo.jpg")
        val repo = createRepository(tmp.resolve("data"))
        val root = repo.addRoot(media)
        repo.scanRoot(root.id)
        val asset = repo.assets().single()

        for (bad in listOf(
            "photo.png", "photo.txt", "photo", "CON.jpg", "photo.jpg.",
            "photo .jpg", "sub/photo.jpg",
        )) {
            val op = repo.renameAssets(mapOf(asset.id to bad))
            assertEquals("failed", op.status, "rename to '$bad' must be rejected")
            assertTrue(Files.exists(media.resolve("photo.jpg")))
        }
        // Case-only rename works (temp-name two-step).
        val ok = repo.renameAssets(mapOf(asset.id to "Photo.jpg"))
        assertEquals("done", ok.status, ok.summary)
        assertEquals("Photo.jpg", repo.asset(asset.id)!!.fileName)
        assertTrue(Files.exists(media.resolve("Photo.jpg")))
        // And its undo works too.
        assertTrue(repo.undoOperation(ok.id))
        assertEquals("photo.jpg", repo.asset(asset.id)!!.fileName)
        repo.close()
    }

    /** #21: image filter includes gif; tag filter is case-insensitive. */
    @Test fun imageFilterIncludesGifAndTagNocase() {
        val media = tmp.resolve("media")
        writeImage(media, "still.jpg")
        // Minimal GIF via ImageIO.
        Files.createDirectories(media)
        val gif = BufferedImage(16, 16, BufferedImage.TYPE_INT_RGB)
        ImageIO.write(gif, "gif", media.resolve("anim.gif").toFile())
        val repo = createRepository(tmp.resolve("data"))
        val root = repo.addRoot(media)
        repo.scanRoot(root.id)
        assertEquals(2, repo.assets().size)
        assertEquals(
            2, repo.assets(AssetFilter(mediaType = "image")).size,
            "image filter must include gif",
        )
        assertEquals(1, repo.assets(AssetFilter(mediaType = "gif")).size)

        val still = repo.assets(AssetFilter(query = "still")).single()
        repo.setTags(listOf(still.id), listOf("Travel"), emptyList())
        assertEquals(1, repo.assets(AssetFilter(tag = "travel")).size)
        assertEquals(1, repo.assets(AssetFilter(tag = "TRAVEL")).size)
        // Adding the same tag in another case does not duplicate it.
        repo.setTags(listOf(still.id), listOf("travel"), emptyList())
        assertEquals(1, repo.asset(still.id)!!.tags.size)
        repo.close()
    }

    /** #22: searching a root folder name matches its assets. */
    @Test fun searchMatchesRootName() {
        val media = tmp.resolve("VacationPhotos")
        writeImage(media, "img001.jpg")
        val other = tmp.resolve("WorkDocs")
        writeImage(other, "img002.jpg", Color.BLUE)
        val repo = createRepository(tmp.resolve("data"))
        repo.scanRoot(repo.addRoot(media).id)
        repo.scanRoot(repo.addRoot(other).id)
        val hits = repo.assets(AssetFilter(query = "VacationPhotos"))
        assertEquals(1, hits.size)
        assertEquals("img001.jpg", hits.single().fileName)
        repo.close()
    }

    /** #20: default assets() does not truncate; assetsTotal counts all. */
    @Test fun assetsTotalAndNoSilentTruncation() {
        val media = tmp.resolve("media")
        for (i in 1..5) writeImage(media, "p$i.jpg", Color(i * 40, 0, 0))
        val repo = createRepository(tmp.resolve("data"))
        val root = repo.addRoot(media)
        repo.scanRoot(root.id)
        assertEquals(5, repo.assets().size)
        assertEquals(5, repo.assetsTotal())
        assertEquals(2, repo.assets(AssetFilter(limit = 2)).size)
        assertEquals(5, repo.assetsTotal(AssetFilter(limit = 2)))
        val smart = repo.saveSmartFolder(
            "全部", SmartRule(mediaType = "IMAGE", minRating = -1),
        )
        assertTrue(smart.ruleJson.contains("\"minRating\":0"), smart.ruleJson)
        assertEquals(5, repo.smartFolderAssets(smart.id).size)
        repo.close()
    }

    /** #25: undo after removeRoot is a failure, not a false success. */
    @Test fun undoAfterRemoveRootFails() {
        val media = tmp.resolve("media")
        writeImage(media, "a.jpg")
        val repo = createRepository(tmp.resolve("data"))
        val root = repo.addRoot(media)
        repo.scanRoot(root.id)
        val asset = repo.assets().single()
        repo.setRating(listOf(asset.id), 4)
        val op = repo.operations().first { it.kind == "rating" }
        repo.removeRoot(root.id)
        assertFalse(repo.undoOperation(op.id))
        repo.close()
    }

    /** #14: removeRoot purges thumbnail cache files. */
    @Test fun removeRootPurgesThumbnails() {
        val media = tmp.resolve("media")
        writeImage(media, "a.jpg")
        val data = tmp.resolve("data")
        val repo = createRepository(data)
        val root = repo.addRoot(media)
        repo.scanRoot(root.id)
        val asset = repo.assets().single()
        val thumb = repo.thumbnailPath(asset, 256)
        assertNotNull(thumb); assertTrue(Files.exists(thumb!!))
        repo.removeRoot(root.id)
        assertFalse(Files.exists(thumb), "thumbnail cache must be purged")
        repo.close()
    }

    /** #27: a second repository on the same dataDir is refused. */
    @Test fun singleInstanceLock() {
        val data = tmp.resolve("data")
        val repo = createRepository(data)
        assertThrows(IllegalStateException::class.java) {
            createRepository(data)
        }
        repo.close()
        // After close, reopening works.
        createRepository(data).close()
    }

    /** #19: $I metadata parses exactly (v2 length-prefixed path). */
    @Test fun recycleInfoParsing() {
        val path = "C:\\Users\\maxx\\Pictures\\a.jpg"
        val pathBytes = path.toByteArray(Charsets.UTF_16LE)
        val buf = java.nio.ByteBuffer.allocate(28 + pathBytes.size + 2)
            .order(java.nio.ByteOrder.LITTLE_ENDIAN)
        buf.putLong(2L) // version
        buf.putLong(12345L) // size
        buf.putLong(0L) // deletion time
        buf.putInt(path.length + 1) // char count incl. NUL
        buf.put(pathBytes)
        buf.putShort(0)
        val parsed = Trash.parseRecycleInfo(buf.array())
        assertNotNull(parsed)
        assertEquals(path, parsed!!.originalPath)
        assertEquals(12345L, parsed.sizeBytes)
        assertNull(Trash.parseRecycleInfo(ByteArray(10)))
    }

    /** #21: colour label enum validation. */
    @Test fun colorLabelValidation() {
        val media = tmp.resolve("media")
        writeImage(media, "a.jpg")
        val repo = createRepository(tmp.resolve("data"))
        val root = repo.addRoot(media)
        repo.scanRoot(root.id)
        val asset = repo.assets().single()
        repo.setColorLabel(listOf(asset.id), "RED")
        assertEquals("red", repo.asset(asset.id)!!.colorLabel)
        assertThrows(IllegalArgumentException::class.java) {
            repo.setColorLabel(listOf(asset.id), "pink")
        }
        assertEquals(1, repo.assets(AssetFilter(colorLabel = "red")).size)
        assertEquals(0, repo.assets(AssetFilter(colorLabel = "pink")).size)
        repo.close()
    }
}
