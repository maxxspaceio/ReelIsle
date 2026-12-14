package dev.reelisle

import dev.reelisle.ai.AiRetryPolicy
import dev.reelisle.ai.AiStore
import dev.reelisle.ai.ExifOrientation
import dev.reelisle.ai.FaceRecord
import dev.reelisle.ai.FetchResponse
import dev.reelisle.ai.ModelFile
import dev.reelisle.ai.ModelFetcher
import dev.reelisle.ai.ModelManager
import dev.reelisle.ai.ModelPack
import dev.reelisle.ai.SensitiveMask
import dev.reelisle.ai.Suggestion
import dev.reelisle.ai.parseContentRange
import dev.reelisle.ai.validateContentRange
import dev.reelisle.model.Asset
import dev.reelisle.model.DupGroup
import dev.reelisle.ui.applyChipFilter
import dev.reelisle.ui.applyQueryFilter
import dev.reelisle.ui.batchRenameNames
import dev.reelisle.ui.canCheckDuplicate
import dev.reelisle.ui.enforceDuplicateKeepers
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicInteger

/**
 * Audit-fix regression tests (UI/AI): OCR masking variants, download
 * Range validation / breakpoint preservation, failed-job backoff,
 * model-missing deferral, split ownership, duplicate keepers,
 * rename preview order, EXIF orientation, model verify/repair.
 */
class AuditUiAiTest {
    @TempDir lateinit var tmp: Path

    // ------------------------------------------------------------ OCR masking

    @Test fun ocrMaskingFullWidthDigitsAndSpaces() {
        // Full-width card number with full-width spaces.
        val masked = SensitiveMask.mask("卡号 ６２２２　０２１２　３４５６　７８９０")
        assertFalse(masked.contains("6222"), masked)
        assertFalse(masked.contains("3456"), masked)
        assertTrue(masked.endsWith("7890"), masked)
        // Full-width mobile.
        val mobile = SensitiveMask.mask("电话 １３８００１３８０００")
        assertEquals("电话 138****8000", mobile)
    }

    @Test fun ocrMaskingDotTabNewlineSeparators() {
        // Continuous 19-digit card and hyphen-grouped card (regression:
        // a lazy-quantifier regex once required a separator between
        // every digit, so both leaked unmasked).
        assertEquals(
            "银行卡号 **** **** **** 0123",
            SensitiveMask.mask("银行卡号 6222021234567890123"),
        )
        assertEquals(
            "卡号 **** **** **** 7890",
            SensitiveMask.mask("卡号 6222-0212-3456-7890"),
        )
        val dotted = SensitiveMask.mask("卡号 6222.0212.3456.7890")
        assertFalse(dotted.contains("3456"), dotted)
        assertTrue(dotted.endsWith("7890"), dotted)
        val tabbed = SensitiveMask.mask("卡号 6222\t0212\t3456\t7890")
        assertFalse(tabbed.contains("0212"), tabbed)
        val lined = SensitiveMask.mask("卡号 6222 0212\n3456 7890")
        assertFalse(lined.contains("3456"), lined)
        assertTrue(lined.endsWith("7890"), lined)
        val fullDot = SensitiveMask.mask("卡号 6222．0212．3456．7890")
        assertFalse(fullDot.contains("3456"), fullDot)
    }

    @Test fun ocrMaskingGroupedMobile() {
        assertEquals("电话 138****8000", SensitiveMask.mask("电话 138 0013 8000"))
        assertEquals("电话 138****8000", SensitiveMask.mask("电话 138-0013-8000"))
        assertEquals("电话 138****8000", SensitiveMask.mask("电话 138　0013　8000"))
        // Short numbers / dates / amounts stay readable.
        assertEquals("日期 2026-12-12", SensitiveMask.mask("日期 2026-12-12"))
        assertEquals("金额 1234.56 元", SensitiveMask.mask("金额 1234.56 元"))
        assertEquals("编号 12345678", SensitiveMask.mask("编号 12345678"))
    }

