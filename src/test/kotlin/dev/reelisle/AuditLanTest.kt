package dev.reelisle

import dev.reelisle.data.createRepository
import dev.reelisle.lan.CastService
import dev.reelisle.lan.MigrationTicket
import dev.reelisle.lan.TlsCertStore
import dev.reelisle.lan.TranscodePreset
import dev.reelisle.lan.TranscodeService
import dev.reelisle.lan.UploadException
import dev.reelisle.lan.UploadService
import dev.reelisle.lan.migrationTicketRedeemable
import dev.reelisle.lan.reelisleModule
import dev.reelisle.model.Asset
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.server.testing.*
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.awt.Color
import java.awt.image.BufferedImage
import java.nio.file.Files
import java.nio.file.Path
import javax.imageio.ImageIO

/** Audit-fix regression tests for the LAN/PWA surface. */
class AuditLanTest {
    @TempDir lateinit var tmp: Path

    private fun writeJpeg(dir: Path, name: String): Path {
        Files.createDirectories(dir)
        val img = BufferedImage(48, 36, BufferedImage.TYPE_INT_RGB)
        val g = img.createGraphics(); g.color = Color.MAGENTA; g.fillRect(0, 0, 48, 36); g.dispose()
        val file = dir.resolve(name)
        ImageIO.write(img, "jpg", file.toFile())
        return file
    }

    // ---- #1 DLNA SSRF -------------------------------------------------------

    @Test fun dlnaUrlValidationRejectsSsrfTargets() {
        val ok = CastService::validateDlnaUrl
        // Legit renderer: http, RFC1918, same host or same /24 as SSDP source.
        assertTrue(ok("http://192.168.1.50:49152/desc.xml", "192.168.1.50"))
        assertTrue(ok("http://192.168.1.51:49152/desc.xml", "192.168.1.50"))
        assertTrue(ok("http://10.0.0.8/control", "10.0.0.9"))
        assertTrue(ok("http://172.16.3.4/control", null))
        // Everything else is refused before any fetch/POST happens.
        assertFalse(ok("https://192.168.1.50/desc.xml", "192.168.1.50"), "https not allowed")
        assertFalse(ok("http://127.0.0.1:47821/api/v1/assets", "192.168.1.50"), "loopback")
        assertFalse(ok("http://8.8.8.8/desc.xml", "192.168.1.50"), "public")
        assertFalse(ok("http://169.254.1.1/desc.xml", "169.254.1.2"), "link-local")
        assertFalse(ok("http://tv.local/desc.xml", "192.168.1.50"), "hostname / DNS")
        assertFalse(ok("http://user:pass@192.168.1.50/desc.xml", "192.168.1.50"), "userinfo")
        assertFalse(ok("http://192.168.2.50/desc.xml", "192.168.1.50"), "other subnet")
        assertFalse(ok("http://192.168.1.50:99999/desc.xml", "192.168.1.50"), "bad port")
        assertFalse(ok("http://192.168.001.50/desc.xml", "192.168.1.50"), "leading zero")
        assertFalse(ok("file:///etc/passwd", null))
        assertFalse(ok(null, null))
        assertFalse(ok("", null))
    }

    @Test fun dlnaDescriptionRejectsHostileControlUrlAndDtoHidesIt() {
        val cast = CastService()
        fun desc(urlBase: String, control: String) = """
            <root><URLBase>$urlBase</URLBase><device>
              <friendlyName>TV</friendlyName><UDN>uuid:abc-123</UDN>
              <serviceList><service>
                <serviceType>urn:schemas-upnp-org:service:AVTransport:1</serviceType>
                <controlURL>$control</controlURL>
              </service></serviceList>
            </device></root>
        """.trimIndent()
        val location = "http://192.168.1.50:49152/desc.xml"
        val good = cast.parseDescription(desc("http://192.168.1.50:49152/", "/avt"), location, "192.168.1.50")
        assertNotNull(good)
        assertEquals(16, good!!.id.length, "stable hashed device id")
        // Same UDN -> same id across rediscovery.
        val again = cast.parseDescription(desc("http://192.168.1.50:49152/", "/avt"), location, "192.168.1.50")
        assertEquals(good.id, again!!.id)
        // Hostile URLBase / absolute controlURL pointing at loopback or public.
        assertNull(cast.parseDescription(desc("http://127.0.0.1:47821/", "/api"), location, "192.168.1.50"))
        assertNull(cast.parseDescription(
            desc("http://192.168.1.50:49152/", "http://8.8.8.8/evil"), location, "192.168.1.50"))
        assertNull(cast.parseDescription(
            desc("http://192.168.1.50:49152/", "/avt"), "http://8.8.8.8/desc.xml", "192.168.1.50"))
        // The phone-facing DTO carries no control endpoint at all.
        val json = Json.encodeToString(
            dev.reelisle.lan.CastDeviceDto.serializer(),
            dev.reelisle.lan.CastDeviceDto(good.id, good.name, good.manufacturer, good.model),
        )
        assertFalse(json.contains("controlUrl"), json)
        assertFalse(json.contains("location"), json)
        assertFalse(json.contains("192.168"), json)
    }

