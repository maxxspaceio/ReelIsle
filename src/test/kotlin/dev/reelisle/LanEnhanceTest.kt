package dev.reelisle

import dev.reelisle.data.createRepository
import dev.reelisle.lan.TlsCertStore
import dev.reelisle.lan.TranscodeService
import dev.reelisle.lan.UploadService
import dev.reelisle.lan.TranscodePreset
import dev.reelisle.model.Asset
import dev.reelisle.lan.CastService
import dev.reelisle.lan.LanRuntimeInfo
import dev.reelisle.lan.reelisleModule
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.server.testing.*
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.security.cert.X509Certificate
import java.awt.Color
import java.awt.image.BufferedImage
import javax.imageio.ImageIO

class LanEnhanceTest {
    @TempDir lateinit var tmp: Path

    @Test fun selfSignedCertHasSanFingerprintAndPersists() {
        val dataDir = tmp.resolve("data")
        val material = TlsCertStore.loadOrCreate(dataDir)
        val cert = material.certificate
        assertEquals("SHA256withRSA", cert.sigAlgName)
        assertTrue(cert.basicConstraints >= 0, "CA:TRUE expected for root trust install")
        val sans = cert.subjectAlternativeNames.map { it[1].toString() }
        assertTrue("localhost" in sans, "SAN must contain localhost: $sans")
        assertTrue("127.0.0.1" in sans, "SAN must contain 127.0.0.1: $sans")
        assertTrue(material.info.fingerprintSha256.matches(Regex("([0-9A-F]{2}:){31}[0-9A-F]{2}")))
        val days = (cert.notAfter.time - cert.notBefore.time) / (24 * 3600 * 1000)
        assertTrue(days in 1..825, "Apple requires <=825 days, was $days")
        // Persisted + reload gives the same certificate; key stays in data dir.
        assertTrue(Files.isRegularFile(dataDir.resolve("tls/cert.der")))
        assertTrue(Files.isRegularFile(dataDir.resolve("tls/key.pkcs8")))
        val reloaded = TlsCertStore.loadOrCreate(dataDir)
        assertEquals(material.info.fingerprintSha256, reloaded.info.fingerprintSha256)
        // Forced regeneration mints a new fingerprint.
        val fresh = TlsCertStore.loadOrCreate(dataDir, forceRegenerate = true)
        assertNotEquals(material.info.fingerprintSha256, fresh.info.fingerprintSha256)
        // iOS profile carries the cert and the full-trust reminder.
        val profile = String(TlsCertStore.mobileConfig(fresh), Charsets.UTF_8)
        assertTrue(profile.contains("com.apple.security.root"))
        assertTrue(profile.contains("证书信任设置"))
        // KeyStore for the TLS connector loads.
        val pw = "test-password".toCharArray()
        val ks = fresh.keyStore(pw)
        assertTrue(ks.containsAlias("reelisle-lan"))
        assertTrue(ks.getCertificate("reelisle-lan") is X509Certificate)
    }