    // ------------------------------------------------------------ download Range

    @Test fun contentRangeValidation() {
        assertEquals(
            dev.reelisle.ai.ContentRange(100, 999, 1000),
            parseContentRange("bytes 100-999/1000"),
        )
        assertNull(parseContentRange("bytes */1000"))
        assertNull(validateContentRange("bytes 100-999/1000", 100, 1000))
        assertNull(validateContentRange("bytes 100-999/*", 100, 1000))
        // Wrong start (would corrupt the partial file if appended).
        assertNotNull(validateContentRange("bytes 0-999/1000", 100, 1000))
        // End beyond pinned size / total mismatch / missing header.
        assertNotNull(validateContentRange("bytes 100-1000/1001", 100, 1000))
        assertNotNull(validateContentRange("bytes 100-999/2000", 100, 1000))
        assertNotNull(validateContentRange("", 100, 1000))
        assertNotNull(validateContentRange("garbage", 100, 1000))
    }

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { "%02x".format(it) }

    private fun packFor(payload: ByteArray, urls: List<String>): ModelPack {
        val file = ModelFile("test.onnx", payload.size.toLong(), sha256Hex(payload), urls)
        return ModelPack("test", "测试", "测试", "test", "MIT", "https://example.com", listOf(file))
    }

    @Test fun downloadRejectsMismatchedRangeAndKeepsBreakpoint() {
        val payload = ByteArray(10_000) { (it % 251).toByte() }
        val pack = packFor(payload, listOf("https://example.com/a", "https://example.com/b"))
        val calls = AtomicInteger(0)
        val fetcher = ModelFetcher { _, rangeStart ->
            when (calls.incrementAndGet()) {
                // 1st: truncated 200 body -> breakpoint 4000.
                1 -> FetchResponse(200, ByteArrayInputStream(payload.copyOfRange(0, 4000)))
                // 2nd: 206 but range starts at 0, not at the breakpoint.
                2 -> FetchResponse(
                    206, ByteArrayInputStream(payload),
                    contentRange = "bytes 0-${payload.size - 1}/${payload.size}",
                    contentLength = payload.size.toLong(),
                )
                // 3rd: correct resume.
                else -> FetchResponse(
                    206,
                    ByteArrayInputStream(payload.copyOfRange(rangeStart.toInt(), payload.size)),
                    contentRange = "bytes $rangeStart-${payload.size - 1}/${payload.size}",
                    contentLength = payload.size - rangeStart,
                )
            }
        }
        val manager = ModelManager(tmp.resolve("data"), fetcher)
        manager.download(pack)
        assertTrue(manager.isInstalled(pack))
        assertArrayEquals(payload, Files.readAllBytes(manager.filePath(pack.files[0])))
    }

    @Test fun download200DoesNotDiscardBreakpointOnInterrupt() {
        val payload = ByteArray(10_000) { (it % 251).toByte() }
        val pack = packFor(payload, listOf("https://example.com/a"))
        val rangeStarts = mutableListOf<Long>()
        val calls = AtomicInteger(0)
        val fetcher = ModelFetcher { _, rangeStart ->
            rangeStarts.add(rangeStart)
            when (calls.incrementAndGet()) {
                // Truncated body -> breakpoint 6000.
                1 -> FetchResponse(200, ByteArrayInputStream(payload.copyOfRange(0, 6000)))
                // Server ignores Range (200) and truncates again: the old
                // 6000-byte breakpoint must survive, not restart from 3000.
                2 -> FetchResponse(200, ByteArrayInputStream(payload.copyOfRange(0, 3000)))
                // Resume must therefore ask from 6000.
                else -> FetchResponse(
                    206,
                    ByteArrayInputStream(payload.copyOfRange(rangeStart.toInt(), payload.size)),
                    contentRange = "bytes $rangeStart-${payload.size - 1}/${payload.size}",
                    contentLength = payload.size - rangeStart,
                )
            }
        }
        val manager = ModelManager(tmp.resolve("data"), fetcher)
        manager.download(pack)
        assertTrue(manager.isInstalled(pack))
        assertEquals(6000L, rangeStarts[2], "breakpoint must be preserved across a 200")
    }