    @Test fun dlnaResponseReadIsCapped() {
        val big = ByteArray(CastService.MAX_RESPONSE_BYTES + 1)
        assertNull(CastService.readLimited(big.inputStream(), CastService.MAX_RESPONSE_BYTES))
        val exact = ByteArray(CastService.MAX_RESPONSE_BYTES)
        assertEquals(
            CastService.MAX_RESPONSE_BYTES,
            CastService.readLimited(exact.inputStream(), CastService.MAX_RESPONSE_BYTES)!!.size,
        )
    }

    // ---- #3 canBrowse summary / events -------------------------------------

    @Test fun canBrowseOffSummaryLeaksNothingAndEventsForbidden() = runBlocking {
        val media = tmp.resolve("media-browse")
        writeJpeg(media, "a.jpg")
        val repo = createRepository(tmp.resolve("data-browse"))
        val root = repo.addRoot(media); repo.scanRoot(root.id)
        val asset = repo.assets().single()
        repo.setFavorite(listOf(asset.id), true)
        val paired = repo.pair(repo.createPairingCode(), "phone", null)!!
        repo.setDevicePermissions(paired.device.id, canBrowse = false, canDelete = false, canUpload = false)
        testApplication {
            application { reelisleModule(repo, TranscodeService(repo)) }
            fun HttpRequestBuilder.auth() { header(HttpHeaders.Authorization, "Bearer ${paired.token}") }
            val summary = client.get("/api/v1/library/summary") { auth() }
            assertEquals(HttpStatusCode.OK, summary.status)
            val body = summary.bodyAsText()
            assertTrue(body.contains("\"total\":0"), body)
            assertTrue(body.contains("\"favoriteCount\":0"), body)
            assertTrue(body.contains("\"recent\":[]"), body)
            assertFalse(body.contains("a.jpg"), body)
            // Events are cut off too, not just the asset list.
            assertEquals(HttpStatusCode.Forbidden, client.get("/api/v1/events") { auth() }.status)
            assertEquals(HttpStatusCode.Forbidden, client.get("/api/v1/assets") { auth() }.status)
            // Browse back on: counts return (favourite COUNT included).
            repo.setDevicePermissions(paired.device.id, canBrowse = true, canDelete = false, canUpload = false)
            val body2 = client.get("/api/v1/library/summary") { auth() }.bodyAsText()
            assertTrue(body2.contains("\"total\":1"), body2)
            assertTrue(body2.contains("\"favoriteCount\":1"), body2)
        }
        repo.close()
    }

    // ---- #4 trashed / missing are 404 everywhere ----------------------------

