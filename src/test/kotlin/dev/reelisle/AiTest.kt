package dev.reelisle

import dev.reelisle.ai.AiCategories
import dev.reelisle.ai.AiStore
import dev.reelisle.ai.BertTokenizer
import dev.reelisle.ai.SuggestionGate
import dev.reelisle.ai.averageNormalizedEmbeddings
import dev.reelisle.ai.FaceRecord
import dev.reelisle.ai.ModelFile
import dev.reelisle.ai.ModelManager
import dev.reelisle.ai.ModelPack
import dev.reelisle.ai.SensitiveMask
import dev.reelisle.ai.Suggestion
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicInteger

class AiTest {
    @TempDir lateinit var tmp: Path

    @Test fun ocrMaskingHidesCardIdAndMobile() {
        assertEquals(
            "银行卡号 **** **** **** 0123",
            SensitiveMask.mask("银行卡号 6222021234567890123"),
        )
        assertEquals(
            "身份证号 **** **** **** 1234",
            SensitiveMask.mask("身份证号 110101199003071234"),
        )
        // OCR misreading a digit as '/' must not leak the tail.
        val masked = SensitiveMask.mask("银行-卡号622202123456/890123")
        assertFalse(masked.contains("890123"), masked)
        assertFalse(masked.contains("622202"), masked)
        assertEquals("电话 138****8000", SensitiveMask.mask("电话 13800138000"))
        // Amounts and dates stay readable.
        assertEquals("预算总额 128000 元", SensitiveMask.mask("预算总额 128000 元"))
        assertEquals("日期 2026-12-12", SensitiveMask.mask("日期 2026-12-12"))
    }

    @Test fun bertTokenizerSplitsCjkAndWordPiece() {
        val vocab = tmp.resolve("vocab.txt")
        Files.write(
            vocab,
            listOf("[PAD]", "[UNK]", "[CLS]", "[SEP]", "风", "景", "照", "片", "hello", "##world", "a"),
        )
        val tokenizer = BertTokenizer(vocab)
        // [CLS] 风 景 照 片 [SEP]
        assertArrayEquals(longArrayOf(2, 4, 5, 6, 7, 3), tokenizer.encode("风景照片"))
        // [CLS] hello ##world [SEP]
        assertArrayEquals(longArrayOf(2, 8, 9, 3), tokenizer.encode("HelloWorld"))
        // Unknown character falls back to [UNK].
        assertArrayEquals(longArrayOf(2, 1, 3), tokenizer.encode("龘"))
    }

    @Test fun rejectedSuggestionSurvivesReindex() {
        val store = AiStore(tmp.resolve("data"))
        val now = System.currentTimeMillis()
        store.saveSuggestions(
            1L,
            listOf(
                Suggestion(1L, "风景", 0.6, 0.42, "pending", "test", now),
                Suggestion(1L, "交通", 0.1, 0.36, "pending", "test", now),
            ),
        )
        store.setSuggestionStatus(1L, "风景", "rejected")
        // Re-index with the same categories: rejection must persist.
        store.saveSuggestions(
            1L,
            listOf(Suggestion(1L, "风景", 0.65, 0.43, "pending", "test", now + 1)),
        )
        val after = store.suggestionsForAsset(1L)
        assertEquals("rejected", after.first { it.category == "风景" }.status)
        // Stale pending category dropped.
        assertTrue(after.none { it.category == "交通" })
        assertTrue(store.pendingSuggestions().isEmpty())
        store.close()
    }

    @Test fun suggestionGateBlocksUniformLowScores() {
        // Unrelated image: every category sits in the unrelated band, so
        // the softmax is uniform (0.10 each) — above the old 0.08 filter,
        // which used to force three suggestions anyway.
        val uniform = AiCategories.labels.map { Triple(it, 0.10, 0.30) }
        assertTrue(SuggestionGate.select(uniform).isEmpty())
        // Even a clear relative winner below the absolute floor suggests
        // nothing.
        val winnerBelowFloor = listOf(Triple("风景", 0.90, 0.33)) +
            AiCategories.labels.drop(1).map { Triple(it, 0.01, 0.29) }
        assertTrue(SuggestionGate.select(winnerBelowFloor).isEmpty())
        // Noise/solid-colour shape measured on the real model: every
        // category clears the floor (0.37–0.39) but none stands out
        // (top z < 1.7), so still no suggestion.
        val noiseSims = listOf(0.394, 0.391, 0.388, 0.385, 0.382, 0.379, 0.376, 0.373, 0.370, 0.367)
        val noiseConfs = listOf(0.18, 0.15, 0.13, 0.11, 0.10, 0.09, 0.08, 0.07, 0.05, 0.04)
        val noise = AiCategories.labels.indices.map {
            Triple(AiCategories.labels[it], noiseConfs[it], noiseSims[it])
        }
        assertTrue(SuggestionGate.select(noise).isEmpty())
    }