    @Test fun downloadCapsWritesAtPinnedSize() {
        val payload = ByteArray(5_000) { (it % 251).toByte() }
        val pack = packFor(payload, listOf("https://example.com/a", "https://example.com/b"))
        val calls = AtomicInteger(0)
        val fetcher = ModelFetcher { _, _ ->
            if (calls.incrementAndGet() == 1) {
                // Oversized body: must be rejected, not written past the cap.
                FetchResponse(200, ByteArrayInputStream(ByteArray(9_000) { 7 }))
            } else {
                FetchResponse(200, ByteArrayInputStream(payload))
            }
        }
        val manager = ModelManager(tmp.resolve("data"), fetcher)
        manager.download(pack)
        assertTrue(manager.isInstalled(pack))
        assertArrayEquals(payload, Files.readAllBytes(manager.filePath(pack.files[0])))
    }

    @Test fun modelVerifyAndRepair() {
        val payload = ByteArray(4_000) { (it % 251).toByte() }
        val pack = packFor(payload, listOf("https://example.com/a"))
        val manager = ModelManager(
            tmp.resolve("data"),
            ModelFetcher { _, _ -> FetchResponse(200, ByteArrayInputStream(payload)) },
        )
        manager.download(pack)
        assertTrue(manager.verifyPack(pack).isEmpty())
        assertTrue(manager.isVerified(pack))
        // Corrupt the installed file in place (same size, wrong bytes):
        // size-only isInstalled still says yes, verify must catch it.
        val path = manager.filePath(pack.files[0])
        val corrupted = Files.readAllBytes(path)
        corrupted[0] = (corrupted[0] + 1).toByte()
        Files.write(path, corrupted)
        assertTrue(manager.isInstalled(pack))
        assertEquals(listOf("test.onnx"), manager.verifyPack(pack))
        val repaired = manager.repairPack(pack)
        assertEquals(listOf("test.onnx"), repaired)
        assertTrue(manager.isVerified(pack))
        assertArrayEquals(payload, Files.readAllBytes(path))
    }

    // ------------------------------------------------------------ queue policy

    @Test fun failedJobBackoffAndTerminalState() {
        assertEquals(30_000L, AiRetryPolicy.backoffMs(1))
        assertEquals(60_000L, AiRetryPolicy.backoffMs(2))
        assertNull(AiRetryPolicy.backoffMs(AiRetryPolicy.MAX_ATTEMPTS))
        assertTrue(AiRetryPolicy.isTerminal(AiRetryPolicy.MAX_ATTEMPTS))

        val store = AiStore(tmp.resolve("data"))
        val assets = listOf(Triple(1L, 1000L, 500L))
        assertEquals(1, store.enqueueChanged(assets, listOf("clip")))
        // Fail until attempts are exhausted: each failure re-queues with
        // backoff (not due immediately), finally terminal 'failed'.
        repeat(AiRetryPolicy.MAX_ATTEMPTS) { attempt ->
            val job = store.nextJob(nowMs = Long.MAX_VALUE / 2)!!
            assertEquals(attempt + 1, job.attempts)
            store.finishJob(job, 1000L, 500L, "boom")
            if (attempt < AiRetryPolicy.MAX_ATTEMPTS - 1) {
                assertEquals(1, store.queueStats().queued)
                assertNull(store.nextJob(nowMs = 0L), "backoff job must not be due yet")
            }
        }
        assertEquals(1, store.queueStats().failed)
        // Same file version: enqueue must NOT resurrect a terminal failure.
        assertEquals(0, store.enqueueChanged(assets, listOf("clip")))
        assertEquals(1, store.queueStats().failed)
        // File changed: re-queued with attempts reset.
        assertEquals(1, store.enqueueChanged(listOf(Triple(1L, 2000L, 500L)), listOf("clip")))
        // Manual retry also resets.
        val job = store.nextJob(nowMs = Long.MAX_VALUE / 2)!!
        assertEquals(1, job.attempts)
        store.close()
    }

