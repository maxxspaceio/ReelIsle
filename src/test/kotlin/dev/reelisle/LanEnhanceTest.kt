package dev.reelisle

import dev.reelisle.data.createRepository
import dev.reelisle.lan.LanRuntimeInfo
import dev.reelisle.lan.TlsCertStore
import dev.reelisle.lan.TranscodeService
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
}