    @Test fun trashedAndMissingAssetsAre404OnEveryLanRoute() = runBlocking {
        val media = tmp.resolve("media-trash")
        writeJpeg(media, "keep.jpg")
        val goneFile = writeJpeg(media, "gone.jpg")
        val repo = createRepository(tmp.resolve("data-trash"))
        val root = repo.addRoot(media); repo.scanRoot(root.id)
        val keep = repo.assets().first { it.fileName == "keep.jpg" }
        val gone = repo.assets().first { it.fileName == "gone.jpg" }
        // Missing: file removed, rescan marks it missing.
        Files.delete(goneFile)
        repo.scanRoot(root.id)
        assertEquals("missing", repo.asset(gone.id)?.status)

        val transcode = TranscodeService(repo)
        // Pre-seed a transcoded cache for keep.jpg; trashing must purge it.
        Files.createDirectories(transcode.cacheDir)
        Files.write(transcode.cachedFile(keep.id), byteArrayOf(1, 2, 3))
        val paired = repo.pair(repo.createPairingCode(), "phone", null)!!
        repo.setDevicePermissions(paired.device.id, canBrowse = true, canDelete = true, canUpload = false)
        testApplication {
            application { reelisleModule(repo, transcode) }
            fun HttpRequestBuilder.auth() { header(HttpHeaders.Authorization, "Bearer ${paired.token}") }
            suspend fun assertGone(id: Long) {
                assertEquals(HttpStatusCode.NotFound, client.get("/api/v1/assets/$id") { auth() }.status, "detail")
                assertEquals(HttpStatusCode.NotFound, client.get("/api/v1/assets/$id/thumb") { auth() }.status, "thumb")
                assertEquals(HttpStatusCode.NotFound, client.get("/api/v1/assets/$id/preview") { auth() }.status, "preview")
                assertEquals(HttpStatusCode.NotFound, client.get("/api/v1/assets/$id/stream") { auth() }.status, "stream")
                assertEquals(HttpStatusCode.NotFound, client.put("/api/v1/assets/$id/tags") {
                    auth(); contentType(ContentType.Application.Json); setBody("""{"add":["x"]}""")
                }.status, "tags")
                assertEquals(HttpStatusCode.NotFound, client.put("/api/v1/assets/$id/favorite") {
                    auth(); contentType(ContentType.Application.Json); setBody("""{"favorite":true}""")
                }.status, "favorite")
                assertEquals(HttpStatusCode.NotFound, client.put("/api/v1/assets/$id/rating") {
                    auth(); contentType(ContentType.Application.Json); setBody("""{"rating":3}""")
                }.status, "rating")
                assertEquals(HttpStatusCode.NotFound, client.put("/api/v1/assets/$id/color") {
                    auth(); contentType(ContentType.Application.Json); setBody("""{"colorLabel":"red"}""")
                }.status, "color")
                assertEquals(HttpStatusCode.NotFound, client.post("/api/v1/assets/$id/transcode") {
                    auth(); contentType(ContentType.Application.Json); setBody("""{"preset":"balanced"}""")
                }.status, "transcode")
                assertEquals(HttpStatusCode.NotFound, client.post("/api/v1/cast/link") {
                    auth(); contentType(ContentType.Application.Json); setBody("""{"assetId":$id}""")
                }.status, "cast link")
                assertEquals(HttpStatusCode.NotFound, client.post("/api/v1/cast/play") {
                    auth(); contentType(ContentType.Application.Json)
                    setBody("""{"deviceId":"nope","assetId":$id}""")
                }.status, "cast play")
            }
            assertGone(gone.id)
            // Trash keep.jpg through the API, then every route 404s and the
            // transcode cache is purged.
            assertEquals(HttpStatusCode.OK, client.delete("/api/v1/assets/${keep.id}") { auth() }.status)
            assertGone(keep.id)
            assertFalse(Files.exists(transcode.cachedFile(keep.id)), "transcode cache purged")
        }
        repo.close()
    }

    // ---- #13 migration tickets ----------------------------------------------

    @Test fun migrationTicketRulesHttpsAndSourceBinding() {
        val now = 1_000_000L
        val ticket = MigrationTicket(deviceId = 7, expiresAtMs = now + 60_000, sourceIp = "192.168.1.20")
        assertTrue(migrationTicketRedeemable(ticket, "192.168.1.20", secureRequest = true, nowMs = now))
        assertFalse(
            migrationTicketRedeemable(ticket, "192.168.1.20", secureRequest = false, nowMs = now),
            "plain HTTP on LAN must not redeem",
        )
        assertFalse(
            migrationTicketRedeemable(ticket, "192.168.1.21", secureRequest = true, nowMs = now),
            "different source IP",
        )
        assertFalse(
            migrationTicketRedeemable(ticket, "192.168.1.20", secureRequest = true, nowMs = now + 61_000),
            "expired",
        )
        assertFalse(migrationTicketRedeemable(null, "192.168.1.20", secureRequest = true, nowMs = now))
        // Loopback never leaves the machine: HTTP there is a secure context.
        val local = MigrationTicket(7, now + 60_000, "127.0.0.1")
        assertTrue(migrationTicketRedeemable(local, "127.0.0.1", secureRequest = false, nowMs = now))
    }