    @Test fun modelMissingJobIsDeferredNotDone() {
        val store = AiStore(tmp.resolve("data"))
        store.enqueueChanged(listOf(Triple(1L, 1000L, 500L)), listOf("ocr"))
        val job = store.nextJob()!!
        store.deferJob(job, "模型未下载")
        val stats = store.queueStats()
        assertEquals(1, stats.queued)
        assertEquals(0, stats.done)
        assertEquals(0, stats.failed)
        // Deferred into the future so other kinds are not head-of-line
        // blocked; attempt not counted once it becomes due again.
        assertNull(store.nextJob(), "deferred job must not be due immediately")
        val again = store.nextJob(nowMs = System.currentTimeMillis() + 61_000)!!
        assertEquals(1, again.attempts)
        store.close()
    }

    @Test fun wipeClearsPausedFlag() {
        val store = AiStore(tmp.resolve("data"))
        store.setMeta("paused", "1")
        store.clearAll()
        assertNull(store.getMeta("paused"))
        store.close()
    }

    // ------------------------------------------------------------ suggestions

    @Test fun suggestionBoundToFileVersionAndTagSync() {
        val store = AiStore(tmp.resolve("data"))
        val now = System.currentTimeMillis()
        store.saveSuggestions(
            1L,
            listOf(Suggestion(1L, "风景", 0.6, 0.42, "pending", "test", now)),
            fileMtimeMs = 111L, fileSizeBytes = 222L,
        )
        val saved = store.suggestionsForAsset(1L).single()
        assertEquals(111L, saved.fileMtimeMs)
        assertEquals(222L, saved.fileSizeBytes)
        // Manual tag add syncs to accepted; removal returns to pending.
        store.syncTagDecision(listOf(1L), "风景", tagPresent = true)
        assertEquals("accepted", store.suggestionsForAsset(1L).single().status)
        store.syncTagDecision(listOf(1L), "风景", tagPresent = false)
        assertEquals("pending", store.suggestionsForAsset(1L).single().status)
        // Batch status update counts only pending rows.
        assertEquals(1, store.setSuggestionStatuses(listOf(1L to "风景"), "rejected"))
        assertEquals(0, store.setSuggestionStatuses(listOf(1L to "风景"), "accepted"))
        store.close()
    }

    @Test fun allPendingSuggestionsPagesBeyond500() {
        val store = AiStore(tmp.resolve("data"))
        val now = System.currentTimeMillis()
        for (id in 1L..520L) {
            store.saveSuggestions(
                id,
                listOf(Suggestion(id, "风景", 0.5, 0.4, "pending", "test", now)),
            )
        }
        assertEquals(500, store.pendingSuggestions().size)
        assertEquals(520, store.allPendingSuggestions().size)
        store.close()
    }

    // ------------------------------------------------------------ persons

    @Test fun splitFacesValidatesOwnership() {
        val store = AiStore(tmp.resolve("data"))
        val a = store.createPerson("甲")
        val b = store.createPerson("乙")
        store.replaceFaces(
            1L,
            listOf(FaceRecord(0, 1L, a, 0.1f, 0.1f, 0.2f, 0.2f, 0.9, false)),
            listOf(FloatArray(128) { 0.1f }),
        )
        store.replaceFaces(
            2L,
            listOf(FaceRecord(0, 2L, b, 0.1f, 0.1f, 0.2f, 0.2f, 0.9, false)),
            listOf(FloatArray(128) { 0.1f }),
        )
        val faceOfB = store.facesForPerson(b).single().id
        // Splitting B's face while expecting A must change nothing.
        assertEquals(-1L, store.splitFaces(listOf(faceOfB), expectedPersonId = a))
        assertEquals(1, store.facesForPerson(b).size)
        assertEquals(2, store.persons().size)
        // Correct owner works; missing face id is rejected too.
        assertEquals(-1L, store.splitFaces(listOf(999_999L), expectedPersonId = b))
        val newId = store.splitFaces(listOf(faceOfB), expectedPersonId = b)
        assertTrue(newId > 0)
        assertEquals(1, store.facesForPerson(newId).size)
        store.close()
    }

