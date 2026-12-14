package dev.reelisle.lan

import kotlinx.serialization.Serializable
import java.net.DatagramPacket
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.MulticastSocket
import java.net.SocketTimeoutException
import java.net.URI
import java.net.URL
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap

/**
 * Internal DLNA device record. [controlUrl]/[location] are server-side only:
 * the LAN API maps this to a DTO without them, so a paired phone never learns
 * (or can be tricked into using) renderer control endpoints.
 */
@Serializable
data class CastDevice(
    val id: String,
    val name: String,
    val manufacturer: String? = null,
    val model: String? = null,
    /** AVTransport SOAP control URL (LAN address of the TV). Never sent to phones. */
    val controlUrl: String,
    val location: String,
    /** SSDP source address the description was fetched for; control URL must match it. */
    val sourceIp: String? = null,
)

data class CastLink(
    val token: String,
    val assetId: Long,
    val preset: String?,
    val expiresAtMs: Long,
)

/** One SSDP response: description [location] plus the UDP source that sent it. */
internal data class SsdpHit(val location: String, val sourceIp: String?)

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
 *
 * SSRF boundary: SSDP LOCATION / URLBase / controlURL values are attacker
 * controlled (any LAN host can answer M-SEARCH). Every URL we fetch or POST
 * to must be plain http, a literal RFC1918 IPv4 (no DNS names, no loopback,
 * no link-local, no userinfo), and on the same host or /24 as the SSDP
 * source. Responses are capped at 256 KiB and redirects are never followed.
 */
class CastService {
    companion object { const val MAX_LINKS = 256 }
    private val links = ConcurrentHashMap<String, CastLink>()
    private val random = SecureRandom()
    private val discoverLock = Any()
    @Volatile private var cachedDevices: List<CastDevice> = emptyList()
    @Volatile private var cachedAt: Long = 0
    @Volatile private var lastSearchAt: Long = 0

