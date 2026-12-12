package dev.reelisle.lan

import kotlinx.serialization.Serializable
import java.net.DatagramPacket
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.MulticastSocket
import java.net.SocketTimeoutException
import java.net.URI
import java.net.URL
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap

@Serializable
data class CastDevice(
    val id: String,
    val name: String,
    val manufacturer: String? = null,
    val model: String? = null,
    /** AVTransport SOAP control URL (LAN address of the TV). */
    val controlUrl: String,
    val location: String,
)

data class CastLink(
    val token: String,
    val assetId: Long,
    val preset: String?,
    val expiresAtMs: Long,
)

/**
 * DLNA/UPnP casting: SSDP discovery of MediaRenderer devices plus AVTransport
 * SetAVTransportURI/Play SOAP push. This is the real protocol TVs speak.
 *
 * Chromecast is deliberately NOT implemented: it needs Google's Cast
 * receiver ecosystem / device authentication, which a clean-room LAN app
 * cannot honestly provide. For non-DLNA TVs the fallback is a short-lived
 * LAN play link + QR code for the TV browser — labelled as such in the UI,
 * never presented as native casting.
 *
 * Media URLs handed to a TV carry a scoped, expiring token (one asset, a few
 * hours) because TVs cannot present the paired-device credential, and use
 * plain HTTP because renderers generally cannot trust a self-signed cert.
 */
class CastService {
    private val links = ConcurrentHashMap<String, CastLink>()
    private val random = SecureRandom()
    @Volatile private var cachedDevices: List<CastDevice> = emptyList()
    @Volatile private var cachedAt: Long = 0

    fun createLink(assetId: Long, preset: String?, ttlMs: Long = 4 * 3600_000): CastLink {
        val bytes = ByteArray(24).also { random.nextBytes(it) }
        val token = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
        val link = CastLink(token, assetId, preset, System.currentTimeMillis() + ttlMs)
        links[token] = link
        // Opportunistic cleanup of expired links.
        val now = System.currentTimeMillis()
        links.entries.removeIf { it.value.expiresAtMs < now }
        return link
    }

    fun resolveLink(token: String?): CastLink? {
        if (token.isNullOrBlank()) return null
        val link = links[token] ?: return null
        if (link.expiresAtMs < System.currentTimeMillis()) {
            links.remove(token)
            return null
        }
        return link
    }

    /** SSDP discovery; returns cached results for 30s unless [force]. */
    fun discover(force: Boolean = false, timeoutMs: Int = 3000): List<CastDevice> {
        val now = System.currentTimeMillis()
        if (!force && now - cachedAt < 30_000 && cachedDevices.isNotEmpty()) {
            return cachedDevices
        }
        val locations = ssdpSearch(timeoutMs)
        val devices = locations.mapNotNull { location ->
            runCatching {
                val xml = httpGet(location, timeoutMs = 2500) ?: return@runCatching null
                parseDescription(xml, location)
            }.getOrNull()
        }.distinctBy { it.controlUrl }
        cachedDevices = devices
        cachedAt = now
        return devices
    }

    fun deviceById(id: String): CastDevice? =
        cachedDevices.firstOrNull { it.id == id }
            ?: discover().firstOrNull { it.id == id }

    /** Pushes [mediaUrl] to the renderer and starts playback. */
    fun play(device: CastDevice, mediaUrl: String, title: String, mimeType: String): Boolean {
        val setUri = soapAction(
            device.controlUrl, "SetAVTransportURI",
            """
            <InstanceID>0</InstanceID>
            <CurrentURI>${xmlEscape(mediaUrl)}</CurrentURI>
            <CurrentURIMetaData>${xmlEscape(didlLite(mediaUrl, title, mimeType))}</CurrentURIMetaData>
            """.trimIndent(),
        )
        if (!setUri) return false
        return soapAction(
            device.controlUrl, "Play",
            "<InstanceID>0</InstanceID><Speed>1</Speed>",
        )
    }

    fun stop(device: CastDevice): Boolean =
        soapAction(device.controlUrl, "Stop", "<InstanceID>0</InstanceID>")

    // ------------------------------------------------------------------
    // SSDP + description parsing + SOAP (internal for tests)
    // ------------------------------------------------------------------

    internal fun ssdpSearch(timeoutMs: Int): List<String> {
        val locations = linkedSetOf<String>()
        val request = (
            "M-SEARCH * HTTP/1.1\r\n" +
                "HOST: 239.255.255.250:1900\r\n" +
                "MAN: \"ssdp:discover\"\r\n" +
                "MX: 2\r\n" +
                "ST: urn:schemas-upnp-org:device:MediaRenderer:1\r\n" +
                "\r\n"
            ).toByteArray(Charsets.US_ASCII)
        try {
            MulticastSocket().use { socket ->
                socket.soTimeout = 500
                val group = InetAddress.getByName("239.255.255.250")
                socket.send(DatagramPacket(request, request.size, group, 1900))
                val deadline = System.currentTimeMillis() + timeoutMs
                val buffer = ByteArray(4096)
                while (System.currentTimeMillis() < deadline) {
                    val packet = DatagramPacket(buffer, buffer.size)
                    try {
                        socket.receive(packet)
                    } catch (e: SocketTimeoutException) {
                        continue
                    }
                    val text = String(packet.data, 0, packet.length, Charsets.UTF_8)
                    val location = text.lineSequence()
                        .firstOrNull { it.startsWith("LOCATION:", ignoreCase = true) }
                        ?.substringAfter(':')?.trim()
                    if (!location.isNullOrEmpty()) locations += location
                }
            }
        } catch (e: Exception) {
            // No multicast route (VM/container): discovery honestly returns empty.
        }
        return locations.toList()
    }