    @Test fun suggestionGateKeepsOnlyCategoriesAboveFloor() {
        // Realistic 10-category shape: two categories above the floor
        // with a clear standout, the rest in the unrelated band.
        val scored = listOf(
            Triple("风景", 0.62, 0.42),
            Triple("植物", 0.20, 0.36),
        ) + AiCategories.labels.drop(2).map { Triple(it, 0.0225, 0.30) }
        assertEquals(
            listOf("风景", "植物"),
            SuggestionGate.select(scored).map { it.first },
        )
        // Above the floor but negligible relative confidence: trimmed.
        val dominated = listOf(
            Triple("风景", 0.95, 0.43),
            Triple("植物", 0.05, 0.36),
        )
        assertEquals(listOf("风景"), SuggestionGate.select(dominated).map { it.first })
        // At most three suggestions.
        val many = listOf(
            Triple("风景", 0.40, 0.48),
            Triple("植物", 0.20, 0.44),
            Triple("夜景", 0.15, 0.43),
        ) + AiCategories.labels.drop(3).map { Triple(it, 0.036, 0.30) }
        assertEquals(3, SuggestionGate.select(many).size)
    }

    @Test fun suggestionGateBoundarySimilarityPasses() {
        val atFloor = listOf(Triple("风景", 0.50, SuggestionGate.SIMILARITY_FLOOR))
        assertEquals(1, SuggestionGate.select(atFloor).size)
        val justBelow = listOf(Triple("风景", 0.50, SuggestionGate.SIMILARITY_FLOOR - 0.0001))
        assertTrue(SuggestionGate.select(justBelow).isEmpty())
    }

    @Test fun categoryPromptsKeepLabelsAndUseTwoSentences() {
        // Names/order unchanged: existing counts and accepted tags keep
        // their meaning; only the prompt sentences changed.
        assertEquals(
            listOf("风景", "人物", "食物", "建筑", "动物", "文档", "截图", "交通", "植物", "夜景"),
            AiCategories.labels,
        )
        for ((label, sentences) in AiCategories.prompts) {
            assertEquals(2, sentences.size, label)
            assertTrue(sentences.all { it.isNotBlank() }, label)
            assertEquals(sentences.size, sentences.toSet().size, label)
        }
    }

    @Test fun promptEmbeddingsAverageAndRenormalize() {
        val avg = averageNormalizedEmbeddings(
            listOf(floatArrayOf(1f, 0f), floatArrayOf(0f, 1f)),
        )
        assertEquals(0.7071f, avg[0], 0.0001f)
        assertEquals(0.7071f, avg[1], 0.0001f)
        val single = averageNormalizedEmbeddings(listOf(floatArrayOf(3f, 4f)))
        assertEquals(0.6f, single[0], 0.0001f)
        assertEquals(0.8f, single[1], 0.0001f)
    }

    @Test fun legacyLowSimilarityPendingHiddenButDecisionsKept() {
        val store = AiStore(tmp.resolve("data"))
        val now = System.currentTimeMillis()
        // Rows as the pre-floor build stored them: pending below the
        // floor, pending above it, plus user decisions below the floor.
        store.saveSuggestions(
            1L,
            listOf(
                Suggestion(1L, "风景", 0.10, 0.30, "pending", "test", now),
                Suggestion(1L, "植物", 0.40, 0.40, "pending", "test", now),
                Suggestion(1L, "夜景", 0.10, 0.31, "pending", "test", now),
                Suggestion(1L, "建筑", 0.10, 0.30, "pending", "test", now),
            ),
        )
        store.setSuggestionStatus(1L, "夜景", "accepted")
        store.setSuggestionStatus(1L, "建筑", "rejected")
        // Pending surfaces hide the legacy forced guess only.
        assertEquals(listOf("植物"), store.pendingSuggestions().map { it.category })
        assertEquals(listOf("植物"), store.allPendingSuggestions().map { it.category })
        assertEquals(mapOf("植物" to 1), store.pendingCountByCategory())
        // Detail view: accepted/rejected kept, low pending hidden.
        assertEquals(
            setOf("植物", "夜景", "建筑"),
            store.suggestionsForAsset(1L).map { it.category }.toSet(),
        )
        // Category browsing: accepted counts, low pending does not.
        assertEquals(listOf(1L), store.assetIdsForCategory("夜景"))
        assertTrue(store.assetIdsForCategory("风景").isEmpty())
        store.close()
    }