    @Test fun replaceFacesKeepsOtherEmptyPersonAndCreatesMissing() {
        val store = AiStore(tmp.resolve("data"))
        // Two unnamed groups created up front; attaching faces to the
        // first must not delete the second (still empty) group, or
        // attaching to it next fails the faces.person_id foreign key.
        val a = store.createPerson()
        val b = store.createPerson()
        store.replaceFaces(
            1L,
            listOf(FaceRecord(0, 1L, a, 0.1f, 0.1f, 0.2f, 0.2f, 0.9, false)),
            listOf(FloatArray(128) { 0.1f }),
        )
        store.replaceFaces(
            2L,
            listOf(FaceRecord(0, 2L, b, 0.1f, 0.1f, 0.2f, 0.2f, 0.9, false)),
            listOf(FloatArray(128) { 0.1f }),
        )
        assertEquals(2, store.persons().size)
        // A person id whose row is gone (merged/deleted mid-inference,
        // or never created) is recreated instead of FK-failing.
        store.replaceFaces(
            3L,
            listOf(FaceRecord(0, 3L, 999L, 0.1f, 0.1f, 0.2f, 0.2f, 0.9, false)),
            listOf(FloatArray(128) { 0.1f }),
        )
        assertEquals(1, store.facesForPerson(999L).size)
        assertEquals(3, store.persons().size)
        store.close()
    }

    @Test fun exclusionLeavesNoOrphanPerson() {
        val store = AiStore(tmp.resolve("data"))
        val person = store.createPerson() // unnamed
        store.replaceFaces(
            7L,
            listOf(FaceRecord(0, 7L, person, 0.2f, 0.2f, 0.3f, 0.4f, 0.95, false)),
            listOf(FloatArray(128) { 0.1f }),
        )
        assertEquals(1, store.persons().size)
        store.excludeAssetFromPerson(7L, person)
        // Unnamed empty group is gone from list and counts alike.
        assertTrue(store.persons().isEmpty())
        assertEquals(0, store.counts()["persons"])
        // Exclusion box is still recorded for pre-clustering matching.
        assertEquals(1, store.excludedBoxes(7L).size)
        store.close()
    }

    // ------------------------------------------------------------ UI pure logic

    private fun asset(id: Long, name: String, type: String = "image", rating: Int = 0) = Asset(
        id = id, rootId = 1L, relPath = name, absolutePath = "/tmp/$name",
        fileName = name, ext = name.substringAfterLast('.', ""), mediaType = type,
        sizeBytes = 100L, mtimeMs = 1000L, rating = rating,
    )

    @Test fun duplicateKeepersWithOverlappingGroups() {
        val a = asset(1, "a.jpg"); val b = asset(2, "b.jpg"); val c = asset(3, "c.jpg")
        val exact = DupGroup("sha256", "k1", listOf(a, b))
        val approx = DupGroup("phash", "k2", listOf(b, c))
        val groups = listOf(exact, approx)
        // Checking b alone is fine; then checking a would empty group 1.
        assertTrue(canCheckDuplicate(2, emptySet(), groups))
        assertFalse(canCheckDuplicate(1, setOf(2), groups))
        assertFalse(canCheckDuplicate(3, setOf(2), groups))
        // Enforce: all checked -> keepers restored in both groups.
        val enforced = enforceDuplicateKeepers(setOf(1, 2, 3), groups)
        assertTrue(groups.all { g -> g.assets.any { it.id !in enforced } }, enforced.toString())
    }

