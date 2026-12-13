package dev.reelisle

import dev.reelisle.core.ExternalTools
import dev.reelisle.core.ToolDownloadSpec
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
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import javax.imageio.ImageIO

class OptimizationLanTest {
    @TempDir lateinit var tmp: Path

    private fun writeJpeg(dir: Path, name: String) {
        Files.createDirectories(dir)
        val img = BufferedImage(64, 48, BufferedImage.TYPE_INT_RGB)
        val g = img.createGraphics(); g.color = Color.CYAN; g.fillRect(0, 0, 64, 48); g.dispose()
        ImageIO.write(img, "jpg", dir.resolve(name).toFile())
    }

    @Test fun albumsCaptionAndSearchSyntaxOverLan() = runBlocking {
        val media = tmp.resolve("media")
        writeJpeg(media, "海边.jpg")
        writeJpeg(media, "山.jpg")
        val repo = createRepository(tmp.resolve("data"))
        val root = repo.addRoot(media); repo.scanRoot(root.id)
        val sea = repo.assets().first { it.fileName.contains("海边") }
        repo.setRating(listOf(sea.id), 5)
        val album = repo.createAlbum("假期")
        repo.addToAlbum(album.id, listOf(sea.id))
        val paired = repo.pair(repo.createPairingCode(), "phone", null)!!

        testApplication {
            application { reelisleModule(repo, TranscodeService(repo)) }
            fun HttpRequestBuilder.auth() {
                header(HttpHeaders.Authorization, "Bearer ${paired.token}")
            }
            // Albums visible with browse permission.
            val albums = client.get("/api/v1/albums") { auth() }
            assertEquals(HttpStatusCode.OK, albums.status)
            assertTrue(albums.bodyAsText().contains("假期"))
            // Album filter.
            val inAlbum = client.get("/api/v1/assets?albumId=${album.id}") { auth() }
            assertTrue(inAlbum.bodyAsText().contains("海边"))
            assertFalse(inAlbum.bodyAsText().contains("山.jpg"))
            // Search syntax over LAN query parameter.
            val syntax = client.get("/api/v1/assets") {
                auth(); parameter("query", "rating:>=4 album:假期")
            }
            assertTrue(syntax.bodyAsText().contains("海边"), syntax.bodyAsText())
            // Caption edit (browse-level, like tags) then searchable.
            val put = client.put("/api/v1/assets/${sea.id}/caption") {
                auth(); contentType(ContentType.Application.Json)
                setBody("""{"caption":"青岛傍晚"}""")
            }
            assertEquals(HttpStatusCode.OK, put.status, put.bodyAsText())
            assertEquals("青岛傍晚", repo.asset(sea.id)!!.caption)
            val found = client.get("/api/v1/assets") {
                auth(); parameter("query", "青岛")
            }
            assertTrue(found.bodyAsText().contains("海边"))
            // Detail carries caption + album names.
            val detail = client.get("/api/v1/assets/${sea.id}") { auth() }
            assertTrue(detail.bodyAsText().contains("青岛傍晚"))
            assertTrue(detail.bodyAsText().contains("假期"))

            // Browse off: album names and caption must not leak.
            repo.setDevicePermissions(paired.device.id, canBrowse = false, canDelete = false, canUpload = false)
            val denied = client.get("/api/v1/albums") { auth() }
            assertEquals(HttpStatusCode.Forbidden, denied.status)
            assertFalse(denied.bodyAsText().contains("假期"))
            val deniedCaption = client.put("/api/v1/assets/${sea.id}/caption") {
                auth(); contentType(ContentType.Application.Json)
                setBody("""{"caption":"x"}""")
            }
            assertEquals(HttpStatusCode.Forbidden, deniedCaption.status)
        }
        repo.close()
    }

    @Test fun ffmpegDownloadChecksumResumeAndWhitelist() {
        // Build a fake essentials zip with tools + a hostile extra entry.
        val zipPath = tmp.resolve("fake-ffmpeg.zip")
        ZipOutputStream(Files.newOutputStream(zipPath)).use { zip ->
            fun entry(name: String, content: String) {
                zip.putNextEntry(ZipEntry(name)); zip.write(content.toByteArray()); zip.closeEntry()
            }
            entry("ffmpeg-8.1.2-essentials_build/bin/ffmpeg.exe", "fake-ffmpeg")
            entry("ffmpeg-8.1.2-essentials_build/bin/ffprobe.exe", "fake-ffprobe")
            entry("ffmpeg-8.1.2-essentials_build/LICENSE", "GPL")
            entry("../evil.exe", "evil")
            entry("ffmpeg-8.1.2-essentials_build/bin/other.exe", "other")
        }
        val bytes = Files.size(zipPath)
        val sha = java.security.MessageDigest.getInstance("SHA-256")
            .digest(Files.readAllBytes(zipPath)).joinToString("") { "%02x".format(it) }
        val dataDir = tmp.resolve("tools-data")
        Files.createDirectories(dataDir)
        ExternalTools.configure(dataDir)
        val spec = ToolDownloadSpec(
            version = "test", url = zipPath.toUri().toString(),
            bytes = bytes, sha256 = sha, license = "GPL",
        )
        val installed = ExternalTools.downloadAndInstall(spec)
        val names = installed.map { it.fileName.toString() }.toSet()
        assertTrue("ffmpeg.exe" in names, names.toString())
        assertTrue("ffprobe.exe" in names)
        assertFalse(Files.exists(tmp.resolve("evil.exe")))
        assertFalse(Files.exists(dataDir.resolve("tools/other.exe")))

        // Wrong checksum: file deleted, nothing installed.
        val bad = spec.copy(sha256 = "0".repeat(64))
        assertThrows(Exception::class.java) { ExternalTools.downloadAndInstall(bad) }
        assertFalse(Files.exists(dataDir.resolve("tools/ffmpeg-download.zip.part")))

        // Resume: a complete .part is reused without re-download.
        val part = dataDir.resolve("tools/ffmpeg-download.zip.part")
        Files.copy(zipPath, part)
        val again = ExternalTools.downloadAndInstall(spec)
        assertTrue(again.isNotEmpty())
    }

    @Test fun duplicateAlbumAndGroupCreateReturnsExisting() {
        val repo = createRepository(tmp.resolve("data-dup"))
        val a1 = repo.createAlbum("假期")
        val a2 = repo.createAlbum("假期")
        assertEquals(a1.id, a2.id)
        assertEquals(1, repo.albums().size)
        val g1 = repo.createTagGroup("风景")
        val g2 = repo.createTagGroup("风景")
        assertEquals(g1.id, g2.id)
        assertEquals(1, repo.tagGroups().size)
        repo.close()
    }
}