    internal fun parseDescription(xml: String, location: String): CastDevice? {
        fun tag(name: String): String? =
            Regex("<$name>(.*?)</$name>", RegexOption.DOT_MATCHES_ALL)
                .find(xml)?.groupValues?.get(1)?.trim()
                ?.let { xmlUnescape(it) }?.takeIf { it.isNotEmpty() }
        // Find the AVTransport service block and its controlURL.
        val serviceBlocks = Regex("<service>(.*?)</service>", RegexOption.DOT_MATCHES_ALL)
            .findAll(xml).map { it.groupValues[1] }.toList()
        val avTransport = serviceBlocks.firstOrNull { it.contains("AVTransport") }
            ?: return null
        val controlPath = Regex("<controlURL>(.*?)</controlURL>", RegexOption.DOT_MATCHES_ALL)
            .find(avTransport)?.groupValues?.get(1)?.trim()?.let { xmlUnescape(it) }
            ?: return null
        val base = tag("URLBase") ?: location
        val controlUrl = runCatching {
            URI(base).resolve(controlPath).toString()
        }.getOrDefault(controlPath)
        val name = tag("friendlyName") ?: tag("modelName") ?: "DLNA 设备"
        val id = Integer.toHexString(controlUrl.hashCode())
        return CastDevice(
            id = id,
            name = name,
            manufacturer = tag("manufacturer"),
            model = tag("modelName"),
            controlUrl = controlUrl,
            location = location,
        )
    }

    internal fun didlLite(mediaUrl: String, title: String, mimeType: String): String {
        val upnpClass = when {
            mimeType.startsWith("video/") -> "object.item.videoItem"
            mimeType.startsWith("image/") -> "object.item.imageItem.photo"
            else -> "object.item"
        }
        return """<DIDL-Lite xmlns="urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/" """ +
            """xmlns:dc="http://purl.org/dc/elements/1.1/" """ +
            """xmlns:upnp="urn:schemas-upnp-org:metadata-1-0/upnp/">""" +
            """<item id="0" parentID="-1" restricted="1">""" +
            """<dc:title>${xmlEscape(title)}</dc:title>""" +
            """<upnp:class>$upnpClass</upnp:class>""" +
            """<res protocolInfo="http-get:*:$mimeType:*">${xmlEscape(mediaUrl)}</res>""" +
            """</item></DIDL-Lite>"""
    }

    internal fun soapBody(action: String, inner: String): String =
        """<?xml version="1.0" encoding="utf-8"?>""" +
            """<s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/" """ +
            """s:encodingStyle="http://schemas.xmlsoap.org/soap/encoding/">""" +
            """<s:Body><u:$action xmlns:u="urn:schemas-upnp-org:service:AVTransport:1">""" +
            inner +
            """</u:$action></s:Body></s:Envelope>"""

    private fun soapAction(controlUrl: String, action: String, inner: String): Boolean =
        runCatching {
            val conn = URL(controlUrl).openConnection() as HttpURLConnection
            conn.requestMethod = "POST"
            conn.connectTimeout = 3000
            conn.readTimeout = 5000
            conn.doOutput = true
            conn.setRequestProperty("Content-Type", "text/xml; charset=\"utf-8\"")
            conn.setRequestProperty(
                "SOAPAction",
                "\"urn:schemas-upnp-org:service:AVTransport:1#$action\"",
            )
            val body = soapBody(action, inner).toByteArray(Charsets.UTF_8)
            conn.setRequestProperty("Content-Length", body.size.toString())
            conn.outputStream.use { it.write(body) }
            val code = conn.responseCode
            runCatching { conn.inputStream?.close() }
            code in 200..299
        }.getOrDefault(false)

    private fun httpGet(url: String, timeoutMs: Int): String? = runCatching {
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.connectTimeout = timeoutMs
        conn.readTimeout = timeoutMs
        conn.setRequestProperty("User-Agent", "ReelIsle/0.1 UPnP/1.0")
        if (conn.responseCode !in 200..299) return null
        conn.inputStream.use { String(it.readBytes(), Charsets.UTF_8) }
    }.getOrNull()

    companion object {
        fun xmlEscape(text: String): String = text
            .replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
            .replace("\"", "&quot;").replace("'", "&apos;")

        fun xmlUnescape(text: String): String = text
            .replace("&lt;", "<").replace("&gt;", ">")
            .replace("&quot;", "\"").replace("&apos;", "'")
            .replace("&amp;", "&")
    }
}