    @Test fun batchRenamePreviewMatchesExecutionOrder() {
        val ordered = listOf(asset(3, "c.jpg"), asset(1, "a.png"), asset(2, "b.jpg"))
        val names = batchRenameNames(ordered, "映屿-{n}-{name}")
        assertEquals(
            listOf("映屿-001-c.jpg", "映屿-002-a.png", "映屿-003-b.jpg"),
            names.map { it.second },
        )
        assertEquals(listOf(3L, 1L, 2L), names.map { it.first.id })
    }

    @Test fun chipAndQueryFiltersApplyToAiViews() {
        val list = listOf(
            asset(1, "cat.jpg", "image", rating = 5),
            asset(2, "dog.mp4", "video"),
            asset(3, "cat2.jpg", "image", rating = 2),
        )
        assertEquals(listOf(1L, 3L), applyChipFilter(list, "image").map { it.id })
        assertEquals(listOf(2L), applyChipFilter(list, "video").map { it.id })
        assertEquals(listOf(1L), applyChipFilter(list, "rating4").map { it.id })
        assertEquals(listOf(1L, 3L), applyQueryFilter(list, "CAT").map { it.id })
        assertEquals(3, applyQueryFilter(list, "").size)
    }

    // ------------------------------------------------------------ EXIF

    @Test fun exifOrientationApplyRotates() {
        val image = BufferedImage(4, 2, BufferedImage.TYPE_INT_RGB)
        image.setRGB(0, 0, 0xFF0000)
        // Orientation 6 = rotate 90 CW: dimensions swap.
        val rotated = ExifOrientation.apply(image, 6)
        assertEquals(2, rotated.width)
        assertEquals(4, rotated.height)
        // Orientation 3 = 180: dimensions keep.
        val flipped = ExifOrientation.apply(image, 3)
        assertEquals(4, flipped.width)
        assertEquals(2, flipped.height)
        // Non-JPEG file reads as orientation 1.
        val png = tmp.resolve("x.png")
        Files.write(png, byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47))
        assertEquals(1, ExifOrientation.read(png.toFile()))
    }

    @Test fun exifOrientationParsesJpegApp1() {
        // Minimal JPEG: SOI + APP1 Exif (little-endian TIFF, orientation=6) + EOI.
        val tiff = mutableListOf<Byte>()
        fun bytes(vararg values: Int) = values.forEach { tiff.add(it.toByte()) }
        bytes('I'.code, 'I'.code, 42, 0, 8, 0, 0, 0) // header, IFD0 at offset 8
        bytes(1, 0) // one entry
        bytes(0x12, 0x01, 3, 0, 1, 0, 0, 0, 6, 0, 0, 0) // tag 0x0112 SHORT 6
        bytes(0, 0, 0, 0) // next IFD
        val payload = "Exif\u0000\u0000".toByteArray(Charsets.US_ASCII) + tiff.bytesArray()
        val jpeg = mutableListOf<Byte>()
        jpeg.add(0xFF.toByte()); jpeg.add(0xD8.toByte())
        jpeg.add(0xFF.toByte()); jpeg.add(0xE1.toByte())
        val length = payload.size + 2
        jpeg.add((length shr 8).toByte()); jpeg.add(length.toByte())
        payload.forEach { jpeg.add(it) }
        jpeg.add(0xFF.toByte()); jpeg.add(0xD9.toByte())
        val file = tmp.resolve("photo.jpg")
        Files.write(file, jpeg.bytesArray())
        assertEquals(6, ExifOrientation.read(file.toFile()))
    }

    private fun MutableList<Byte>.bytesArray(): ByteArray {
        val out = ByteArray(size)
        forEachIndexed { i, b -> out[i] = b }
        return out
    }
}