    fun createLink(assetId: Long, preset: String?, ttlMs: Long = 4 * 3600_000): CastLink {
        val bytes = ByteArray(24).also { random.nextBytes(it) }
        val token = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
        val link = CastLink(token, assetId, preset, System.currentTimeMillis() + ttlMs)
        links[token] = link
        // Opportunistic cleanup of expired links + hard cap so a paired
        // device cannot grow this map without bound.
        val now = System.currentTimeMillis()
        links.entries.removeIf { it.value.expiresAtMs < now }
        if (links.size > MAX_LINKS) {
            links.entries.sortedBy { it.value.expiresAtMs }
                .take(links.size - MAX_LINKS)
                .forEach { links.remove(it.key) }
        }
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

    /** Drops a play link (e.g. a failed DLNA push must not leave a live token). */
    fun revokeLink(token: String?) {
        if (!token.isNullOrBlank()) links.remove(token)
    }

    /** Drops every play link for [assetId] (asset trashed / removed). */
    fun revokeLinksForAsset(assetId: Long) {
        links.entries.removeIf { it.value.assetId == assetId }
    }

    /**
     * SSDP discovery. Single-flight: concurrent callers share one search.
     * Non-forced calls reuse a 30s cache; even forced searches are rate
     * limited to one per [MIN_SEARCH_INTERVAL_MS] so a phone cannot make the
     * desktop flood the LAN with M-SEARCH / description fetches.
     */
    fun discover(force: Boolean = false, timeoutMs: Int = 3000): List<CastDevice> {
        synchronized(discoverLock) {
            val now = System.currentTimeMillis()
            if (!force && now - cachedAt < 30_000 && cachedDevices.isNotEmpty()) {
                return cachedDevices
            }
            if (now - lastSearchAt < MIN_SEARCH_INTERVAL_MS && cachedAt > 0) {
                return cachedDevices
            }
            lastSearchAt = now
            val hits = ssdpSearch(timeoutMs)
                .filter { validateDlnaUrl(it.location, it.sourceIp) }
                .distinctBy { it.location }
                .take(MAX_DESCRIPTION_FETCHES)
            // Parallel description fetches: serial 32 x 2.5s could block
            // discovery for over a minute on a LAN full of slow devices.
            val pool = java.util.concurrent.Executors.newFixedThreadPool(8) { r ->
                Thread(r, "reelisle-cast-discover").apply { isDaemon = true }
            }
            val devices = try {
                val futures = hits.map { hit ->
                    pool.submit<CastDevice?> {
                        runCatching {
                            val xml = httpGet(hit.location, hit.sourceIp, timeoutMs = 2500)
                                ?: return@runCatching null
                            parseDescription(xml, hit.location, hit.sourceIp)
                        }.getOrNull()
                    }
                }
                futures.mapNotNull {
                    runCatching {
                        it.get(6, java.util.concurrent.TimeUnit.SECONDS)
                    }.getOrNull()
                }.distinctBy { it.controlUrl }
            } finally {
                pool.shutdownNow()
            }
            cachedDevices = devices
            cachedAt = System.currentTimeMillis()
            return devices
        }
    }

    fun deviceById(id: String): CastDevice? =
        cachedDevices.firstOrNull { it.id == id }
            ?: discover().firstOrNull { it.id == id }

    /** Pushes [mediaUrl] to the renderer and starts playback. */
    fun play(device: CastDevice, mediaUrl: String, title: String, mimeType: String): Boolean {
        if (!validateDlnaUrl(device.controlUrl, device.sourceIp)) return false
        val setUri = soapAction(
            device, "SetAVTransportURI",
            """
            <InstanceID>0</InstanceID>
            <CurrentURI>${xmlEscape(mediaUrl)}</CurrentURI>
            <CurrentURIMetaData>${xmlEscape(didlLite(mediaUrl, title, mimeType))}</CurrentURIMetaData>
            """.trimIndent(),
        )
        if (!setUri) return false
        return soapAction(
            device, "Play",
            "<InstanceID>0</InstanceID><Speed>1</Speed>",
        )
    }

    fun stop(device: CastDevice): Boolean {
        if (!validateDlnaUrl(device.controlUrl, device.sourceIp)) return false
        return soapAction(device, "Stop", "<InstanceID>0</InstanceID>")
    }

    // ------------------------------------------------------------------
    // SSDP + description parsing + SOAP (internal for tests)
    // ------------------------------------------------------------------

    internal fun ssdpSearch(timeoutMs: Int): List<SsdpHit> {
        val hits = linkedMapOf<String, SsdpHit>()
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
                while (System.currentTimeMillis() < deadline && hits.size < MAX_DESCRIPTION_FETCHES) {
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
                    val sourceIp = packet.address?.hostAddress
                    if (!location.isNullOrEmpty()) {
                        hits.putIfAbsent(location, SsdpHit(location, sourceIp))
                    }
                }
            }
        } catch (e: Exception) {
            // No multicast route (VM/container): discovery honestly returns empty.
        }
        return hits.values.toList()
    }

    internal fun parseDescription(
        xml: String,
        location: String,
        sourceIp: String? = null,
    ): CastDevice? {
        if (!validateDlnaUrl(location, sourceIp)) return null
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
        // URLBase is attacker controlled too: it must pass the same checks and
        // stay on the description host's subnet before we resolve against it.
        if (!validateDlnaUrl(base, sourceIp)) return null
        val controlUrl = runCatching {
            URI(base).resolve(controlPath).toString()
        }.getOrNull() ?: return null
        if (!validateDlnaUrl(controlUrl, sourceIp)) return null
        val name = tag("friendlyName") ?: tag("modelName") ?: "DLNA 设备"
        // Stable id: hash of the device UDN when present, else of the control
        // URL. (String.hashCode is 32-bit and collision-prone across devices.)
        val idSeed = tag("UDN") ?: controlUrl
        val id = MessageDigest.getInstance("SHA-256")
            .digest(idSeed.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }.take(16)
        return CastDevice(
            id = id,
            name = name,
            manufacturer = tag("manufacturer"),
            model = tag("modelName"),
            controlUrl = controlUrl,
            location = location,
            sourceIp = sourceIp,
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

    private fun soapAction(device: CastDevice, action: String, inner: String): Boolean {
        if (!validateDlnaUrl(device.controlUrl, device.sourceIp)) return false
        return runCatching {
            val conn = URL(device.controlUrl).openConnection() as HttpURLConnection
            conn.requestMethod = "POST"
            conn.connectTimeout = 3000
            conn.readTimeout = 5000
            conn.doOutput = true
            conn.instanceFollowRedirects = false
            conn.setRequestProperty("Content-Type", "text/xml; charset=\"utf-8\"")
            conn.setRequestProperty(
                "SOAPAction",
                "\"urn:schemas-upnp-org:service:AVTransport:1#$action\"",
            )
            val body = soapBody(action, inner).toByteArray(Charsets.UTF_8)
            conn.setRequestProperty("Content-Length", body.size.toString())
            conn.outputStream.use { it.write(body) }
            val code = conn.responseCode
            // Drain at most the cap; a renderer cannot stream unbounded data at us.
            runCatching {
                val stream = if (code in 200..299) conn.inputStream else conn.errorStream
                stream?.use { readLimited(it, MAX_RESPONSE_BYTES) }
            }
            code in 200..299
        }.getOrDefault(false)
    }

    private fun httpGet(url: String, sourceIp: String?, timeoutMs: Int): String? {
        if (!validateDlnaUrl(url, sourceIp)) return null
        return runCatching {
            val conn = URL(url).openConnection() as HttpURLConnection
            conn.connectTimeout = timeoutMs
            conn.readTimeout = timeoutMs
            conn.instanceFollowRedirects = false
            conn.setRequestProperty("User-Agent", "ReelIsle/0.1 UPnP/1.0")
            if (conn.responseCode !in 200..299) return null
            if (conn.contentLengthLong > MAX_RESPONSE_BYTES) return null
            val bytes = conn.inputStream.use { readLimited(it, MAX_RESPONSE_BYTES) }
                ?: return null
            String(bytes, Charsets.UTF_8)
        }.getOrNull()
    }

    companion object {
        /** Description / SOAP responses larger than this are rejected unread. */
        const val MAX_RESPONSE_BYTES = 256 * 1024
        const val MIN_SEARCH_INTERVAL_MS = 5_000L
        const val MAX_DESCRIPTION_FETCHES = 32

        /** Reads at most [limit] bytes; null when the stream is longer. */
        internal fun readLimited(input: java.io.InputStream, limit: Int): ByteArray? {
            val out = java.io.ByteArrayOutputStream()
            val buffer = ByteArray(8192)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                if (out.size() + read > limit) return null
                out.write(buffer, 0, read)
            }
            return out.toByteArray()
        }

        /** Literal RFC1918 IPv4 octets, or null (loopback/link-local/public/hostname). */
        internal fun privateIpv4Octets(host: String?): List<Int>? {
            if (host.isNullOrEmpty()) return null
            val parts = host.split('.')
            if (parts.size != 4) return null
            // Reject leading-zero / signed forms some parsers reinterpret.
            if (parts.any { it.isEmpty() || (it.length > 1 && it.startsWith("0")) }) return null
            val octets = parts.map { it.toIntOrNull() ?: return null }
            if (octets.any { it !in 0..255 }) return null
            val (a, b) = octets[0] to octets[1]
            val isPrivate = a == 10 || (a == 172 && b in 16..31) || (a == 192 && b == 168)
            return if (isPrivate) octets else null
        }

        /**
         * SSRF gate for every DLNA URL we fetch or POST to: http only, literal
         * RFC1918 host (no DNS, so no rebinding), no userinfo, sane port, and
         * — when the SSDP source is known — the host equals that source or
         * shares its /24.
         */
        fun validateDlnaUrl(url: String?, sourceIp: String?): Boolean {
            if (url.isNullOrBlank() || url.length > 2048) return false
            val uri = runCatching { URI(url.trim()) }.getOrNull() ?: return false
            if (!uri.scheme.equals("http", ignoreCase = true)) return false
            if (uri.userInfo != null) return false
            if (uri.fragment != null) return false
            if (uri.port != -1 && uri.port !in 1..65535) return false
            val host = privateIpv4Octets(uri.host) ?: return false
            if (sourceIp != null) {
                val source = privateIpv4Octets(sourceIp) ?: return false
                if (host != source && host.take(3) != source.take(3)) return false
            }
            return true
        }

        fun xmlEscape(text: String): String = text
            .replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
            .replace("\"", "&quot;").replace("'", "&apos;")

        fun xmlUnescape(text: String): String = text
            .replace("&lt;", "<").replace("&gt;", ">")
            .replace("&quot;", "\"").replace("&apos;", "'")
            .replace("&amp;", "&")
    }
}
