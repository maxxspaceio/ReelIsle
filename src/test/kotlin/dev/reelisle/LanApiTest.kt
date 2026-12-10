package dev.reelisle

import dev.reelisle.data.createRepository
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
import java.awt.Color
import java.awt.image.BufferedImage
import java.nio.file.Files
import java.nio.file.Path
import javax.imageio.ImageIO

class LanApiTest {
    @TempDir lateinit var tmp: Path

    @Test fun pairingAuthRangeAndDeletePermission() = runBlocking {
        val media = tmp.resolve("media"); Files.createDirectories(media)
        val img = BufferedImage(64, 48, BufferedImage.TYPE_INT_RGB)
        val g = img.createGraphics(); g.color = Color.CYAN; g.fillRect(0, 0, 64, 48); g.dispose()
        ImageIO.write(img, "jpg", media.resolve("sea.jpg").toFile())
        val video = media.resolve("clip.mp4")
        try {
            val proc = ProcessBuilder(
                "ffmpeg", "-y", "-f", "lavfi", "-i", "testsrc=duration=1:size=128x96:rate=10",
                "-c:v", "libx264", "-pix_fmt", "yuv420p", video.toString()
            ).redirectErrorStream(true).start()
            proc.inputStream.readAllBytes(); proc.waitFor()
        } catch (e: java.io.IOException) {
            // ffmpeg not installed (e.g. Windows CI): range checks below are skipped
        }

        val repo = createRepository(tmp.resolve("data"))
        val root = repo.addRoot(media); repo.scanRoot(root.id)
        val assets = repo.assets()
        assertTrue(assets.isNotEmpty())
        val image = assets.first { it.mediaType == "image" }
        val code = repo.createPairingCode()

        testApplication {
            application { reelisleModule(repo, TranscodeService(repo)) }
            // unauthenticated rejected
            assertEquals(HttpStatusCode.Unauthorized, client.get("/api/v1/assets").status)
            // pair
            val pairResp = client.post("/api/v1/pair") {
                contentType(ContentType.Application.Json)
                setBody("""{"code":"$code","deviceName":"test-phone"}""")
            }
            assertEquals(HttpStatusCode.OK, pairResp.status)
            val body = pairResp.bodyAsText()
            val token = Regex(""""token"\s*:\s*"([^"]+)"""").find(body)!!.groupValues[1]
            fun HttpRequestBuilder.auth() { header(HttpHeaders.Authorization, "Bearer $token") }

            val list = client.get("/api/v1/assets") { auth() }
            assertEquals(HttpStatusCode.OK, list.status)
            assertTrue(list.bodyAsText().contains("sea.jpg"))

            // tag + favorite via API
            val tagResp = client.put("/api/v1/assets/${image.id}/tags") {
                auth(); contentType(ContentType.Application.Json); setBody("""{"add":["海边"],"remove":[]}""")
            }
            assertEquals(HttpStatusCode.OK, tagResp.status)
            assertTrue(repo.asset(image.id)!!.tags.contains("海边"))

            // delete forbidden by default
            val del = client.delete("/api/v1/assets/${image.id}") { auth() }
            assertEquals(HttpStatusCode.Forbidden, del.status)
            assertTrue(Files.exists(Path.of(image.absolutePath)))

            // range streaming on video (if generated)
            val vid = assets.firstOrNull { it.mediaType == "video" }
            if (vid != null) {
                val ranged = client.get("/api/v1/assets/${vid.id}/stream") {
                    auth(); header(HttpHeaders.Range, "bytes=0-99")
                }
                assertEquals(HttpStatusCode.PartialContent, ranged.status)
                assertEquals(100, ranged.readRawBytes().size)
                val bad = client.get("/api/v1/assets/${vid.id}/stream") {
                    auth(); header(HttpHeaders.Range, "bytes=999999999-")
                }
                assertEquals(HttpStatusCode.RequestedRangeNotSatisfiable, bad.status)
            }
        }
        repo.close()
    }
}