    @Test fun newMigrationTicketInvalidatesOld() = runBlocking {
        val repo = createRepository(tmp.resolve("data-ticket"))
        val paired = repo.pair(repo.createPairingCode(), "phone", null)!!
        testApplication {
            application { reelisleModule(repo, TranscodeService(repo)) }
            fun HttpRequestBuilder.auth() { header(HttpHeaders.Authorization, "Bearer ${paired.token}") }
            suspend fun newTicket(): String {
                val resp = client.post("/api/v1/migration-ticket") { auth() }
                assertEquals(HttpStatusCode.OK, resp.status)
                return Regex(""""ticket"\s*:\s*"([^"]+)"""").find(resp.bodyAsText())!!.groupValues[1]
            }
            val first = newTicket()
            val second = newTicket()
            val redeemOld = client.post("/api/v1/pair") {
                contentType(ContentType.Application.Json); setBody("""{"ticket":"$first"}""")
            }
            assertEquals(HttpStatusCode.Unauthorized, redeemOld.status, "old ticket invalidated")
            val redeemNew = client.post("/api/v1/pair") {
                contentType(ContentType.Application.Json); setBody("""{"ticket":"$second"}""")
            }
            assertEquals(HttpStatusCode.OK, redeemNew.status)
        }
        repo.close()
    }

    // ---- #2/#8/#24 uploads: limits, hashes, abort ----------------------------

    @Test fun uploadHashVerificationAndAbortOwnership() {
        val dir = tmp.resolve("uploads-hash")
        val uploads = UploadService(dir, chunkSize = 64)
        val jpg = writeJpeg(tmp.resolve("media-hash"), "x.jpg")
        val bytes = Files.readAllBytes(jpg)
        val goodHash = UploadService.sha256Hex(bytes)
        val inbox = tmp.resolve("inbox-hash")

        // Wrong whole-file hash: complete refuses and discards the session.
        val bad = uploads.create(1, "x.jpg", bytes.size.toLong(), "0".repeat(64))
        var offset = 0; var index = 0
        while (offset < bytes.size) {
            val slice = bytes.copyOfRange(offset, minOf(bytes.size, offset + 64))
            uploads.putChunk(bad.uploadId, 1, index++, slice)
            offset += 64
        }
        assertThrows(UploadException::class.java) { uploads.complete(bad.uploadId, 1, inbox) }
        assertNull(uploads.session(bad.uploadId, 1), "hash mismatch discards session")
        assertFalse(Files.exists(inbox.resolve("x.jpg")))

        // Chunk hash mismatch is rejected at putChunk time.
        val session = uploads.create(1, "x.jpg", bytes.size.toLong(), goodHash)
        assertThrows(UploadException::class.java) {
            uploads.putChunk(session.uploadId, 1, 0, bytes.copyOfRange(0, 64), "0".repeat(64))
        }
        // Abort: other device cannot, malformed id cannot, owner can.
        assertFalse(uploads.abort(session.uploadId, 2))
        assertNotNull(uploads.session(session.uploadId, 1))
        assertFalse(uploads.abort("../../etc", 1))
        assertFalse(uploads.abort("not-a-uuid", 1))
        assertTrue(uploads.abort(session.uploadId, 1))
        assertNull(uploads.session(session.uploadId, 1))

        // Correct hash completes.
        val okSession = uploads.create(1, "x.jpg", bytes.size.toLong(), goodHash)
        offset = 0; index = 0
        while (offset < bytes.size) {
            val slice = bytes.copyOfRange(offset, minOf(bytes.size, offset + 64))
            uploads.putChunk(
                okSession.uploadId, 1, index++, slice, UploadService.sha256Hex(slice),
            )
            offset += 64
        }
        val result = uploads.complete(okSession.uploadId, 1, inbox)
        assertEquals("x.jpg", result.fileName)
        assertTrue(Files.isRegularFile(inbox.resolve("x.jpg")))
    }

    @Test fun uploadSessionExpiryAndPerDeviceQuota() {
        val expiring = UploadService(tmp.resolve("uploads-exp"), chunkSize = 64, sessionTtlMs = 1)
        val session = expiring.create(1, "a.jpg", 100)
        Thread.sleep(10)
        assertNull(expiring.session(session.uploadId, 1), "expired on access")
        assertThrows(UploadException::class.java) {
            expiring.putChunk(session.uploadId, 1, 0, ByteArray(64))
        }
        val quota = UploadService(
            tmp.resolve("uploads-quota"), chunkSize = 64, maxSessionsPerDevice = 1,
        )
        quota.create(1, "a.jpg", 100)
        assertThrows(UploadException::class.java) { quota.create(1, "b.jpg", 100) }
        quota.create(2, "b.jpg", 100) // other device unaffected
    }

    @Test fun uploadAbortApiValidationAndBodyLimits() = runBlocking {
        val repo = createRepository(tmp.resolve("data-limits"))
        val uploads = UploadService(repo.dataDir, chunkSize = 64)
        val paired = repo.pair(repo.createPairingCode(), "phone", null)!!
        val other = repo.pair(repo.createPairingCode(), "other", null)!!
        repo.setDevicePermissions(paired.device.id, canBrowse = true, canDelete = false, canUpload = true)
        repo.setDevicePermissions(other.device.id, canBrowse = true, canDelete = false, canUpload = true)
        testApplication {
            application { reelisleModule(repo, TranscodeService(repo), uploads = uploads) }
            fun HttpRequestBuilder.auth() { header(HttpHeaders.Authorization, "Bearer ${paired.token}") }
            fun HttpRequestBuilder.authOther() { header(HttpHeaders.Authorization, "Bearer ${other.token}") }

            // Oversize JSON body -> 413 before parsing.
            val huge = client.post("/api/v1/pair") {
                contentType(ContentType.Application.Json)
                setBody("""{"code":"${"x".repeat(70_000)}"}""")
            }
            assertEquals(HttpStatusCode.PayloadTooLarge, huge.status)

            val created = client.post("/api/v1/uploads") {
                auth(); contentType(ContentType.Application.Json)
                setBody("""{"fileName":"a.jpg","sizeBytes":128}""")
            }
            assertEquals(HttpStatusCode.Created, created.status)
            val uploadId = Regex(""""uploadId"\s*:\s*"([^"]+)"""")
                .find(created.bodyAsText())!!.groupValues[1]

            // Oversize chunk (declared length) -> 413, never buffered whole.
            val bigChunk = client.put("/api/v1/uploads/$uploadId/chunks/0") {
                auth(); contentType(ContentType.Application.OctetStream)
                setBody(ByteArray(65))
            }
            assertEquals(HttpStatusCode.PayloadTooLarge, bigChunk.status)

            // Abort validation: malformed id 400, other device 404, owner 200.
            assertEquals(HttpStatusCode.BadRequest,
                client.delete("/api/v1/uploads/not-a-uuid") { auth() }.status)
            assertEquals(HttpStatusCode.NotFound,
                client.delete("/api/v1/uploads/$uploadId") { authOther() }.status)
            assertEquals(HttpStatusCode.OK,
                client.get("/api/v1/uploads/$uploadId") { auth() }.status)
            assertEquals(HttpStatusCode.OK,
                client.delete("/api/v1/uploads/$uploadId") { auth() }.status)
            assertEquals(HttpStatusCode.NotFound,
                client.get("/api/v1/uploads/$uploadId") { auth() }.status)
        }
        repo.close()
    }

    @Test fun reserveTargetNeverCollides() {
        val dir = tmp.resolve("reserve"); Files.createDirectories(dir)
        Files.write(dir.resolve("a.jpg"), byteArrayOf(9))
        val first = UploadService.reserveTarget(dir, "a.jpg")
        val second = UploadService.reserveTarget(dir, "a.jpg")
        assertEquals("a (1).jpg", first.fileName.toString())
        assertEquals("a (2).jpg", second.fileName.toString())
        assertEquals(9, Files.readAllBytes(dir.resolve("a.jpg"))[0].toInt(), "original untouched")
    }

    // ---- #9 sniff tightening --------------------------------------------------

    @Test fun sniffRejectsUnknownAndSpoofedFormats() {
        val dir = tmp.resolve("sniff"); Files.createDirectories(dir)
        fun file(name: String, bytes: ByteArray): Path =
            dir.resolve(name).also { Files.write(it, bytes) }
        val text = "hello, definitely not media........".toByteArray()
        assertFalse(UploadService.sniffMatches("a.mp4", file("a.mp4", text)))
        assertFalse(UploadService.sniffMatches("a.raw", file("a.raw", text)), "no pass-through")
        assertFalse(UploadService.sniffMatches("a.xyz", file("a.xyz", text)))
        assertFalse(UploadService.sniffMatches("a.jpg", file("a.jpg", text)))
        // ftyp with an unknown brand is not an mp4. Both samples are complete
        // 24-byte ftyp boxes (size + type + major brand + minor version + two
        // compatible brands) so only the brand differs; a declared box size
        // larger than the file itself is a truncated/spoofed header.
        val badBrand = byteArrayOf(0, 0, 0, 24) + "ftyp".toByteArray() +
            "zzzz".toByteArray() + ByteArray(4) +
            "zzzz".toByteArray() + "zzzz".toByteArray()
        assertFalse(UploadService.sniffMatches("b.mp4", file("b.mp4", badBrand)))
        val goodMp4 = byteArrayOf(0, 0, 0, 24) + "ftyp".toByteArray() +
            "isom".toByteArray() + ByteArray(4) +
            "isom".toByteArray() + "iso2".toByteArray()
        assertTrue(UploadService.sniffMatches("c.mp4", file("c.mp4", goodMp4)))
        // PNG signature without IHDR fails.
        val badPng = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A) +
            ByteArray(16)
        assertFalse(UploadService.sniffMatches("d.png", file("d.png", badPng)))
    }

    // ---- #11/#15 transcode ownership, fingerprint, cache eviction ------------

    @Test fun transcodeOwnershipFingerprintAndCacheEviction() {
        val media = tmp.resolve("media-tc"); Files.createDirectories(media)
        val video = media.resolve("clip.mkv"); Files.write(video, ByteArray(1024))
        fun asset(size: Long = 1024, mtime: Long = 42) = Asset(
            id = 5, rootId = 1, relPath = "clip.mkv", absolutePath = video.toString(),
            fileName = "clip.mkv", ext = "mkv", mediaType = "video",
            sizeBytes = size, mtimeMs = mtime, durationMs = 1000,
        )
        val service = TranscodeService(tmp.resolve("data-tc"), maxCacheBytes = 100)
        try {
            Files.createDirectories(service.cacheDir)
            Files.write(service.cachedFile(5), ByteArray(60))
            // Legacy cache without fingerprint sidecar: stale for this asset.
            assertFalse(service.isCached(asset()))
            Files.writeString(
                service.cacheDir.resolve("5.mp4.meta"), "1024:42",
            )
            assertTrue(service.isCached(asset()))
            assertFalse(service.isCached(asset(size = 2048)), "source changed -> stale")
            assertFalse(service.isCached(asset(mtime = 43)), "source touched -> stale")

            val job = service.start(asset(), TranscodePreset.BALANCED, deviceId = 11)
            assertEquals("done", job.status)
            assertEquals(1, service.jobsForDevice(11).size)
            assertTrue(service.jobsForDevice(12).isEmpty(), "other device sees nothing")
            assertNull(service.jobForDevice(job.jobId, 12))
            assertNull(service.controlForDevice(job.jobId, "cancel", 12))

            // Cache eviction: oldest first, kept file survives, cap honoured.
            val old = service.cacheDir.resolve("9.mp4")
            Files.write(old, ByteArray(80))
            Files.setLastModifiedTime(old, java.nio.file.attribute.FileTime.fromMillis(1_000))
            service.evictCacheIfNeeded(keep = service.cachedFile(5))
            assertFalse(Files.exists(old), "oldest evicted over capacity")
            assertTrue(Files.exists(service.cachedFile(5)))

            // Purge removes cache + sidecar + jobs for the asset.
            service.purgeAsset(5)
            assertFalse(Files.exists(service.cachedFile(5)))
            assertTrue(service.jobsForDevice(11).isEmpty())
        } finally {
            service.close()
        }
    }

    // ---- #19 certificate SAN scope ---------------------------------------------

    @Test fun certificateSanOnlyBoundIpsPlusLoopback() {
        val dataDir = tmp.resolve("data-cert")
        val material = TlsCertStore.loadOrCreate(dataDir, boundIps = listOf("192.168.9.9"))
        assertEquals(setOf("192.168.9.9", "127.0.0.1"), material.info.sanIps.toSet())
        assertEquals(listOf("localhost"), material.info.sanDns)
        // Same bound set: same certificate (no churn from unrelated interfaces).
        val again = TlsCertStore.loadOrCreate(dataDir, boundIps = listOf("192.168.9.9"))
        assertEquals(material.info.fingerprintSha256, again.info.fingerprintSha256)
        // A newly bound address missing from SANs regenerates.
        val moved = TlsCertStore.loadOrCreate(dataDir, boundIps = listOf("192.168.9.10"))
        assertNotEquals(material.info.fingerprintSha256, moved.info.fingerprintSha256)
        assertTrue("192.168.9.10" in moved.info.sanIps)
    }

    // ---- #9/#23/#26 media headers, placeholder, ETag/Range ---------------------

    @Test fun mediaHeadersPlaceholderNoStoreAndEtagRange() = runBlocking {
        val media = tmp.resolve("media-headers")
        writeJpeg(media, "pic.jpg")
        // Fake mkv: preview generation fails -> placeholder, must be no-store.
        Files.write(media.resolve("clip.mkv"),
            byteArrayOf(0x1A, 0x45, 0xDF.toByte(), 0xA3.toByte()) + "matroska".toByteArray() +
                ByteArray(64))
        val repo = createRepository(tmp.resolve("data-headers"))
        val root = repo.addRoot(media); repo.scanRoot(root.id)
        val pic = repo.assets().first { it.fileName == "pic.jpg" }
        val clip = repo.assets().first { it.fileName == "clip.mkv" }
        val paired = repo.pair(repo.createPairingCode(), "phone", null)!!
        testApplication {
            application { reelisleModule(repo, TranscodeService(repo)) }
            fun HttpRequestBuilder.auth() { header(HttpHeaders.Authorization, "Bearer ${paired.token}") }

            val stream = client.get("/api/v1/assets/${pic.id}/stream") { auth() }
            assertEquals(HttpStatusCode.OK, stream.status)
            assertEquals("nosniff", stream.headers["X-Content-Type-Options"])
            assertEquals("sandbox", stream.headers["Content-Security-Policy"])
            val etag = stream.headers[HttpHeaders.ETag]
            assertNotNull(etag)
            val fullSize = stream.readRawBytes().size

            val notModified = client.get("/api/v1/assets/${pic.id}/stream") {
                auth(); header(HttpHeaders.IfNoneMatch, etag!!)
            }
            assertEquals(HttpStatusCode.NotModified, notModified.status)

            val ranged = client.get("/api/v1/assets/${pic.id}/stream") {
                auth(); header(HttpHeaders.Range, "bytes=0-9")
                header(HttpHeaders.IfRange, etag!!)
            }
            assertEquals(HttpStatusCode.PartialContent, ranged.status)
            assertEquals(10, ranged.readRawBytes().size)

            // Stale If-Range: whole file, not a range of a different version.
            val stale = client.get("/api/v1/assets/${pic.id}/stream") {
                auth(); header(HttpHeaders.Range, "bytes=0-9")
                header(HttpHeaders.IfRange, "\"stale\"")
            }
            assertEquals(HttpStatusCode.OK, stale.status)
            assertEquals(fullSize, stale.readRawBytes().size)

            val placeholder = client.get("/api/v1/assets/${clip.id}/preview") { auth() }
            if (placeholder.headers[HttpHeaders.ContentType]?.contains("svg") == true) {
                assertEquals("no-store", placeholder.headers[HttpHeaders.CacheControl])
                assertEquals("nosniff", placeholder.headers["X-Content-Type-Options"])
            }
        }
        repo.close()
    }
}