    @Test fun removedFaceIsNotReAddedOnRedetection() {
        val store = AiStore(tmp.resolve("data"))
        val personId = store.createPerson("小明")
        val face = FaceRecord(0, 7L, personId, 0.2f, 0.2f, 0.3f, 0.4f, 0.95, false)
        store.replaceFaces(7L, listOf(face), listOf(FloatArray(128) { 0.1f }))
        assertEquals(listOf(7L), store.assetIdsForPerson(personId))
        store.excludeAssetFromPerson(7L, personId)
        assertTrue(store.assetIdsForPerson(personId).isEmpty())
        // Re-detection finds the same face again: exclusion suppresses it.
        store.replaceFaces(7L, listOf(face), listOf(FloatArray(128) { 0.1f }))
        assertTrue(store.facesForAsset(7L).isEmpty())
        assertTrue(store.assetIdsForPerson(personId).isEmpty())
        store.close()
    }

    @Test fun personMergeSplitRename() {
        val store = AiStore(tmp.resolve("data"))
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
        store.renamePerson(a, "小红")
        store.mergePersons(a, b)
        val people = store.persons()
        assertEquals(1, people.size)
        assertEquals("小红", people[0].name)
        assertEquals(2, people[0].assetCount)
        val faceId = store.facesForPerson(a).first().id
        val newId = store.splitFaces(listOf(faceId))
        assertTrue(newId > 0)
        assertEquals(2, store.persons().size)
        store.close()
    }

    @Test fun queueIsIncrementalAndResumable() {
        val store = AiStore(tmp.resolve("data"))
        val assets = listOf(Triple(1L, 1000L, 500L), Triple(2L, 1000L, 600L))
        assertEquals(4, store.enqueueChanged(assets, listOf("clip", "face")))
        // Same versions again: nothing new queued.
        assertEquals(0, store.enqueueChanged(assets, listOf("clip", "face")))
        val job = store.nextJob()!!
        store.finishJob(job, 1000L, 500L, null)
        // Finished at same version: not re-queued; changed file: re-queued.
        assertEquals(0, store.enqueueChanged(listOf(Triple(job.assetId, 1000L, 500L)), listOf(job.kind)))
        assertEquals(1, store.enqueueChanged(listOf(Triple(job.assetId, 2000L, 500L)), listOf(job.kind)))
        val stats = store.queueStats()
        assertEquals(4, stats.total)
        store.close()
        // Reopening resets running jobs to queued (crash resume).
        val store2 = AiStore(tmp.resolve("data"))
        assertEquals(0, store2.queueStats().running)
        store2.close()
    }

    @Test fun modelDownloadResumesAndRotatesSources() {
        val payload = ByteArray(300_000) { (it % 251).toByte() }
        val sha = MessageDigest.getInstance("SHA-256").digest(payload)
            .joinToString("") { "%02x".format(it) }
        val rangeRequests = AtomicInteger(0)
        val sourcesTried = mutableListOf<String>()
        // Fake transport: first source 404s, second truncates the first
        // body, then honours Range so the client must resume.
        val fetcher = dev.reelisle.ai.ModelFetcher { url, rangeStart ->
            sourcesTried.add(url)
            when {
                url.contains("bad") -> dev.reelisle.ai.FetchResponse(
                    404, java.io.ByteArrayInputStream(ByteArray(0)),
                )
                rangeStart > 0 -> {
                    rangeRequests.incrementAndGet()
                    dev.reelisle.ai.FetchResponse(
                        206,
                        java.io.ByteArrayInputStream(
                            payload.copyOfRange(rangeStart.toInt(), payload.size),
                        ),
                    )
                }
                else -> dev.reelisle.ai.FetchResponse(
                    200, java.io.ByteArrayInputStream(payload.copyOfRange(0, 100_000)),
                )
            }
        }
        val file = ModelFile(
            "test.onnx", payload.size.toLong(), sha,
            listOf("https://example.com/bad", "https://example.com/model"),
        )
        val pack = ModelPack("test", "测试", "测试", "test", "MIT", "https://example.com", listOf(file))
        val manager = ModelManager(tmp.resolve("data"), fetcher)
        manager.download(pack)
        assertTrue(manager.isInstalled(pack))
        assertArrayEquals(payload, Files.readAllBytes(manager.filePath(file)))
        assertTrue(rangeRequests.get() >= 1, "expected a Range resume request")
        assertTrue(sourcesTried.first().contains("bad"), "mirror/first source tried first")
        manager.deletePack(pack)
        assertFalse(manager.isInstalled(pack))
    }
}