    @Test fun serverInfoMigrationTicketAndCertDownload() = runBlocking {
        val repo = createRepository(tmp.resolve("data2"))
        val runtime = LanRuntimeInfo().apply {
            httpPort = 47821; httpsPort = 47822; lanAddress = "192.168.1.10"
            cert = TlsCertStore.loadOrCreate(repo.dataDir)
        }
        val code = repo.createPairingCode()
        testApplication {
            application { reelisleModule(repo, TranscodeService(repo), runtime) }
            // server-info is public but only carries URLs + fingerprint
            val info = client.get("/api/v1/server-info")
            assertEquals(HttpStatusCode.OK, info.status)
            assertTrue(info.bodyAsText().contains("https://192.168.1.10:47822"))
            // cert downloads (public cert only)
            val cer = client.get("/reelisle-ca.cer")
            assertEquals(HttpStatusCode.OK, cer.status)
            assertTrue(cer.readRawBytes().isNotEmpty())
            val profile = client.get("/reelisle-ca.mobileconfig")
            assertEquals(HttpStatusCode.OK, profile.status)
            assertTrue(profile.bodyAsText().contains("com.apple.security.root"))

            // pair over "HTTP", then migrate: same device, rotated token
            val pairResp = client.post("/api/v1/pair") {
                contentType(ContentType.Application.Json)
                setBody("""{"code":"$code","deviceName":"phone"}""")
            }
            assertEquals(HttpStatusCode.OK, pairResp.status)
            val token1 = Regex(""""token"\s*:\s*"([^"]+)"""").find(pairResp.bodyAsText())!!.groupValues[1]
            val deviceId = repo.devices().single().id

            val ticketResp = client.post("/api/v1/migration-ticket") {
                header(HttpHeaders.Authorization, "Bearer $token1")
            }
            assertEquals(HttpStatusCode.OK, ticketResp.status)
            val ticket = Regex(""""ticket"\s*:\s*"([^"]+)"""").find(ticketResp.bodyAsText())!!.groupValues[1]

            val migrated = client.post("/api/v1/pair") {
                contentType(ContentType.Application.Json)
                setBody("""{"ticket":"$ticket"}""")
            }
            assertEquals(HttpStatusCode.OK, migrated.status)
            val token2 = Regex(""""token"\s*:\s*"([^"]+)"""").find(migrated.bodyAsText())!!.groupValues[1]
            assertNotEquals(token1, token2)
            assertEquals(deviceId, repo.devices().single().id, "migration keeps the same device entry")
            assertNull(repo.deviceByToken(token1), "old token must stop working after rotation")
            assertNotNull(repo.deviceByToken(token2))
            // ticket is single-use
            val reuse = client.post("/api/v1/pair") {
                contentType(ContentType.Application.Json)
                setBody("""{"ticket":"$ticket"}""")
            }
            assertEquals(HttpStatusCode.Unauthorized, reuse.status)
        }
        repo.close()
    }

    @Test fun devicePermissionsDefaultOffAndImmediate() = runBlocking {
        val media = tmp.resolve("media3"); Files.createDirectories(media)
        val img = BufferedImage(32, 32, BufferedImage.TYPE_INT_RGB)
        val g = img.createGraphics(); g.color = Color.CYAN; g.fillRect(0, 0, 32, 32); g.dispose()
        ImageIO.write(img, "jpg", media.resolve("a.jpg").toFile())
        val repo = createRepository(tmp.resolve("data3"))
        val root = repo.addRoot(media); repo.scanRoot(root.id)
        val code = repo.createPairingCode()
        testApplication {
            application { reelisleModule(repo, TranscodeService(repo)) }
            val pairResp = client.post("/api/v1/pair") {
                contentType(ContentType.Application.Json)
                setBody("""{"code":"$code","deviceName":"phone"}""")
            }
            val token = Regex(""""token"\s*:\s*"([^"]+)"""").find(pairResp.bodyAsText())!!.groupValues[1]
            fun HttpRequestBuilder.auth() { header(HttpHeaders.Authorization, "Bearer $token") }
            val device = repo.devices().single()
            assertTrue(device.canBrowse); assertFalse(device.canDelete); assertFalse(device.canUpload)
            assertEquals(HttpStatusCode.OK, client.get("/api/v1/assets") { auth() }.status)
            // Browse off: assets 403 immediately, summary still reachable.
            repo.setDevicePermissions(device.id, canBrowse = false, canDelete = false, canUpload = false)
            assertEquals(HttpStatusCode.Forbidden, client.get("/api/v1/assets") { auth() }.status)
            val summary = client.get("/api/v1/library/summary") { auth() }
            assertEquals(HttpStatusCode.OK, summary.status)
            assertTrue(summary.bodyAsText().contains("\"canBrowse\":false"))
            // Back on + upload on: reflected in summary.
            repo.setDevicePermissions(device.id, canBrowse = true, canDelete = false, canUpload = true)
            assertEquals(HttpStatusCode.OK, client.get("/api/v1/assets") { auth() }.status)
            assertTrue(client.get("/api/v1/library/summary") { auth() }.bodyAsText()
                .contains("\"canUpload\":true"))
            // Revoke: token dies immediately.
            repo.revokeDevice(device.id)
            assertEquals(HttpStatusCode.Unauthorized, client.get("/api/v1/assets") { auth() }.status)
        }
        repo.close()
    }

    @Test fun ratingAndColorViaApi() = runBlocking {
        val media = tmp.resolve("media4"); Files.createDirectories(media)
        val img = BufferedImage(32, 32, BufferedImage.TYPE_INT_RGB)
        ImageIO.write(img, "jpg", media.resolve("b.jpg").toFile())
        val repo = createRepository(tmp.resolve("data4"))
        val root = repo.addRoot(media); repo.scanRoot(root.id)
        val asset = repo.assets().single()
        val paired = repo.pair(repo.createPairingCode(), "phone", null)!!
        testApplication {
            application { reelisleModule(repo, TranscodeService(repo)) }
            fun HttpRequestBuilder.auth() { header(HttpHeaders.Authorization, "Bearer ${paired.token}") }
            val r = client.put("/api/v1/assets/${asset.id}/rating") {
                auth(); contentType(ContentType.Application.Json); setBody("""{"rating":4}""")
            }
            assertEquals(HttpStatusCode.OK, r.status)
            assertEquals(4, repo.asset(asset.id)!!.rating)
            val bad = client.put("/api/v1/assets/${asset.id}/rating") {
                auth(); contentType(ContentType.Application.Json); setBody("""{"rating":9}""")
            }
            assertEquals(HttpStatusCode.BadRequest, bad.status)
            val c = client.put("/api/v1/assets/${asset.id}/color") {
                auth(); contentType(ContentType.Application.Json); setBody("""{"colorLabel":"green"}""")
            }
            assertEquals(HttpStatusCode.OK, c.status)
            assertEquals("green", repo.asset(asset.id)!!.colorLabel)
            val badColor = client.put("/api/v1/assets/${asset.id}/color") {
                auth(); contentType(ContentType.Application.Json); setBody("""{"colorLabel":"pink"}""")
            }
            assertEquals(HttpStatusCode.BadRequest, badColor.status)
            val clear = client.put("/api/v1/assets/${asset.id}/color") {
                auth(); contentType(ContentType.Application.Json); setBody("""{"colorLabel":null}""")
            }
            assertEquals(HttpStatusCode.OK, clear.status)
            assertNull(repo.asset(asset.id)!!.colorLabel)
            // delete still default-off
            assertEquals(HttpStatusCode.Forbidden, client.delete("/api/v1/assets/${asset.id}") { auth() }.status)
        }
        repo.close()
    }

    @Test fun chunkedUploadResumeDedupeAndValidation() = runBlocking {
        val repo = createRepository(tmp.resolve("data5"))
        val paired = repo.pair(repo.createPairingCode(), "phone", null)!!
        // Small chunk size so a tiny JPEG spans multiple chunks.
        val uploads = UploadService(repo.dataDir, chunkSize = 64)
        val img = BufferedImage(120, 90, BufferedImage.TYPE_INT_RGB)
        val g = img.createGraphics(); g.color = Color.ORANGE; g.fillRect(0, 0, 120, 90); g.dispose()
        val jpgFile = tmp.resolve("phone.jpg")
        ImageIO.write(img, "jpg", jpgFile.toFile())
        val bytes = Files.readAllBytes(jpgFile)
        assertTrue(bytes.size > 128, "need multi-chunk fixture, was ${bytes.size}")

        testApplication {
            application { reelisleModule(repo, TranscodeService(repo), uploads = uploads) }
            fun HttpRequestBuilder.auth() { header(HttpHeaders.Authorization, "Bearer ${paired.token}") }

            // Upload permission default off.
            val denied = client.post("/api/v1/uploads") {
                auth(); contentType(ContentType.Application.Json)
                setBody("""{"fileName":"phone.jpg","sizeBytes":${bytes.size}}""")
            }
            assertEquals(HttpStatusCode.Forbidden, denied.status)

            repo.setDevicePermissions(paired.device.id, canBrowse = true, canDelete = false, canUpload = true)

            // Bad extension + oversize rejected before any bytes move.
            val badExt = client.post("/api/v1/uploads") {
                auth(); contentType(ContentType.Application.Json)
                setBody("""{"fileName":"evil.exe","sizeBytes":10}""")
            }
            assertEquals(HttpStatusCode.BadRequest, badExt.status)
            val oversize = client.post("/api/v1/uploads") {
                auth(); contentType(ContentType.Application.Json)
                setBody("""{"fileName":"big.mp4","sizeBytes":${UploadService.MAX_UPLOAD_BYTES + 1}}""")
            }
            assertEquals(HttpStatusCode.BadRequest, oversize.status)

            suspend fun createSession(): Pair<String, Int> {
                val resp = client.post("/api/v1/uploads") {
                    auth(); contentType(ContentType.Application.Json)
                    setBody("""{"fileName":"phone.jpg","sizeBytes":${bytes.size}}""")
                }
                assertEquals(HttpStatusCode.Created, resp.status)
                val body = resp.bodyAsText()
                val id = Regex(""""uploadId"\s*:\s*"([^"]+)"""").find(body)!!.groupValues[1]
                val count = Regex(""""chunkCount"\s*:\s*(\d+)""").find(body)!!.groupValues[1].toInt()
                return id to count
            }
            suspend fun putChunk(id: String, index: Int) {
                val from = index * 64
                val slice = bytes.copyOfRange(from, minOf(bytes.size, from + 64))
                val resp = client.put("/api/v1/uploads/$id/chunks/$index") {
                    auth(); contentType(ContentType.Application.OctetStream); setBody(slice)
                }
                assertEquals(HttpStatusCode.OK, resp.status, "chunk $index")
            }

            val (id, count) = createSession()
            assertTrue(count >= 3)
            putChunk(id, 0)
            // Simulate drop + resume: status shows chunk 0, send the rest.
            val status = client.get("/api/v1/uploads/$id") { auth() }
            assertTrue(status.bodyAsText().contains("0"), "received chunks reported")
            for (i in 1 until count) putChunk(id, i)
            val done = client.post("/api/v1/uploads/$id/complete") { auth() }
            assertEquals(HttpStatusCode.OK, done.status)
            assertTrue(done.bodyAsText().contains("Inbox/phone.jpg"), done.bodyAsText())
            // Landed in default Inbox (data dir, auto root) and indexed.
            val inbox = repo.dataDir.resolve("Inbox")
            assertTrue(Files.isRegularFile(inbox.resolve("phone.jpg")))
            assertEquals(1, repo.assets().count { it.fileName == "phone.jpg" })

            // Same name again: de-duplicated, never overwritten.
            val (id2, count2) = createSession()
            for (i in 0 until count2) putChunk(id2, i)
            val done2 = client.post("/api/v1/uploads/$id2/complete") { auth() }
            assertEquals(HttpStatusCode.OK, done2.status)
            assertTrue(Files.isRegularFile(inbox.resolve("phone (1).jpg")))
            assertTrue(Files.isRegularFile(inbox.resolve("phone.jpg")))

            // Content sniff: text renamed to .jpg is refused at complete.
            val fake = "not a jpeg at all, just text padding........".toByteArray()
            val fakeResp = client.post("/api/v1/uploads") {
                auth(); contentType(ContentType.Application.Json)
                setBody("""{"fileName":"fake.jpg","sizeBytes":${fake.size}}""")
            }
            val fakeId = Regex(""""uploadId"\s*:\s*"([^"]+)"""")
                .find(fakeResp.bodyAsText())!!.groupValues[1]
            client.put("/api/v1/uploads/$fakeId/chunks/0") {
                auth(); contentType(ContentType.Application.OctetStream); setBody(fake)
            }
            val fakeDone = client.post("/api/v1/uploads/$fakeId/complete") { auth() }
            assertEquals(HttpStatusCode.BadRequest, fakeDone.status)
            assertFalse(Files.exists(inbox.resolve("fake.jpg")))
        }
        repo.close()
    }

    @Test fun transcodeQueuePauseCancelRetryAndPresets() = runBlocking {
        // Fake ffmpeg: sleeps, then writes the output file (last argument).
        // POSIX-only; on Windows CI the queue-control part is skipped.
        val sh = Path.of("/bin/sh")
        if (!Files.isExecutable(sh)) return@runBlocking
        val script = tmp.resolve("fake-ffmpeg.sh")
        Files.writeString(script, """
            #!/bin/sh
            for last; do :; done
            echo "out_time_us=500000"
            sleep 2
            printf 'fake-mp4' > "${'$'}last"
            echo "progress=end"
        """.trimIndent())
        script.toFile().setExecutable(true)
        val media = tmp.resolve("media6"); Files.createDirectories(media)
        val video = media.resolve("clip.mkv"); Files.write(video, ByteArray(1024))
        fun asset(id: Long) = Asset(
            id = id, rootId = 1, relPath = "clip.mkv",
            absolutePath = video.toString(), fileName = "clip.mkv", ext = "mkv",
            mediaType = "video", sizeBytes = 1024, mtimeMs = 0, durationMs = 1000,
        )
        val service = TranscodeService(tmp.resolve("data6"), ffmpegPath = script.toString())
        try {
            val j1 = service.start(asset(1), TranscodePreset.SMOOTH)
            val j2 = service.start(asset(2), TranscodePreset.HD)
            // One at a time: j2 queued with position, then pause + cancel it.
            assertEquals("queued", service.job(j2.jobId)!!.status)
            assertEquals(1, service.job(j2.jobId)!!.queuePosition)
            assertEquals("paused", service.control(j2.jobId, "pause")!!.status)
            assertEquals("cancelled", service.control(j2.jobId, "cancel")!!.status)
            // Retry re-queues; cancel while queued again.
            assertEquals("queued", service.control(j2.jobId, "retry")!!.status)
            assertEquals("cancelled", service.control(j2.jobId, "cancel")!!.status)
            // Pause the running job: ffmpeg stopped, resume re-runs to done.
            var waited = 0
            while (service.job(j1.jobId)!!.status != "running" && waited < 5000) {
                kotlinx.coroutines.delay(50); waited += 50
            }
            assertEquals("running", service.job(j1.jobId)!!.status)
            service.control(j1.jobId, "pause")
            service.awaitIdle(10_000)
            assertEquals("paused", service.job(j1.jobId)!!.status)
            assertFalse(service.isCached(1, TranscodePreset.SMOOTH))
            service.control(j1.jobId, "resume")
            service.awaitIdle(15_000)
            assertEquals("done", service.job(j1.jobId)!!.status)
            assertTrue(service.isCached(1, TranscodePreset.SMOOTH))
            assertTrue(Files.isRegularFile(
                tmp.resolve("data6/transcode-cache/1-smooth.mp4")))
            // Balanced keeps legacy cache name; presets are separate files.
            assertEquals("1.mp4", service.cachedFile(1).fileName.toString())
            assertEquals("1-hd.mp4",
                service.cachedFile(1, TranscodePreset.HD).fileName.toString())
            // Cached preset returns done immediately.
            assertEquals("done", service.start(asset(1), TranscodePreset.SMOOTH).status)
        } finally {
            service.close()
        }
    }

    @Test fun dlnaDescriptionParsingAndSoap() {
        val cast = CastService()
        val xml = """
            <?xml version="1.0"?>
            <root xmlns="urn:schemas-upnp-org:device-1-0">
              <URLBase>http://192.168.1.50:49152/</URLBase>
              <device>
                <deviceType>urn:schemas-upnp-org:device:MediaRenderer:1</deviceType>
                <friendlyName>Living Room TV</friendlyName>
                <manufacturer>Acme</manufacturer>
                <modelName>TV-55</modelName>
                <serviceList>
                  <service>
                    <serviceType>urn:schemas-upnp-org:service:RenderingControl:1</serviceType>
                    <controlURL>/rc/control</controlURL>
                  </service>
                  <service>
                    <serviceType>urn:schemas-upnp-org:service:AVTransport:1</serviceType>
                    <controlURL>/avt/control</controlURL>
                  </service>
                </serviceList>
              </device>
            </root>
        """.trimIndent()
        val device = cast.parseDescription(xml, "http://192.168.1.50:49152/desc.xml")
        assertNotNull(device)
        assertEquals("Living Room TV", device!!.name)
        assertEquals("Acme", device.manufacturer)
        assertEquals("http://192.168.1.50:49152/avt/control", device.controlUrl)
        assertNull(cast.parseDescription("<root><device></device></root>",
            "http://192.168.1.50/desc.xml"))
        val body = cast.soapBody("SetAVTransportURI", "<InstanceID>0</InstanceID>")
        assertTrue(body.contains("urn:schemas-upnp-org:service:AVTransport:1"))
        assertTrue(body.contains("SetAVTransportURI"))
        val didl = cast.didlLite("http://192.168.1.10:47821/cast/stream/1?t=x",
            "a & b.mp4", "video/mp4")
        assertTrue(didl.contains("a &amp; b.mp4"))
        assertTrue(didl.contains("object.item.videoItem"))
        // Link tokens expire and are asset-scoped.
        val link = cast.createLink(42, "balanced", ttlMs = 60_000)
        assertEquals(42L, cast.resolveLink(link.token)!!.assetId)
        assertNull(cast.resolveLink("bogus"))
        val expired = cast.createLink(42, null, ttlMs = -1)
        assertNull(cast.resolveLink(expired.token))
    }

    @Test fun castPlayLinkFlow() = runBlocking {
        val media = tmp.resolve("media7"); Files.createDirectories(media)
        val img = BufferedImage(40, 30, BufferedImage.TYPE_INT_RGB)
        ImageIO.write(img, "jpg", media.resolve("cast.jpg").toFile())
        val repo = createRepository(tmp.resolve("data7"))
        val root = repo.addRoot(media); repo.scanRoot(root.id)
        val asset = repo.assets().single()
        val paired = repo.pair(repo.createPairingCode(), "phone", null)!!
        val runtime = LanRuntimeInfo().apply {
            httpPort = 47821; httpsPort = 47822; lanAddress = "192.168.1.10"
        }
        testApplication {
            application { reelisleModule(repo, TranscodeService(repo), runtime) }
            fun HttpRequestBuilder.auth() { header(HttpHeaders.Authorization, "Bearer ${paired.token}") }
            val linkResp = client.post("/api/v1/cast/link") {
                auth(); contentType(ContentType.Application.Json)
                setBody("""{"assetId":${asset.id}}""")
            }
            assertEquals(HttpStatusCode.OK, linkResp.status)
            val body = linkResp.bodyAsText()
            val token = Regex("""/play/([A-Za-z0-9_-]+)""").find(body)!!.groupValues[1]
            assertTrue(body.contains("非原生投屏"))
            // QR svg requires auth and renders.
            val qr = client.get("/api/v1/cast/link/$token/qr.svg") { auth() }
            assertEquals(HttpStatusCode.OK, qr.status)
            assertTrue(qr.bodyAsText().contains("<svg"))
            // Play page + stream work without device token (TV browser).
            val play = client.get("/play/$token")
            assertEquals(HttpStatusCode.OK, play.status)
            assertTrue(play.bodyAsText().contains("/cast/stream/${asset.id}"))
            val stream = client.get("/cast/stream/${asset.id}?t=$token")
            assertEquals(HttpStatusCode.OK, stream.status)
            assertTrue(stream.readRawBytes().isNotEmpty())
            // Bad token / wrong asset rejected.
            assertEquals(HttpStatusCode.Forbidden,
                client.get("/cast/stream/${asset.id}?t=bogus").status)
            assertEquals(HttpStatusCode.Forbidden,
                client.get("/cast/stream/999999?t=$token").status)
            assertEquals(HttpStatusCode.NotFound, client.get("/play/bogus").status)
        }
        repo.close()
    }
}
