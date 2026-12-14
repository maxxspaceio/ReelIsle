package dev.reelisle.lan

import dev.reelisle.data.LibraryRepository
import dev.reelisle.model.Asset
import dev.reelisle.model.AssetFilter
import dev.reelisle.model.AssetMeta
import dev.reelisle.model.DeviceInfo
import dev.reelisle.model.LibraryEvent
import dev.reelisle.model.OperationRecord
import dev.reelisle.model.SearchSyntax
import dev.reelisle.model.TagInfo
import io.ktor.http.*
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.*
import io.ktor.server.engine.*
import io.ktor.server.netty.Netty
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.request.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import io.ktor.server.sse.SSE
import io.ktor.server.sse.heartbeat
import io.ktor.server.sse.sse
import io.ktor.sse.ServerSentEvent
import io.ktor.util.AttributeKey
import io.ktor.utils.io.ByteWriteChannel
import io.ktor.utils.io.readAvailable
import io.ktor.utils.io.writeFully
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.DeserializationStrategy
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.RandomAccessFile
import java.net.Inet4Address
import java.net.NetworkInterface
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Duration.Companion.seconds

// ---------------------------------------------------------------------------
// Wire DTOs. Responses use the spec 7.2 envelope { data, error }.
// Asset/root DTOs deliberately omit absolute paths: the phone only ever
// addresses media by asset id (spec 7.7 / 11.1).
// ---------------------------------------------------------------------------

@Serializable
data class ApiError(val code: String, val message: String)

@Serializable
data class ApiResponse<T>(val data: T? = null, val error: ApiError? = null)

@Serializable
data class PairRequest(
    val code: String = "", val deviceName: String = "", val name: String? = null,
    /** One-time HTTP->HTTPS migration ticket (same device, token rotated). */
    val ticket: String? = null,
)

@Serializable
data class PairResponse(val token: String, val device: DeviceInfo)

@Serializable
data class AssetDto(
    val id: Long, val rootId: Long, val relPath: String, val fileName: String,
    val ext: String, val mediaType: String, val sizeBytes: Long, val mtimeMs: Long,
    val width: Int? = null, val height: Int? = null, val durationMs: Long? = null,
    val rating: Int = 0, val favorite: Boolean = false, val colorLabel: String? = null,
    val status: String = "active", val addedAt: Long = 0,
    val tags: List<String> = emptyList(),
    val caption: String? = null, val takenAtMs: Long? = null,
)

@Serializable
data class AssetDetailDto(
    val id: Long, val rootId: Long, val relPath: String, val fileName: String,
    val ext: String, val mediaType: String, val sizeBytes: Long, val mtimeMs: Long,
    val width: Int? = null, val height: Int? = null, val durationMs: Long? = null,
    val rating: Int = 0, val favorite: Boolean = false, val colorLabel: String? = null,
    val status: String = "active", val addedAt: Long = 0,
    val tags: List<String> = emptyList(),
    val meta: AssetMeta? = null,
    val caption: String? = null, val takenAtMs: Long? = null,
    val albums: List<String> = emptyList(),
)

@Serializable
data class AlbumDto(
    val id: Long, val name: String, val description: String? = null,
    val assetCount: Int = 0, val coverAssetId: Long? = null,
)

@Serializable
data class AlbumsDto(val items: List<AlbumDto>, val albums: List<AlbumDto>)

@Serializable
data class CaptionRequest(val caption: String? = null)

@Serializable
data class AssetListDto(
    val items: List<AssetDto>,
    val limit: Int,
    val offset: Int,
    val hasMore: Boolean,
    val nextOffset: Int? = null,
)

@Serializable
data class SummaryDto(
    val total: Int,
    val assetCount: Int,
    val favoriteCount: Int,
    val rootCount: Int,
    val tagCount: Int,
    val canDelete: Boolean,
    val device: DeviceInfo,
    val recent: List<AssetDto> = emptyList(),
    val canBrowse: Boolean = true,
    val canUpload: Boolean = false,
    val uploadInboxLabel: String? = null,
    val maxUploadBytes: Long = 0,
    val secure: Boolean = false,
    val httpsUrl: String? = null,
    val httpUrl: String? = null,
    val certFingerprint: String? = null,
)

@Serializable
data class ServerInfoDto(
    val httpsUrl: String? = null,
    val httpUrl: String? = null,
    val certFingerprint: String? = null,
    val certNotAfterMs: Long? = null,
)

@Serializable
data class MigrationTicketDto(val ticket: String, val httpsUrl: String?, val expiresAtMs: Long)

@Serializable
data class UploadCreateRequest(
    val fileName: String = "", val sizeBytes: Long = 0,
    /** Whole-file SHA-256 hex, verified at complete; binds resume to content. */
    val sha256: String? = null,
)

@Serializable
data class UploadSessionDto(
    val uploadId: String, val fileName: String, val sizeBytes: Long,
    val chunkSize: Int, val chunkCount: Int, val receivedChunks: List<Int>,
    val inboxLabel: String? = null, val maxBytes: Long = 0,
    val sha256: String? = null,
)

@Serializable
data class UploadCompleteDto(
    val fileName: String, val savedTo: String, val sizeBytes: Long,
    val asset: AssetDto? = null,
)

private fun UploadSession.toDto(inboxLabel: String?, maxBytes: Long) = UploadSessionDto(
    uploadId, fileName, sizeBytes, chunkSize, chunkCount, receivedChunks, inboxLabel, maxBytes,
    sha256 = sha256,
)

@Serializable
data class RootDto(
    val id: Long, val displayName: String, val pinned: Boolean = false,
    val status: String = "online", val lastScanAt: Long? = null, val assetCount: Int = 0,
)

@Serializable
data class FolderCountDto(val path: String, val count: Int)

@Serializable
data class FoldersDto(
    val items: List<RootDto>,
    val roots: List<RootDto>,
    val folders: List<FolderCountDto> = emptyList(),
)

@Serializable
data class TagsDto(val items: List<TagInfo>, val tags: List<TagInfo>)

@Serializable
data class SmartFolderDto(val id: Long, val name: String)

@Serializable
data class SmartFoldersDto(val items: List<SmartFolderDto>, val smartFolders: List<SmartFolderDto>)

@Serializable
data class TagsRequest(val add: List<String> = emptyList(), val remove: List<String> = emptyList())

@Serializable
data class FavoriteRequest(val favorite: Boolean? = null)

@Serializable
data class RatingRequest(val rating: Int? = null)

@Serializable
data class ColorRequest(val colorLabel: String? = null)

@Serializable
data class DeleteAssetDto(val deleted: Boolean, val id: Long, val operation: OperationRecord? = null)

@Serializable
data class RevokeSelfDto(val revoked: Boolean, val deviceId: Long)

@Serializable
data class TranscodeDto(
    val jobId: String,
    val assetId: Long,
    val status: String,
    val progress: Double = 0.0,
    val done: Boolean = false,
    val error: String? = null,
    val streamUrl: String? = null,
    val preset: String = "balanced",
    val presetLabel: String = "均衡",
    val fileName: String = "",
    val queuePosition: Int = 0,
)

@Serializable
data class TranscodeRequest(val preset: String? = null)

@Serializable
data class TranscodeListDto(val items: List<TranscodeJob>)

/** Phone-facing cast device: deliberately no controlUrl/location (SSRF surface). */
@Serializable
data class CastDeviceDto(
    val id: String,
    val name: String,
    val manufacturer: String? = null,
    val model: String? = null,
)

internal fun CastDevice.toDto() = CastDeviceDto(id, name, manufacturer, model)

@Serializable
data class CastDevicesDto(val items: List<CastDeviceDto>, val note: String)

@Serializable
data class CastPlayRequest(
    val deviceId: String = "", val assetId: Long = 0, val preset: String? = null,
)

@Serializable
data class CastStopRequest(val deviceId: String = "")

@Serializable
data class CastLinkRequest(val assetId: Long = 0, val preset: String? = null)

@Serializable
data class CastLinkDto(
    val url: String, val qrUrl: String, val expiresAtMs: Long, val note: String,
)

@Serializable
data class CastResultDto(val ok: Boolean, val message: String)

private fun Asset.toDto() = AssetDto(
    id, rootId, relPath, fileName, ext, mediaType, sizeBytes, mtimeMs,
    width, height, durationMs, rating, favorite, colorLabel, status, addedAt, tags,
    caption, takenAtMs,
)

private fun Asset.toDetailDto(meta: AssetMeta?, albums: List<String> = emptyList()) = AssetDetailDto(
    id, rootId, relPath, fileName, ext, mediaType, sizeBytes, mtimeMs,
    width, height, durationMs, rating, favorite, colorLabel, status, addedAt, tags, meta,
    caption, takenAtMs, albums,
)

private fun TranscodeJob.toDto() = TranscodeDto(
    jobId = jobId, assetId = assetId, status = status, progress = progress,
    done = done, error = error,
    streamUrl = if (done) "/api/v1/assets/$assetId/stream?transcoded=1&preset=$preset" else null,
    preset = preset,
    presetLabel = TranscodePreset.fromId(preset).label,
    fileName = fileName,
    queuePosition = queuePosition,
)

// ---------------------------------------------------------------------------
// Auth helpers
// ---------------------------------------------------------------------------

private val DeviceKey = AttributeKey<DeviceInfo>("reelisle-device")

/** Colour labels shared with the desktop palette (ui/Theme.kt ColorLabels). */
val COLOR_LABELS = setOf("red", "orange", "yellow", "green", "blue", "purple", "gray")
private const val TOKEN_COOKIE = "reelisle_token"

/**
 * The API credential is the device token. Clients send it as
 * `Authorization: Bearer <token>`; pairing additionally sets it as an HttpOnly
 * cookie because <img>/<video>/EventSource cannot set headers. The cookie is
 * scoped to /api/v1 and SameSite=Strict; it is not Secure because the LAN
 * service is plain HTTP (spec 12.2 decision 3 still open).
 */
private fun encodeCookieToken(token: String): String =
    Base64.getUrlEncoder().withoutPadding().encodeToString(token.toByteArray(Charsets.UTF_8))

private fun decodeCookieToken(value: String): String? =
    runCatching { String(Base64.getUrlDecoder().decode(value), Charsets.UTF_8) }.getOrNull()

private fun ApplicationCall.bearerToken(): String? {
    val header = request.headers[HttpHeaders.Authorization]?.trim() ?: return null
    if (!header.startsWith("Bearer ", ignoreCase = true)) return null
    return header.substring(7).trim().takeIf { it.isNotEmpty() }
}

private fun ApplicationCall.requestToken(): String? =
    bearerToken() ?: request.cookies[TOKEN_COOKIE]?.let { decodeCookieToken(it) }

private fun ApplicationCall.isSecureRequest(): Boolean =
    request.local.scheme.equals("https", ignoreCase = true)

private fun ApplicationCall.setTokenCookie(token: String) {
    response.cookies.append(
        Cookie(
            name = TOKEN_COOKIE,
            value = encodeCookieToken(token),
            path = "/api/v1",
            httpOnly = true,
            // Secure on the HTTPS listener; the HTTP compatibility listener
            // cannot set it or old pairings would break.
            secure = isSecureRequest(),
            maxAge = 180 * 24 * 60 * 60,
            extensions = mapOf("SameSite" to "Strict"),
        ),
    )
}

private fun ApplicationCall.clearTokenCookie() {
    response.cookies.append(
        Cookie(name = TOKEN_COOKIE, value = "", path = "/api/v1", httpOnly = true, maxAge = 0),
    )
}

/**
 * Private-source check (spec 7.7): RFC1918 + loopback + link-local literal IPs
 * pass, public literal IPs are rejected. A non-literal remote address (e.g.
 * Ktor testApplication reports a synthetic host) cannot be classified without
 * DNS, so it is allowed through to token auth, which remains the real boundary.
 */
internal fun isPrivateOrUnparseableSource(remoteAddress: String?): Boolean {
    val raw = remoteAddress?.trim()?.substringBefore('%')?.trim('[', ']') ?: return true
    if (raw.isEmpty()) return true
    // IPv4-mapped IPv6, e.g. ::ffff:192.168.1.5
    val mapped = raw.lowercase().removePrefix("::ffff:")
    if (mapped != raw.lowercase() && mapped.count { it == '.' } == 3) {
        return isPrivateIpv4(mapped) ?: true
    }
    if (raw.count { it == '.' } == 3 && raw.all { it.isDigit() || it == '.' }) {
        return isPrivateIpv4(raw) ?: true
    }
    if (raw.contains(':')) {
        val lower = raw.lowercase()
        if (lower == "::1" || lower == "::") return true
        val firstHextet = lower.substringBefore(':').toIntOrNull(16) ?: return true
        if (firstHextet in 0xfe80..0xfebf) return true // link-local fe80::/10
        if (firstHextet in 0xfc00..0xfdff) return true // unique-local fc00::/7
        // A syntactically plausible public IPv6 literal.
        if (lower.all { it in '0'..'9' || it in 'a'..'f' || it == ':' }) return false
        return true
    }
    return true // hostname / synthetic test address: cannot classify, token auth decides
}

private fun isPrivateIpv4(raw: String): Boolean? {
    val parts = raw.split('.')
    if (parts.size != 4) return null
    val octets = parts.map { it.toIntOrNull() ?: return null }
    if (octets.any { it !in 0..255 }) return null
    val (a, b) = octets[0] to octets[1]
    return a == 127 || a == 10 || (a == 172 && b in 16..31) ||
        (a == 192 && b == 168) || (a == 169 && b == 254) || a == 0
}

private suspend fun ApplicationCall.respondError(status: HttpStatusCode, code: String, message: String) {
    if (!response.isCommitted) {
        respond(status, ApiResponse<Unit>(data = null, error = ApiError(code, message)))
    }
}

private val RoutingContext.device: DeviceInfo
    get() = call.attributes[DeviceKey]

/** Repository calls are blocking (SQLite / file IO); keep them off the Netty event loop. */
private suspend fun <T> io(block: () -> T): T = withContext(Dispatchers.IO) { block() }

/** JSON request bodies are small control messages; cap them hard. */
private const val MAX_JSON_BODY_BYTES = 64 * 1024

private val lenientJson = Json { ignoreUnknownKeys = true }

/**
 * Reads a JSON body with a hard size cap: declared Content-Length is checked
 * before reading, and the stream itself is read with a limit so a lying or
 * absent length cannot make us buffer unbounded input. Oversize -> 413
 * (already committed; callers' error responses become no-ops), malformed ->
 * null for the caller's 400.
 */
private suspend fun <T> ApplicationCall.receiveJsonLimited(
    deserializer: DeserializationStrategy<T>,
    maxBytes: Int = MAX_JSON_BODY_BYTES,
): T? {
    val declared = request.contentLength()
    if (declared != null && declared > maxBytes) {
        respondError(HttpStatusCode.PayloadTooLarge, "payload_too_large", "请求体过大")
        return null
    }
    val bytes = readBodyLimited(maxBytes) ?: run {
        respondError(HttpStatusCode.PayloadTooLarge, "payload_too_large", "请求体过大")
        return null
    }
    if (bytes.isEmpty()) return null
    return runCatching {
        lenientJson.decodeFromString(deserializer, bytes.toString(Charsets.UTF_8))
    }.getOrNull()
}

/** Streamed body read capped at [maxBytes]; null when the body is longer. */
private suspend fun ApplicationCall.readBodyLimited(maxBytes: Int): ByteArray? {
    val channel = receiveChannel()
    val out = java.io.ByteArrayOutputStream()
    val buffer = ByteArray(8192)
    while (true) {
        val read = channel.readAvailable(buffer, 0, buffer.size)
        if (read < 0) break
        if (read == 0) {
            if (channel.isClosedForRead) break
            delay(1)
            continue
        }
        if (out.size() + read > maxBytes) return null
        out.write(buffer, 0, read)
    }
    return out.toByteArray()
}

/** True for loopback sources (never leaves this machine; a secure context). */
internal fun isLoopbackSource(remoteAddress: String?): Boolean {
    val raw = remoteAddress?.trim()?.substringBefore('%')?.trim('[', ']')?.lowercase()
        ?: return false
    return raw == "127.0.0.1" || raw.startsWith("127.") || raw == "::1" ||
        raw == "localhost"
}

/**
 * Exact favourite count without materialising the whole library: the
 * repository has no COUNT query, so page through favourites in bounded
 * batches (memory stays flat; rows visited is still O(favourites) until a
 * data-layer count exists).
 */
private fun countFavoritesPaged(repo: LibraryRepository): Int {
    var total = 0
    var offset = 0
    while (true) {
        val page = repo.assets(
            AssetFilter(favoriteOnly = true, limit = 500, offset = offset),
        )
        total += page.count { it.status == "active" }
        if (page.size < 500) return total
        offset += page.size
    }
}

/** One-time HTTP->HTTPS migration ticket, bound to device + source address. */
internal data class MigrationTicket(
    val deviceId: Long,
    val expiresAtMs: Long,
    val sourceIp: String?,
)

/**
 * Ticket redemption rules: unexpired, same source address that requested it,
 * and HTTPS only — loopback excepted because it never leaves this machine
 * (and is a secure context in browsers). A LAN HTTP redemption is refused.
 */
internal fun migrationTicketRedeemable(
    ticket: MigrationTicket?,
    sourceIp: String?,
    secureRequest: Boolean,
    nowMs: Long = System.currentTimeMillis(),
): Boolean =
    ticket != null &&
        ticket.expiresAtMs > nowMs &&
        (secureRequest || isLoopbackSource(sourceIp)) &&
        ticket.sourceIp == sourceIp

// ---------------------------------------------------------------------------
// Routing module (kept separate from the socket so tests can drive it with
// Ktor testApplication without opening a real port).
// ---------------------------------------------------------------------------

/** QR code as inline SVG (zxing matrix -> path), for TV play links. */
internal fun qrSvg(content: String, size: Int = 256): String {
    val matrix = com.google.zxing.qrcode.QRCodeWriter()
        .encode(content, com.google.zxing.BarcodeFormat.QR_CODE, 0, 0)
    val w = matrix.width
    val h = matrix.height
    val path = StringBuilder()
    for (y in 0 until h) {
        var x = 0
        while (x < w) {
            if (matrix[x, y]) {
                var run = 1
                while (x + run < w && matrix[x + run, y]) run++
                path.append("M$x ${y}h${run}v1h-${run}z")
                x += run
            } else x++
        }
    }
    return "<svg xmlns='http://www.w3.org/2000/svg' viewBox='0 0 $w $h' " +
        "width='$size' height='$size' shape-rendering='crispEdges'>" +
        "<rect width='$w' height='$h' fill='#fff'/>" +
        "<path d='$path' fill='#000'/></svg>"
}

/** Live listener facts shared with the routing module (URLs, certificate). */
class LanRuntimeInfo {
    @Volatile var httpPort: Int = 0
    @Volatile var httpsPort: Int = 0
    @Volatile var lanAddress: String? = null
    @Volatile var cert: TlsMaterial? = null

    fun httpsBaseUrl(): String? =
        lanAddress?.takeIf { httpsPort > 0 }?.let { "https://$it:$httpsPort" }
    fun httpBaseUrl(): String? =
        lanAddress?.takeIf { httpPort > 0 }?.let { "http://$it:$httpPort" }
}

fun Application.reelisleModule(
    repo: LibraryRepository,
    transcode: TranscodeService,
    runtime: LanRuntimeInfo = LanRuntimeInfo(),
    uploads: UploadService = UploadService(repo.dataDir),
    cast: CastService = CastService(),
) {
    install(ContentNegotiation) {
        json(
            Json {
                ignoreUnknownKeys = true
                encodeDefaults = true
                explicitNulls = true
            },
        )
    }
    install(SSE)

    // Failed pairing attempts per source, for the spec 7.3 rate limit.
    val pairFailures = ConcurrentHashMap<String, MutableList<Long>>()
    // One-time HTTP->HTTPS migration tickets: ticket -> bound device/source.
    val migrationTickets = ConcurrentHashMap<String, MigrationTicket>()

    /** Prunes expired pairing-failure records so the map cannot grow forever. */
    fun cleanupPairFailures(now: Long) {
        pairFailures.entries.removeIf { (_, failures) ->
            synchronized(failures) {
                failures.removeAll { now - it > 5 * 60_000 }
                failures.isEmpty()
            }
        }
        // Hard cap against source-address churn.
        if (pairFailures.size > 1024) {
            pairFailures.keys.take(pairFailures.size - 1024)
                .forEach { pairFailures.remove(it) }
        }
    }

    // Auth gate: everything under /api/v1 except POST /api/v1/pair needs a valid
    // device token. Runs before routing so SSE is gated before it starts streaming,
    // and unauthenticated responses reveal nothing about the library.
    intercept(ApplicationCallPipeline.Call) {
        val path = call.request.local.uri.substringBefore('?')
        if (path != "/api/v1" && !path.startsWith("/api/v1/")) return@intercept
        if (!isPrivateOrUnparseableSource(call.request.local.remoteAddress)) {
            call.respondError(HttpStatusCode.Forbidden, "forbidden_source", "仅允许局域网访问")
            finish()
            return@intercept
        }
        if (path == "/api/v1/pair" && call.request.local.method.value == "POST") return@intercept
        if (path == "/api/v1/server-info" && call.request.local.method.value == "GET") return@intercept
        val token = call.requestToken()
        val device = token?.let { runCatching { io { repo.deviceByToken(it) } }.getOrNull() }
        if (device == null || device.revoked) {
            call.respondError(HttpStatusCode.Unauthorized, "unauthorized", "未配对或令牌无效")
            finish()
            return@intercept
        }
        call.attributes.put(DeviceKey, device)
        // Browse permission off: only summary/events/self/migration stay reachable
        // so the phone can show why it cannot browse. Checked per request against
        // the DB, so desktop permission changes apply immediately.
        if (!device.canBrowse && !path.startsWith("/api/v1/uploads") && path !in setOf(
                "/api/v1/library/summary",
                "/api/v1/device/self", "/api/v1/migration-ticket",
            )
        ) {
            call.respondError(HttpStatusCode.Forbidden, "browse_not_allowed", "该设备的浏览权限已被电脑关闭")
            finish()
            return@intercept
        }
        // Heal the media cookie when a client authenticates by header but has no
        // (or a stale) cookie, so <img>/<video>/EventSource keep working.
        if (call.bearerToken() != null && token != null &&
            call.request.cookies[TOKEN_COOKIE] != encodeCookieToken(token)
        ) {
            call.setTokenCookie(token)
        }
    }

    routing {
        // ---- Pairing ----------------------------------------------------
        post("/api/v1/pair") {
            val source = call.request.local.remoteAddress ?: "unknown"
            val now = System.currentTimeMillis()
            cleanupPairFailures(now)
            val failures = pairFailures.computeIfAbsent(source) { mutableListOf() }
            if (synchronized(failures) { failures.size } >= 20) {
                call.respondError(HttpStatusCode.TooManyRequests, "pair_rate_limited", "配对尝试过多，请稍后再试")
                return@post
            }
            val request = call.receiveJsonLimited(PairRequest.serializer())
            if (call.response.isCommitted) return@post // 413 already sent
            // Migration ticket: same device entry and permissions, token rotated,
            // so moving from the HTTP origin to HTTPS needs no re-pairing.
            // Redeemable only over HTTPS (loopback excepted: it never leaves
            // this machine), only from the source that requested it, and any
            // redemption attempt consumes it.
            val ticket = request?.ticket?.trim()?.takeIf { it.isNotEmpty() }
            if (ticket != null) {
                val entry = migrationTickets.remove(ticket)
                val valid = migrationTicketRedeemable(
                    entry, source, call.isSecureRequest(),
                )
                val rotated = if (valid) {
                    runCatching { io { repo.rotateDeviceToken(entry!!.deviceId) } }.getOrNull()
                } else null
                if (rotated == null) {
                    synchronized(failures) { failures.add(now) }
                    call.respondError(HttpStatusCode.Unauthorized, "ticket_invalid", "迁移票据无效或已过期，请重新扫码配对")
                    return@post
                }
                pairFailures.remove(source)
                call.setTokenCookie(rotated.token)
                call.respond(HttpStatusCode.OK, ApiResponse(data = PairResponse(rotated.token, rotated.device)))
                return@post
            }
            val code = request?.code?.trim().orEmpty()
            val deviceName = request?.deviceName?.trim()?.takeIf { it.isNotEmpty() }
                ?: request?.name?.trim()?.takeIf { it.isNotEmpty() }
                ?: "手机"
            val result = if (code.isEmpty()) null else runCatching {
                io { repo.pair(code, deviceName, call.request.headers[HttpHeaders.UserAgent]) }
            }.getOrNull()
            if (result == null) {
                synchronized(failures) { failures.add(now) }
                call.respondError(HttpStatusCode.Unauthorized, "pair_failed", "配对码无效或已过期")
                return@post
            }
            pairFailures.remove(source)
            call.setTokenCookie(result.token)
            call.respond(HttpStatusCode.OK, ApiResponse(data = PairResponse(result.token, result.device)))
        }

        // Unauthenticated, reveals only LAN URLs + the public cert fingerprint.
        get("/api/v1/server-info") {
            call.respond(
                ApiResponse(
                    data = ServerInfoDto(
                        httpsUrl = runtime.httpsBaseUrl(),
                        httpUrl = runtime.httpBaseUrl(),
                        certFingerprint = runtime.cert?.info?.fingerprintSha256,
                        certNotAfterMs = runtime.cert?.info?.notAfterMs,
                    ),
                ),
            )
        }

        // Authenticated device asks for a one-time ticket to move to HTTPS.
        post("/api/v1/migration-ticket") {
            val ticketBytes = ByteArray(24).also { java.security.SecureRandom().nextBytes(it) }
            val ticket = Base64.getUrlEncoder().withoutPadding().encodeToString(ticketBytes)
            val expiresAt = System.currentTimeMillis() + 5 * 60_000
            // A fresh ticket invalidates this device's older ones, and expired
            // tickets are swept so the map cannot accumulate.
            val nowMs = System.currentTimeMillis()
            migrationTickets.entries.removeIf {
                it.value.deviceId == device.id || it.value.expiresAtMs <= nowMs
            }
            migrationTickets[ticket] = MigrationTicket(
                deviceId = device.id,
                expiresAtMs = expiresAt,
                sourceIp = call.request.local.remoteAddress ?: "unknown",
            )
            call.respond(
                ApiResponse(
                    data = MigrationTicketDto(
                        ticket = ticket,
                        httpsUrl = runtime.httpsBaseUrl()?.let { "$it/?ticket=$ticket" },
                        expiresAtMs = expiresAt,
                    ),
                ),
            )
        }

        delete("/api/v1/device/self") {
            val currentDevice = device
            runCatching { io { repo.revokeDevice(currentDevice.id) } }
            // Revocation also drops the device's upload sessions, queued
            // transcodes and outstanding migration tickets.
            runCatching { io { uploads.abortAllForDevice(currentDevice.id) } }
            runCatching { transcode.cancelJobsForDevice(currentDevice.id) }
            migrationTickets.entries.removeIf { it.value.deviceId == currentDevice.id }
            call.clearTokenCookie()
            call.respond(ApiResponse(data = RevokeSelfDto(revoked = true, deviceId = currentDevice.id)))
        }

        // ---- Library ----------------------------------------------------
        get("/api/v1/library/summary") {
            val currentDevice = device
            // Browse permission off: summary stays reachable so the phone can
            // explain itself, but it must not leak counts or recent assets.
            val browse = currentDevice.canBrowse
            val total = if (browse) io { repo.assetCount() } else 0
            val favoriteCount = if (!browse) 0 else runCatching {
                io {
                    // COUNT via the repository when it provides one; bounded
                    // paging as the fallback (see countFavoritesPaged).
                    runCatching {
                        repo.assetsTotal(AssetFilter(favoriteOnly = true))
                    }.getOrElse { countFavoritesPaged(repo) }
                }
            }.getOrDefault(0)
            val recent = if (!browse) emptyList() else runCatching {
                io {
                    repo.assets(AssetFilter(limit = 20))
                        .filter { it.status == "active" }.map { it.toDto() }
                }
            }.getOrDefault(emptyList())
            val rootCount = if (!browse) 0 else
                runCatching { io { repo.roots().size } }.getOrDefault(0)
            val tagCount = if (!browse) 0 else
                runCatching { io { repo.tags().size } }.getOrDefault(0)
            call.respond(
                ApiResponse(
                    data = SummaryDto(
                        total = total, assetCount = total, favoriteCount = favoriteCount,
                        rootCount = rootCount, tagCount = tagCount,
                        canDelete = currentDevice.canDelete, device = currentDevice, recent = recent,
                        canBrowse = currentDevice.canBrowse,
                        canUpload = currentDevice.canUpload,
                        uploadInboxLabel = if (!browse && !currentDevice.canUpload) null
                        else runCatching {
                            UploadInbox.label(repo, UploadInbox.resolve(repo))
                        }.getOrNull(),
                        maxUploadBytes = uploads.maxBytes,
                        secure = call.isSecureRequest(),
                        httpsUrl = runtime.httpsBaseUrl(),
                        httpUrl = runtime.httpBaseUrl(),
                        certFingerprint = runtime.cert?.info?.fingerprintSha256,
                    ),
                ),
            )
        }

        get("/api/v1/assets") {
            val params = call.request.queryParameters
            val limit = (params["limit"]?.toIntOrNull() ?: 100).coerceIn(1, 500)
            // Cursor paging is implemented as an offset cursor for now: `cursor`
            // carries the next offset (see nextOffset). Spec 7.2 prefers cursors
            // to avoid skips under concurrent inserts; offset is the interim form.
            val offset = (params["offset"]?.toIntOrNull()
                ?: params["cursor"]?.toIntOrNull() ?: 0).coerceAtLeast(0)
            val smartFolderId = params["smartFolderId"]?.toLongOrNull()
            val page: List<Asset> = if (smartFolderId != null) {
                io { repo.smartFolderAssets(smartFolderId, limit + 1, offset) }
            } else {
                // Same search syntax as desktop: tag:/rating:/type:/date:/
                // color:/album:/size:/folder: plus plain keywords. Explicit
                // query parameters below override syntax conditions.
                val parsed = SearchSyntax.parse(params["query"]?.trim().orEmpty())
                val syntax = parsed.filter
                val filter = AssetFilter(
                    query = syntax.query,
                    mediaType = (params["type"] ?: params["mediaType"])?.trim()?.takeIf { it.isNotEmpty() }
                        ?: syntax.mediaType,
                    favoriteOnly = params["favorite"]?.lowercase() in setOf("true", "1", "yes") ||
                        syntax.favoriteOnly,
                    minRating = params["minRating"]?.toIntOrNull()
                        ?: params["rating"]?.toIntOrNull() ?: syntax.minRating,
                    maxRating = syntax.maxRating,
                    tag = params["tag"]?.trim()?.takeIf { it.isNotEmpty() } ?: syntax.tag,
                    tagsAll = syntax.tagsAll, tagsAny = syntax.tagsAny, tagsNone = syntax.tagsNone,
                    rootId = params["rootId"]?.toLongOrNull() ?: syntax.rootId,
                    albumId = params["albumId"]?.toLongOrNull() ?: syntax.albumId,
                    albumName = syntax.albumName,
                    colorLabel = params["colorLabel"]?.trim()?.takeIf { it.isNotEmpty() }
                        ?: syntax.colorLabel,
                    ext = syntax.ext,
                    minSizeBytes = syntax.minSizeBytes, maxSizeBytes = syntax.maxSizeBytes,
                    takenFromMs = syntax.takenFromMs, takenToMs = syntax.takenToMs,
                    folderPrefix = syntax.folderPrefix,
                    sort = params["sort"]?.trim()?.takeIf { it.isNotEmpty() } ?: "added_desc",
                    limit = limit + 1,
                    offset = offset,
                )
                io { repo.assets(filter) }
            }
            // Trashed/missing assets are invisible on LAN, whichever query
            // produced the page (smart folders may include them).
            val activePage = page.filter { it.status == "active" }
            val hasMore = page.size > limit
            val items = activePage.take(limit).map { it.toDto() }
            // Advance by rows actually consumed from the raw page, so a
            // non-active row inside the page can never rewind the offset
            // and duplicate items on the next page.
            var consumed = 0
            var taken = 0
            for (row in page) {
                if (taken >= limit) break
                consumed++
                if (row.status == "active") taken++
            }
            call.respond(
                ApiResponse(
                    data = AssetListDto(
                        items = items, limit = limit, offset = offset,
                        hasMore = hasMore,
                        nextOffset = if (hasMore) offset + consumed else null,
                    ),
                ),
            )
        }

        get("/api/v1/assets/{id}") {
            val asset = call.assetOr404(repo) ?: return@get
            val meta = runCatching { io { repo.assetMeta(asset.id) } }.getOrNull()
            val albumNames = runCatching {
                io {
                    val ids = repo.albumIdsForAsset(asset.id).toSet()
                    repo.albums().filter { it.id in ids }.map { it.name }
                }
            }.getOrDefault(emptyList())
            call.respond(ApiResponse(data = asset.toDetailDto(meta, albumNames)))
        }

        get("/api/v1/folders") {
            val roots = io { repo.roots() }.map {
                RootDto(it.id, it.displayName, it.pinned, it.status, it.lastScanAt, it.assetCount)
            }
            val folders = runCatching {
                io { repo.folderCounts() }.entries
                    .sortedBy { it.key }
                    .map { FolderCountDto(it.key, it.value) }
            }.getOrDefault(emptyList())
            call.respond(ApiResponse(data = FoldersDto(items = roots, roots = roots, folders = folders)))
        }

        get("/api/v1/tags") {
            val tags = io { repo.tags() }
            call.respond(ApiResponse(data = TagsDto(items = tags, tags = tags)))
        }

        get("/api/v1/smart-folders") {
            val folders = io { repo.smartFolders() }.map { SmartFolderDto(it.id, it.name) }
            call.respond(ApiResponse(data = SmartFoldersDto(items = folders, smartFolders = folders)))
        }

        get("/api/v1/albums") {
            // Browse-gated by the auth interceptor: album names never leak
            // to a device without browse permission.
            val albums = io { repo.albums() }.map {
                AlbumDto(it.id, it.name, it.description, it.count, it.coverAssetId)
            }
            call.respond(ApiResponse(data = AlbumsDto(items = albums, albums = albums)))
        }

        // ---- Media bytes --------------------------------------------------
        get("/api/v1/assets/{id}/thumb") {
            val asset = call.assetOr404(repo) ?: return@get
            val size = if ((call.request.queryParameters["size"]?.toIntOrNull() ?: 256) <= 256) 256 else 512
            val path = runCatching { io { repo.thumbnailPath(asset, size) } }.getOrNull()
            call.respondImageFileOrPlaceholder(path, cacheSeconds = 3600)
        }

        get("/api/v1/assets/{id}/preview") {
            val asset = call.assetOr404(repo) ?: return@get
            // Bounded preview (offline favourites cache): never serve the
            // multi-MB original into a cache that promises previews only.
            if (call.request.queryParameters["max"] != null) {
                val bounded = runCatching { io { repo.thumbnailPath(asset, 512) } }.getOrNull()
                call.respondImageFileOrPlaceholder(bounded, cacheSeconds = 3600)
                return@get
            }
            val preview = runCatching { io { repo.previewPath(asset) } }.getOrNull()
            if (preview != null && Files.isRegularFile(preview)) {
                call.respondImageFileOrPlaceholder(preview, cacheSeconds = 3600)
            } else if (asset.mediaType != "video" && isBrowserImageExt(asset.ext)) {
                // No generated preview needed: the original is directly displayable.
                call.respondImageFileOrPlaceholder(
                    Paths.get(asset.absolutePath).takeIf { Files.isRegularFile(it) },
                    cacheSeconds = 3600,
                )
            } else {
                call.respondImageFileOrPlaceholder(null, cacheSeconds = 60)
            }
        }

        get("/api/v1/assets/{id}/stream") {
            val asset = call.assetOr404(repo) ?: return@get
            val transcoded = call.request.queryParameters["transcoded"]?.lowercase() in setOf("1", "true", "yes")
            val preset = TranscodePreset.fromId(call.request.queryParameters["preset"])
            if (transcoded && !transcode.isCached(asset, preset)) {
                call.respondError(HttpStatusCode.NotFound, "not_found", "转码文件不存在或已失效")
                return@get
            }
            val file = if (transcoded) transcode.cachedFile(asset.id, preset)
                else Paths.get(asset.absolutePath)
            if (!Files.isRegularFile(file)) {
                call.respondError(
                    HttpStatusCode.NotFound, "not_found",
                    if (transcoded) "转码文件不存在" else "文件不存在",
                )
                return@get
            }
            val contentType = if (transcoded) ContentType.Video.MP4 else contentTypeFor(asset.ext)
            call.respondFileRange(file, contentType)
        }

        // ---- Organisation -------------------------------------------------
        put("/api/v1/assets/{id}/tags") {
            val asset = call.assetOr404(repo) ?: return@put
            val request = call.receiveJsonLimited(TagsRequest.serializer())
            if (request == null) {
                call.respondError(HttpStatusCode.BadRequest, "bad_request", "请求体无效")
                return@put
            }
            val add = request.add.map { it.trim() }.filter { it.isNotEmpty() }
            val remove = request.remove.map { it.trim() }.filter { it.isNotEmpty() }
            val updated = runCatching {
                io {
                    repo.setTags(listOf(asset.id), add, remove, actor = "device:${device.id}")
                    repo.asset(asset.id)
                }
            }.getOrElse {
                call.respondError(HttpStatusCode.InternalServerError, "internal", "更新标签失败")
                return@put
            }
            call.respond(ApiResponse(data = (updated ?: asset).toDto()))
        }

        put("/api/v1/assets/{id}/favorite") {
            val asset = call.assetOr404(repo) ?: return@put
            val request = call.receiveJsonLimited(FavoriteRequest.serializer())
            val favorite = request?.favorite
            if (favorite == null) {
                call.respondError(HttpStatusCode.BadRequest, "bad_request", "缺少 favorite 字段")
                return@put
            }
            val updated = runCatching {
                io {
                    repo.setFavorite(listOf(asset.id), favorite, actor = "device:${device.id}")
                    repo.asset(asset.id)
                }
            }.getOrElse {
                call.respondError(HttpStatusCode.InternalServerError, "internal", "更新收藏失败")
                return@put
            }
            call.respond(ApiResponse(data = (updated ?: asset.copy(favorite = favorite)).toDto()))
        }

        // Rating / colour label: index-only changes, synced to desktop via SSE
        // (repo bumps AssetUpdated through LibraryChanged). Same validation as
        // the desktop colour palette.
        put("/api/v1/assets/{id}/rating") {
            val asset = call.assetOr404(repo) ?: return@put
            val request = call.receiveJsonLimited(RatingRequest.serializer())
            val rating = request?.rating
            if (rating == null || rating !in 0..5) {
                call.respondError(HttpStatusCode.BadRequest, "bad_request", "评分需为 0–5")
                return@put
            }
            val updated = runCatching {
                io {
                    repo.setRating(listOf(asset.id), rating, actor = "device:${device.id}")
                    repo.asset(asset.id)
                }
            }.getOrElse {
                call.respondError(HttpStatusCode.InternalServerError, "internal", "更新评分失败")
                return@put
            }
            call.respond(ApiResponse(data = (updated ?: asset.copy(rating = rating)).toDto()))
        }

        put("/api/v1/assets/{id}/color") {
            val asset = call.assetOr404(repo) ?: return@put
            val request = call.receiveJsonLimited(ColorRequest.serializer())
            if (request == null) {
                call.respondError(HttpStatusCode.BadRequest, "bad_request", "请求体无效")
                return@put
            }
            val color = request.colorLabel?.trim()?.takeIf { it.isNotEmpty() }
            if (color != null && color !in COLOR_LABELS) {
                call.respondError(HttpStatusCode.BadRequest, "bad_request", "颜色标记无效")
                return@put
            }
            val updated = runCatching {
                io {
                    repo.setColorLabel(listOf(asset.id), color, actor = "device:${device.id}")
                    repo.asset(asset.id)
                }
            }.getOrElse {
                call.respondError(HttpStatusCode.InternalServerError, "internal", "更新颜色标记失败")
                return@put
            }
            call.respond(ApiResponse(data = (updated ?: asset.copy(colorLabel = color)).toDto()))
        }

        // Caption editing is index-only metadata, same permission level as
        // tags/rating/colour (browse). Delete/upload stay separate.
        put("/api/v1/assets/{id}/caption") {
            val asset = call.assetOr404(repo) ?: return@put
            val request = call.receiveJsonLimited(CaptionRequest.serializer())
            if (request == null) {
                call.respondError(HttpStatusCode.BadRequest, "bad_request", "请求体无效")
                return@put
            }
            val caption = request.caption?.trim()?.takeIf { it.isNotEmpty() }
            if (caption != null && caption.length > 2000) {
                call.respondError(HttpStatusCode.BadRequest, "bad_request", "说明文字过长")
                return@put
            }
            val updated = runCatching {
                io {
                    repo.setCaption(listOf(asset.id), caption, actor = "device:${device.id}")
                    repo.asset(asset.id)
                }
            }.getOrElse {
                call.respondError(HttpStatusCode.InternalServerError, "internal", "更新说明失败")
                return@put
            }
            call.respond(ApiResponse(data = (updated ?: asset.copy(caption = caption)).toDto()))
        }

        delete("/api/v1/assets/{id}") {
            val currentDevice = device
            if (!currentDevice.canDelete) {
                call.respondError(HttpStatusCode.Forbidden, "delete_not_allowed", "该设备未开启删除权限")
                return@delete
            }
            val asset = call.assetOr404(repo) ?: return@delete
            val operation = runCatching {
                io { repo.trashAssets(listOf(asset.id), actor = "device:${currentDevice.id}") }
            }.getOrElse {
                call.respondError(HttpStatusCode.InternalServerError, "internal", "删除失败")
                return@delete
            }
            // Trashed assets must stop being served in every form.
            runCatching { transcode.purgeAsset(asset.id) }
            cast.revokeLinksForAsset(asset.id)
            call.respond(ApiResponse(data = DeleteAssetDto(deleted = true, id = asset.id, operation = operation)))
        }

        // ---- Phone upload (chunked, resumable; permission default off) ------
        post("/api/v1/uploads") {
            if (!device.canUpload) {
                call.respondError(HttpStatusCode.Forbidden, "upload_not_allowed", "该设备未开启上传权限，请在电脑「局域网」页开启")
                return@post
            }
            val request = call.receiveJsonLimited(UploadCreateRequest.serializer())
            if (request == null) {
                call.respondError(HttpStatusCode.BadRequest, "bad_request", "请求体无效")
                return@post
            }
            val session = runCatching {
                io { uploads.create(device.id, request.fileName, request.sizeBytes, request.sha256) }
            }.getOrElse { e ->
                call.respondError(
                    HttpStatusCode.BadRequest, "upload_rejected",
                    (e as? UploadException)?.message ?: "无法创建上传",
                )
                return@post
            }
            val label = runCatching { io { UploadInbox.label(repo, UploadInbox.resolve(repo)) } }
                .getOrNull()
            call.respond(
                HttpStatusCode.Created,
                ApiResponse(data = session.toDto(label, uploads.maxBytes)),
            )
        }

        get("/api/v1/uploads/{id}") {
            if (!device.canUpload) {
                call.respondError(HttpStatusCode.Forbidden, "upload_not_allowed", "该设备未开启上传权限")
                return@get
            }
            val session = io { uploads.session(call.parameters["id"].orEmpty(), device.id) }
            if (session == null) {
                call.respondError(HttpStatusCode.NotFound, "not_found", "上传会话不存在或已过期")
                return@get
            }
            call.respond(ApiResponse(data = session.toDto(null, uploads.maxBytes)))
        }

        put("/api/v1/uploads/{id}/chunks/{index}") {
            if (!device.canUpload) {
                call.respondError(HttpStatusCode.Forbidden, "upload_not_allowed", "该设备未开启上传权限")
                return@put
            }
            val index = call.parameters["index"]?.toIntOrNull()
            if (index == null) {
                call.respondError(HttpStatusCode.BadRequest, "bad_request", "分片序号无效")
                return@put
            }
            // Never buffer an unbounded body: declared length first, then a
            // streamed read capped at one chunk.
            val declared = call.request.contentLength()
            if (declared != null && declared > uploads.chunkSize) {
                call.respondError(HttpStatusCode.PayloadTooLarge, "payload_too_large", "分片过大")
                return@put
            }
            val bytes = call.readBodyLimited(uploads.chunkSize)
            if (bytes == null) {
                call.respondError(HttpStatusCode.PayloadTooLarge, "payload_too_large", "分片过大")
                return@put
            }
            val chunkSha = call.request.headers["X-Chunk-Sha256"]
            val session = runCatching {
                io {
                    uploads.putChunk(
                        call.parameters["id"].orEmpty(), device.id, index, bytes, chunkSha,
                    )
                }
            }.getOrElse { e ->
                call.respondError(
                    HttpStatusCode.BadRequest, "upload_rejected",
                    (e as? UploadException)?.message ?: "分片保存失败",
                )
                return@put
            }
            call.respond(ApiResponse(data = session.toDto(null, uploads.maxBytes)))
        }

        post("/api/v1/uploads/{id}/complete") {
            if (!device.canUpload) {
                call.respondError(HttpStatusCode.Forbidden, "upload_not_allowed", "该设备未开启上传权限")
                return@post
            }
            val uploadId = call.parameters["id"].orEmpty()
            // Once the file has moved into the inbox the upload has succeeded;
            // indexing/lookup trouble afterwards must not report a fake
            // failure (the phone would re-upload and duplicate the file).
            val moved = runCatching {
                io {
                    val inbox = UploadInbox.resolve(repo)
                    inbox to uploads.complete(uploadId, device.id, inbox)
                }
            }.getOrElse { e ->
                call.respondError(
                    HttpStatusCode.BadRequest, "upload_rejected",
                    (e as? UploadException)?.message ?: "上传完成处理失败",
                )
                return@post
            }
            val (inbox, result) = moved
            val label = runCatching { io { UploadInbox.label(repo, inbox) } }
                .getOrElse { inbox.fileName?.toString() ?: "Inbox" }
            val asset = runCatching {
                io {
                    val root = UploadInbox.ensureIndexed(repo, inbox)
                    val rel = java.nio.file.Path.of(root.absPath).toAbsolutePath().normalize()
                        .relativize(result.savedPath.toAbsolutePath().normalize())
                        .toString().replace('\\', '/')
                    // Precise lookup by root-relative path, paged so a large
                    // library cannot hide the just-uploaded asset.
                    var found: Asset? = null
                    var offset = 0
                    while (found == null) {
                        val page = repo.assets(
                            AssetFilter(rootId = root.id, limit = 500, offset = offset),
                        )
                        found = page.firstOrNull { it.relPath == rel && it.status == "active" }
                        if (page.size < 500) break
                        offset += page.size
                    }
                    found
                }
            }.getOrNull()
            call.respond(
                ApiResponse(
                    data = UploadCompleteDto(
                        fileName = result.fileName,
                        savedTo = "$label/${result.fileName}",
                        sizeBytes = result.sizeBytes,
                        asset = asset?.toDto(),
                    ),
                ),
            )
        }

        delete("/api/v1/uploads/{id}") {
            val uploadId = call.parameters["id"].orEmpty()
            if (!UploadService.isValidUploadId(uploadId)) {
                call.respondError(HttpStatusCode.BadRequest, "bad_request", "上传会话 id 无效")
                return@delete
            }
            val aborted = io { uploads.abort(uploadId, device.id) }
            if (!aborted) {
                // Unknown or another device's session: same answer either way.
                call.respondError(HttpStatusCode.NotFound, "not_found", "上传会话不存在")
                return@delete
            }
            call.respond(ApiResponse(data = RevokeSelfDto(revoked = true, deviceId = device.id)))
        }

        // ---- Transcode ------------------------------------------------------
        post("/api/v1/assets/{id}/transcode") {
            val asset = call.assetOr404(repo) ?: return@post
            if (asset.mediaType != "video") {
                call.respondError(HttpStatusCode.BadRequest, "not_video", "仅视频可转码")
                return@post
            }
            val request = call.receiveJsonLimited(TranscodeRequest.serializer())
            if (call.response.isCommitted) return@post // 413 already sent
            val preset = TranscodePreset.fromId(request?.preset)
            if (!transcode.isCached(asset, preset) &&
                !Files.isRegularFile(Paths.get(asset.absolutePath))
            ) {
                call.respondError(HttpStatusCode.NotFound, "not_found", "文件不存在")
                return@post
            }
            val job = runCatching { transcode.start(asset, preset, device.id) }
                .getOrElse { e ->
                    call.respondError(
                        HttpStatusCode.TooManyRequests, "transcode_queue_full",
                        e.message ?: "转码队列已满",
                    )
                    return@post
                }
            call.respond(
                if (job.done) HttpStatusCode.OK else HttpStatusCode.Accepted,
                ApiResponse(data = job.toDto()),
            )
        }

        get("/api/v1/transcode") {
            // Only this device's jobs; other devices'/desktop jobs stay hidden.
            call.respond(
                ApiResponse(data = TranscodeListDto(transcode.jobsForDevice(device.id))),
            )
        }

        get("/api/v1/transcode/{jobId}") {
            val jobId = call.parameters["jobId"].orEmpty()
            val job = transcode.jobForDevice(jobId, device.id)
            if (job == null) {
                call.respondError(HttpStatusCode.NotFound, "not_found", "转码任务不存在")
                return@get
            }
            call.respond(ApiResponse(data = job.toDto()))
        }

        post("/api/v1/transcode/{jobId}/{action}") {
            val jobId = call.parameters["jobId"].orEmpty()
            val action = call.parameters["action"].orEmpty()
            if (action !in setOf("pause", "resume", "cancel", "retry")) {
                call.respondError(HttpStatusCode.BadRequest, "bad_request", "操作无效")
                return@post
            }
            val job = transcode.controlForDevice(jobId, action, device.id)
            if (job == null) {
                call.respondError(HttpStatusCode.NotFound, "not_found", "转码任务不存在")
                return@post
            }
            call.respond(ApiResponse(data = job.toDto()))
        }

        // ---- Cast: DLNA push + TV-browser play link fallback ----------------
        get("/api/v1/cast/devices") {
            val force = call.request.queryParameters["force"] in setOf("1", "true")
            val devices = io { cast.discover(force = force) }
            call.respond(
                ApiResponse(
                    data = CastDevicesDto(
                        items = devices.map { it.toDto() },
                        note = "DLNA 电视可直接推送播放。Chromecast 原生投屏未实现" +
                            "（需 Google Cast 生态），非 DLNA 电视请用下方播放链接二维码" +
                            "在电视浏览器打开——那不是原生投屏。",
                    ),
                ),
            )
        }

        post("/api/v1/cast/play") {
            val request = call.receiveJsonLimited(CastPlayRequest.serializer())
            if (request == null) {
                call.respondError(HttpStatusCode.BadRequest, "bad_request", "请求体无效")
                return@post
            }
            val asset = io { repo.asset(request.assetId) }
            if (asset == null || asset.status != "active") {
                call.respondError(HttpStatusCode.NotFound, "not_found", "素材不存在")
                return@post
            }
            val httpBase = runtime.httpBaseUrl()
            if (httpBase == null) {
                call.respondError(HttpStatusCode.ServiceUnavailable, "no_lan", "未获取到局域网地址")
                return@post
            }
            val preset = TranscodePreset.fromId(request.preset)
            val useTranscoded = asset.mediaType == "video" && transcode.isCached(asset, preset)
            val presetNote = if (asset.mediaType == "video" && !useTranscoded) {
                "（所选「${preset.label}」档未转码缓存，已推送原文件；电视不支持时请先转码）"
            } else ""
            val link = cast.createLink(asset.id, if (useTranscoded) preset.id else null)
            val mediaUrl = "$httpBase/cast/stream/${asset.id}?t=${link.token}" +
                (if (useTranscoded) "&preset=${preset.id}" else "")
            val mime = if (useTranscoded) "video/mp4" else contentTypeFor(asset.ext).toString()
            val result = io {
                val device = cast.deviceById(request.deviceId)
                    ?: return@io CastResultDto(false, "未找到该 DLNA 设备，请重新发现")
                val ok = cast.play(device, mediaUrl, asset.fileName, mime)
                CastResultDto(
                    ok,
                    if (ok) "已推送到「${device.name}」播放$presetNote"
                    else "推送失败：电视拒绝或不支持该格式，可先转码均衡档再投，或用播放链接",
                )
            }
            // A failed push must not leave a live play token behind.
            if (!result.ok) cast.revokeLink(link.token)
            call.respond(ApiResponse(data = result))
        }

        post("/api/v1/cast/stop") {
            val request = call.receiveJsonLimited(CastStopRequest.serializer())
            val result = io {
                val device = request?.deviceId?.let { cast.deviceById(it) }
                if (device == null) {
                    CastResultDto(false, "未找到该 DLNA 设备，停止未送达")
                } else {
                    val stopped = cast.stop(device)
                    CastResultDto(
                        stopped,
                        if (stopped) "已停止电视播放"
                        else "停止失败：电视未响应或已断开，播放可能仍在继续",
                    )
                }
            }
            call.respond(ApiResponse(data = result))
        }

        post("/api/v1/cast/link") {
            val request = call.receiveJsonLimited(CastLinkRequest.serializer())
            val asset = request?.let { io { repo.asset(it.assetId) } }
            if (request == null || asset == null || asset.status != "active") {
                call.respondError(HttpStatusCode.NotFound, "not_found", "素材不存在")
                return@post
            }
            val httpBase = runtime.httpBaseUrl()
            if (httpBase == null) {
                call.respondError(HttpStatusCode.ServiceUnavailable, "no_lan", "未获取到局域网地址")
                return@post
            }
            val preset = TranscodePreset.fromId(request.preset)
            val useTranscoded = asset.mediaType == "video" && transcode.isCached(asset, preset)
            val presetNote = if (asset.mediaType == "video" && !useTranscoded) {
                "所选「${preset.label}」档未转码缓存，链接将播放原文件，电视浏览器不支持时请先转码。"
            } else ""
            val link = cast.createLink(asset.id, if (useTranscoded) preset.id else null)
            call.respond(
                ApiResponse(
                    data = CastLinkDto(
                        url = "$httpBase/play/${link.token}",
                        qrUrl = "/api/v1/cast/link/${link.token}/qr.svg",
                        expiresAtMs = link.expiresAtMs,
                        note = "局域网播放链接（非原生投屏）：用电视浏览器扫码或输入链接打开，" +
                            "链接 4 小时内有效、仅能播放这一件素材。" + presetNote,
                    ),
                ),
            )
        }

        get("/api/v1/cast/link/{token}/qr.svg") {
            val token = call.parameters["token"].orEmpty()
            val link = cast.resolveLink(token)
            val httpBase = runtime.httpBaseUrl()
            if (link == null || httpBase == null) {
                call.respondError(HttpStatusCode.NotFound, "not_found", "链接不存在或已过期")
                return@get
            }
            call.response.header("X-Content-Type-Options", "nosniff")
            call.response.header("Content-Security-Policy", "sandbox")
            call.respondText(
                qrSvg("$httpBase/play/$token"),
                ContentType.Image.SVG,
                HttpStatusCode.OK,
            )
        }

        // ---- Realtime sync (SSE, spec 7.6) ----------------------------------
        sse("/api/v1/events") {
            val device = call.attributes.getOrNull(DeviceKey)
            heartbeat {
                period = 15.seconds
                event = ServerSentEvent(comments = "heartbeat")
            }
            send(ServerSentEvent(comments = "connected"))
            // No replay buffer: a reconnecting client is told to refresh wholesale.
            if (call.request.headers["Last-Event-ID"] != null) {
                send(ServerSentEvent(data = "{}", event = "library.changed"))
            }
            var nextId = 1L
            // The stream re-validates the device periodically (revoked or
            // browse permission switched off ends it, not just at connect)
            // and has a maximum lifetime; EventSource reconnects transparently
            // and the reconnect is told to refresh wholesale.
            suspend fun deviceStillAllowed(): Boolean {
                if (device == null) return false
                val current = runCatching {
                    io { repo.devices().firstOrNull { it.id == device.id } }
                }.getOrNull() ?: return false
                return !current.revoked && current.canBrowse
            }
            try {
                withTimeoutOrNull(SSE_MAX_LIFETIME_MS) {
                    coroutineScope {
                        val collector = launch {
                            repo.events.collect { event ->
                                // Per-device events stay with their owner.
                                if (event is LibraryEvent.TranscodeProgress &&
                                    event.deviceId != null && event.deviceId != device?.id
                                ) return@collect
                                if ((event is LibraryEvent.DeviceRevoked &&
                                        event.deviceId != device?.id) ||
                                    (event is LibraryEvent.DeviceUpdated &&
                                        event.deviceId != device?.id)
                                ) return@collect
                                val (name, data) = when (event) {
                                    is LibraryEvent.AssetUpdated -> "asset.updated" to """{"assetId":${event.assetId}}"""
                                    is LibraryEvent.AssetDeleted -> "asset.deleted" to """{"assetId":${event.assetId}}"""
                                    is LibraryEvent.AssetAdded -> "asset.added" to """{"assetId":${event.assetId}}"""
                                    is LibraryEvent.LibraryChanged -> "library.changed" to "{}"
                                    is LibraryEvent.DeviceRevoked -> "device.revoked" to """{"deviceId":${event.deviceId}}"""
                                    is LibraryEvent.DeviceUpdated -> "device.updated" to """{"deviceId":${event.deviceId}}"""
                                    is LibraryEvent.TranscodeProgress ->
                                        "transcode.progress" to
                                            """{"jobId":"${event.jobId}","progress":${event.progress},"done":${event.done}}"""
                                }
                                send(
                                    ServerSentEvent(
                                        data = data, event = name,
                                        id = (nextId++).toString(),
                                    ),
                                )
                                if (device != null &&
                                    ((event is LibraryEvent.DeviceRevoked &&
                                        event.deviceId == device.id) ||
                                        (event is LibraryEvent.DeviceUpdated &&
                                            event.deviceId == device.id &&
                                            !deviceStillAllowed()))
                                ) {
                                    throw SseCloseException
                                }
                            }
                        }
                        val watchdog = launch {
                            while (isActive) {
                                delay(SSE_RECHECK_MS)
                                if (!deviceStillAllowed()) {
                                    collector.cancel()
                                    break
                                }
                            }
                        }
                        try {
                            collector.join()
                        } finally {
                            watchdog.cancel()
                        }
                    }
                }
            } catch (e: SseCloseException) {
                // This device was revoked / browse switched off: end the stream.
            } catch (e: CancellationException) {
                throw e
            }
        }

        // ---- PWA static hosting ---------------------------------------------
        get("/") { call.respondPwaResource("index.html") }
        get("/index.html") { call.respondPwaResource("index.html") }
        get("/app.js") { call.respondPwaResource("app.js") }
        get("/styles.css") { call.respondPwaResource("styles.css") }
        get("/manifest.webmanifest") { call.respondPwaResource("manifest.webmanifest") }
        get("/sw.js") { call.respondPwaResource("sw.js") }
        get("/icon.svg") { call.respondPwaResource("icon.svg") }
        get("/icon-192.png") { call.respondPwaResource("icon-192.png") }
        get("/icon-512.png") { call.respondPwaResource("icon-512.png") }
        get("/favicon.ico") { call.respondPwaResource("icon.svg") }

        // Public certificate download (no private key material, LAN sources only)
        // so a phone can install/trust it before opening the HTTPS entry.
        get("/reelisle-ca.cer") {
            val material = runtime.cert
            if (material == null || !isPrivateOrUnparseableSource(call.request.local.remoteAddress)) {
                call.respondError(HttpStatusCode.NotFound, "not_found", "证书不存在")
                return@get
            }
            call.response.header(HttpHeaders.ContentDisposition, "attachment; filename=\"ReelIsle-LAN.cer\"")
            call.respondBytes(
                TlsCertStore.certificateDer(material),
                ContentType("application", "x-x509-ca-cert"),
                HttpStatusCode.OK,
            )
        }
        get("/reelisle-ca.mobileconfig") {
            val material = runtime.cert
            if (material == null || !isPrivateOrUnparseableSource(call.request.local.remoteAddress)) {
                call.respondError(HttpStatusCode.NotFound, "not_found", "证书不存在")
                return@get
            }
            call.response.header(
                HttpHeaders.ContentDisposition,
                "attachment; filename=\"ReelIsle-LAN.mobileconfig\"",
            )
            call.respondBytes(
                TlsCertStore.mobileConfig(material),
                ContentType("application", "x-apple-aspen-config"),
                HttpStatusCode.OK,
            )
        }

        // TV browser play page + token-scoped stream. Outside /api/v1 so TVs
        // without the paired credential can open them; the token is scoped to
        // one asset and expires, and only LAN sources are served.
        get("/play/{token}") {
            val token = call.parameters["token"].orEmpty()
            val link = cast.resolveLink(token)
            if (link == null ||
                !isPrivateOrUnparseableSource(call.request.local.remoteAddress)
            ) {
                call.respondText(
                    "<!DOCTYPE html><meta charset=utf-8><title>ReelIsle</title>" +
                        "<body style='background:#0b1114;color:#e8f0f1;font-family:sans-serif;" +
                        "display:grid;place-items:center;height:100vh;margin:0'>" +
                        "<p>播放链接不存在或已过期，请在手机上重新生成。</p>",
                    ContentType.Text.Html, HttpStatusCode.NotFound,
                )
                return@get
            }
            val asset = io { repo.asset(link.assetId) }
            if (asset == null || asset.status != "active") {
                call.respondError(HttpStatusCode.NotFound, "not_found", "素材不存在")
                return@get
            }
            val streamUrl = "/cast/stream/${asset.id}?t=$token" +
                (link.preset?.let { "&preset=$it" } ?: "")
            val media = if (asset.mediaType == "video") {
                "<video controls autoplay playsinline style='width:100vw;height:100vh;" +
                    "background:#000' src='$streamUrl'></video>"
            } else {
                "<img style='max-width:100vw;max-height:100vh;object-fit:contain' " +
                    "src='$streamUrl' alt=''>"
            }
            call.respondText(
                "<!DOCTYPE html><html lang=zh-CN><head><meta charset=utf-8>" +
                    "<meta name=viewport content='width=device-width,initial-scale=1'>" +
                    "<title>ReelIsle · ${CastService.xmlEscape(asset.fileName)}</title></head>" +
                    "<body style='background:#000;margin:0;display:grid;place-items:center;" +
                    "height:100vh'>$media</body></html>",
                ContentType.Text.Html, HttpStatusCode.OK,
            )
        }

        get("/cast/stream/{id}") {
            val token = call.request.queryParameters["t"]
            val link = cast.resolveLink(token)
            val id = call.parameters["id"]?.toLongOrNull()
            if (link == null || id == null || link.assetId != id ||
                !isPrivateOrUnparseableSource(call.request.local.remoteAddress)
            ) {
                call.respondError(HttpStatusCode.Forbidden, "forbidden", "播放链接无效或已过期")
                return@get
            }
            val asset = io { repo.asset(id) }
            if (asset == null || asset.status != "active") {
                call.respondError(HttpStatusCode.NotFound, "not_found", "素材不存在")
                return@get
            }
            val preset = TranscodePreset.fromId(
                call.request.queryParameters["preset"] ?: link.preset,
            )
            val transcoded = link.preset != null && transcode.isCached(asset, preset)
            val file = if (transcoded) transcode.cachedFile(asset.id, preset)
                else Paths.get(asset.absolutePath)
            if (!Files.isRegularFile(file)) {
                call.respondError(HttpStatusCode.NotFound, "not_found", "文件不存在")
                return@get
            }
            val contentType = if (transcoded) ContentType.Video.MP4
                else contentTypeFor(asset.ext)
            call.respondFileRange(file, contentType)
        }

        route("/api/v1/{...}") {
            handle { call.respondError(HttpStatusCode.NotFound, "not_found", "接口不存在") }
        }
        route("/{...}") {
            handle { call.respondError(HttpStatusCode.NotFound, "not_found", "页面不存在") }
        }
    }
}

private object SseCloseException : Exception()

/** SSE streams are recycled after this long; clients reconnect + refresh. */
private const val SSE_MAX_LIFETIME_MS = 30L * 60 * 1000
private const val SSE_RECHECK_MS = 15_000L

private suspend fun ApplicationCall.assetOr404(repo: LibraryRepository): Asset? {
    val id = parameters["id"]?.toLongOrNull()
    val asset = id?.let { runCatching { io { repo.asset(it) } }.getOrNull() }
    // Trashed/missing/offline assets are uniformly 404 on LAN: detail, media
    // bytes, organisation, delete, transcode and cast all share this gate.
    if (asset == null || asset.status != "active") {
        respondError(HttpStatusCode.NotFound, "not_found", "素材不存在")
        return null
    }
    return asset
}

// ---------------------------------------------------------------------------
// File serving: images, placeholders, and single-range video streaming.
// ---------------------------------------------------------------------------

private fun isBrowserImageExt(ext: String): Boolean =
    ext.lowercase().trimStart('.') in setOf("jpg", "jpeg", "png", "gif", "webp", "bmp", "svg", "avif")

private fun contentTypeFor(ext: String): ContentType =
    when (ext.lowercase().trimStart('.')) {
        "jpg", "jpeg" -> ContentType.Image.JPEG
        "png" -> ContentType.Image.PNG
        "gif" -> ContentType.Image.GIF
        "webp" -> ContentType("image", "webp")
        "bmp" -> ContentType("image", "bmp")
        "svg" -> ContentType.Image.SVG
        "avif" -> ContentType("image", "avif")
        "heic" -> ContentType("image", "heic")
        "heif" -> ContentType("image", "heif")
        "tif", "tiff" -> ContentType("image", "tiff")
        "mp4", "m4v" -> ContentType.Video.MP4
        "mov" -> ContentType("video", "quicktime")
        "mkv" -> ContentType("video", "x-matroska")
        "webm" -> ContentType("video", "webm")
        "avi" -> ContentType("video", "x-msvideo")
        else -> ContentType.Application.OctetStream
    }

private val PLACEHOLDER_SVG = """
<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 256 256">
  <rect width="256" height="256" fill="#2A1A17"/>
  <circle cx="176" cy="72" r="26" fill="#F4513C"/>
  <path d="M28 196 L104 116 L150 162 L182 132 L230 196 Z" fill="#5C2A20"/>
  <path d="M28 216 q28-14 57 0 t57 0 t57 0" fill="none" stroke="#F4513C" stroke-width="7" stroke-linecap="round"/>
</svg>
""".trimIndent().toByteArray(Charsets.UTF_8)

private suspend fun ApplicationCall.respondImageFileOrPlaceholder(path: Path?, cacheSeconds: Int) {
    if (path == null || !Files.isRegularFile(path)) {
        // Placeholder (thumbnail not ready / unsupported): never cached, or
        // the phone would keep showing it after the real image exists.
        response.header(HttpHeaders.CacheControl, "no-store")
        response.header("X-Content-Type-Options", "nosniff")
        response.header("Content-Security-Policy", "sandbox")
        respondBytes(PLACEHOLDER_SVG, ContentType.Image.SVG, HttpStatusCode.OK)
        return
    }
    response.header(HttpHeaders.CacheControl, "private, max-age=$cacheSeconds")
    val ext = path.fileName.toString().substringAfterLast('.', "")
    respondFileRange(path, contentTypeFor(ext))
}

/**
 * Serves [file] with single-range support (spec 7.4): closed, open-ended and
 * suffix ranges return 206; unsatisfiable or multi-range requests return 416;
 * no Range returns the whole file. Bytes are read by random access in chunks,
 * never loaded fully into memory.
 */
private suspend fun ApplicationCall.respondFileRange(file: Path, contentType: ContentType) {
    val (size, mtimeMs) = withContext(Dispatchers.IO) {
        Files.size(file) to Files.getLastModifiedTime(file).toMillis()
    }
    response.header(HttpHeaders.AcceptRanges, "bytes")
    response.header(HttpHeaders.ContentDisposition, "inline")
    // Media bytes are user content: no MIME sniffing, and an SVG (or anything
    // else) served here runs in a sandboxed opaque origin, never as app script.
    response.header("X-Content-Type-Options", "nosniff")
    response.header("Content-Security-Policy", "sandbox")
    if (response.headers[HttpHeaders.CacheControl] == null) {
        response.header(HttpHeaders.CacheControl, "private, max-age=3600")
    }
    val etag = "\"$size-$mtimeMs\""
    response.header(HttpHeaders.ETag, etag)
    val ifNoneMatch = request.headers[HttpHeaders.IfNoneMatch]?.trim()
    if (ifNoneMatch == etag || ifNoneMatch == "*") {
        respond(HttpStatusCode.NotModified)
        return
    }
    var rangeHeader = request.headers[HttpHeaders.Range]?.trim()
    // If-Range: a stale validator means the client's copy differs — serve the
    // whole current file instead of a range of it.
    val ifRange = request.headers[HttpHeaders.IfRange]?.trim()
    if (rangeHeader != null && ifRange != null && ifRange != etag) {
        rangeHeader = null
    }

    if (rangeHeader == null) {
        respond(FileRangeContent(file, 0, size, contentType, HttpStatusCode.OK))
        return
    }
    val range = parseSingleRange(rangeHeader, size)
    if (range == null) {
        response.header(HttpHeaders.ContentRange, "bytes */$size")
        respondError(HttpStatusCode.RequestedRangeNotSatisfiable, "range_not_satisfiable", "Range 不可满足")
        return
    }
    val (start, endInclusive) = range
    response.header(HttpHeaders.ContentRange, "bytes $start-$endInclusive/$size")
    respond(
        FileRangeContent(
            file, start, endInclusive - start + 1, contentType, HttpStatusCode.PartialContent,
        ),
    )
}

/** Returns inclusive (start, end) or null when unsatisfiable/malformed/multi-range. */
internal fun parseSingleRange(header: String, size: Long): Pair<Long, Long>? {
    if (size <= 0) return null
    val spec = header.trim()
    if (!spec.startsWith("bytes=", ignoreCase = true)) return null
    val value = spec.substring(6).trim()
    if (value.contains(',')) return null // multi-range not supported (spec 7.4)
    val dash = value.indexOf('-')
    if (dash < 0) return null
    val startPart = value.substring(0, dash).trim()
    val endPart = value.substring(dash + 1).trim()
    if (startPart.isEmpty() && endPart.isEmpty()) return null
    if (startPart.isEmpty()) {
        // Suffix range: last N bytes.
        val suffix = endPart.toLongOrNull() ?: return null
        if (suffix <= 0) return null
        val start = maxOf(0L, size - suffix)
        return start to (size - 1)
    }
    val start = startPart.toLongOrNull() ?: return null
    if (start < 0 || start >= size) return null
    val end = if (endPart.isEmpty()) {
        size - 1
    } else {
        val parsed = endPart.toLongOrNull() ?: return null
        if (parsed < start) return null
        minOf(parsed, size - 1)
    }
    return start to end
}

private class FileRangeContent(
    private val file: Path,
    private val start: Long,
    override val contentLength: Long,
    override val contentType: ContentType,
    override val status: HttpStatusCode,
) : io.ktor.http.content.OutgoingContent.WriteChannelContent() {
    override suspend fun writeTo(channel: ByteWriteChannel) {
        withContext(Dispatchers.IO) {
            RandomAccessFile(file.toFile(), "r").use { raf ->
                raf.seek(start)
                val buffer = ByteArray(64 * 1024)
                var remaining = contentLength
                while (remaining > 0) {
                    val read = raf.read(buffer, 0, minOf(buffer.size.toLong(), remaining).toInt())
                    if (read < 0) {
                        // File shrank under us: abort the connection rather
                        // than completing a short body under a full
                        // Content-Length (clients would cache corrupt media).
                        throw java.io.IOException(
                            "file truncated while serving: $remaining bytes missing",
                        )
                    }
                    channel.writeFully(buffer, 0, read)
                    remaining -= read
                }
            }
        }
        channel.flush()
    }
}

// ---------------------------------------------------------------------------
// PWA static resources (classpath: pwa/*). Served explicitly so the shell has
// exact routes and cache headers; the service worker itself is never cached.
// ---------------------------------------------------------------------------

private val PWA_CONTENT_TYPES = mapOf(
    "index.html" to ContentType.Text.Html,
    "app.js" to ContentType("application", "javascript"),
    "styles.css" to ContentType.Text.CSS,
    "manifest.webmanifest" to ContentType("application", "manifest+json"),
    "sw.js" to ContentType("application", "javascript"),
    "icon.svg" to ContentType.Image.SVG,
    "icon-192.png" to ContentType.Image.PNG,
    "icon-512.png" to ContentType.Image.PNG,
)

private suspend fun ApplicationCall.respondPwaResource(name: String) {
    val bytes = withContext(Dispatchers.IO) {
        LanServer::class.java.classLoader.getResourceAsStream("pwa/$name")?.use { it.readBytes() }
    }
    if (bytes == null) {
        respondError(HttpStatusCode.NotFound, "not_found", "资源不存在")
        return
    }
    response.header(
        HttpHeaders.CacheControl,
        if (name == "sw.js" || name == "index.html") "no-cache" else "public, max-age=3600",
    )
    if (name == "sw.js") response.header("Service-Worker-Allowed", "/")
    respondBytes(bytes, PWA_CONTENT_TYPES[name] ?: ContentType.Application.OctetStream, HttpStatusCode.OK)
}

// ---------------------------------------------------------------------------
// Embedded server wrapper (LanController). Binds the LAN address plus loopback
// only (spec 7.1); the private-source check in the module is a second boundary.
// HTTPS (self-signed, see TlsCert.kt) is the PWA main entry on httpPort+1;
// plain HTTP stays up so pairings made before HTTPS keep working, with an
// in-PWA migration prompt to the HTTPS origin (ticket flow, same device).
// ---------------------------------------------------------------------------

class LanServer(private val repo: LibraryRepository) : LanController {
    private val lock = Any()
    @Volatile
    private var server: EmbeddedServer<*, *>? = null
    private val transcodeService = TranscodeService(repo).apply {
        onUpdate = { job -> repo.notifyTranscodeProgress(job.jobId, job.progress, job.done, job.deviceId) }
    }
    private val runtime = LanRuntimeInfo()
    @Volatile
    private var cert: TlsMaterial? = null

    @Volatile
    private var boundHttpPort: Int = 0
    @Volatile
    private var boundHttpsPort: Int = 0

    override val running: Boolean get() = server != null
    override val port: Int get() = if (server != null) boundHttpPort else 0
    override val httpsPort: Int get() = if (server != null) boundHttpsPort else 0

    override fun lanAddress(): String? = lanAddresses().firstOrNull()

    /**
     * Every RFC1918 IPv4 on up interfaces, best first. The listeners bind all
     * of them (a phone on the second NIC / hotspot subnet must reach us too),
     * while [lanAddress] remains the one advertised in QR codes.
     */
    fun lanAddresses(): List<String> {
        val candidates = mutableListOf<Pair<Int, String>>()
        val interfaces = runCatching { NetworkInterface.getNetworkInterfaces() }.getOrNull()
            ?: return emptyList()
        for (nic in interfaces) {
            val usable = runCatching { nic.isUp && !nic.isLoopback }.getOrDefault(false)
            if (!usable) continue
            val name = (nic.name + " " + (nic.displayName ?: "")).lowercase()
            var nameScore = 0
            if (listOf("wi-fi", "wifi", "wlan", "ethernet", "en0", "eth").any { name.contains(it) }) nameScore += 20
            if (listOf("virtual", "vmware", "vbox", "hyper-v", "docker", "wsl", "tailscale", "vpn", "tun", "tap")
                    .any { name.contains(it) }
            ) nameScore -= 40
            if (runCatching { nic.isVirtual }.getOrDefault(false)) nameScore -= 10
            for (address in nic.inetAddresses) {
                if (address !is Inet4Address || address.isLoopbackAddress) continue
                val host = address.hostAddress ?: continue
                val rangeScore = when {
                    host.startsWith("192.168.") -> 100
                    host.startsWith("10.") -> 90
                    isPrivateIpv4(host) == true && host.startsWith("172.") -> 80
                    // Link-local / public: never bound, never offered for pairing.
                    else -> continue
                }
                candidates += (rangeScore + nameScore) to host
            }
        }
        return candidates.sortedByDescending { it.first }.map { it.second }.distinct()
    }

    override fun certInfo(): CertInfo? = ensureCert()?.info

    override fun regenerateCertificate(): CertInfo? = synchronized(lock) {
        val fresh = runCatching {
            TlsCertStore.loadOrCreate(
                repo.dataDir, forceRegenerate = true, boundIps = lanAddresses(),
            )
        }.getOrNull() ?: return@synchronized cert?.info
        cert = fresh
        runtime.cert = fresh
        if (server != null) {
            // Restart listeners so the new certificate is actually served.
            val httpPort = boundHttpPort
            stopLocked()
            startLocked(httpPort)
        }
        fresh.info
    }

    override fun httpsBaseUrl(): String? {
        val addr = lanAddress() ?: return null
        // Running but the TLS listener failed: never advertise (or QR-code)
        // a dead HTTPS port. Not running yet: the default is where start()
        // will put it.
        if (running && httpsPort <= 0) return null
        val p = httpsPort.takeIf { it > 0 } ?: DEFAULT_HTTPS_PORT
        return "https://$addr:$p"
    }

    override fun httpBaseUrl(): String? {
        val addr = lanAddress() ?: return null
        if (running && port <= 0) return null
        val p = port.takeIf { it > 0 } ?: DEFAULT_HTTP_PORT
        return "http://$addr:$p"
    }

    private fun ensureCert(boundIps: Collection<String> = lanAddresses()): TlsMaterial? {
        cert?.let { existing ->
            val missing = TlsCertStore.requiredIps(boundIps)
                .any { it !in existing.info.sanIps }
            if (!missing && !existing.info.expired && !existing.info.expiresSoon) {
                return existing
            }
        }
        val loaded = runCatching {
            TlsCertStore.loadOrCreate(repo.dataDir, boundIps = boundIps)
        }.getOrNull()
        cert = loaded
        runtime.cert = loaded
        return loaded
    }

    override fun start(port: Int): Int = synchronized(lock) {
        server?.let { return@synchronized boundHttpPort } // idempotent
        startLocked(port)
    }

    override fun transcodeJobs(): List<TranscodeJob> = transcodeService.jobs()

    override fun transcodeControl(jobId: String, action: String): TranscodeJob? =
        transcodeService.control(jobId, action)

    private val castService = CastService()

    override fun discoverCastDevices(): List<CastDevice> = castService.discover(force = true)

    private fun startLocked(port: Int): Int {
        val service = transcodeService
        val boundIps = lanAddresses()
        val lan = boundIps.firstOrNull()
        // Bind every private IPv4 (plus loopback), not just the advertised one.
        val hosts = (boundIps + "127.0.0.1").distinct()
        val httpPort = port
        val httpsPortWanted = if (port == 0) 0 else port + 1
        val material = ensureCert(boundIps)
        runtime.lanAddress = lan
        runtime.cert = material

        fun build(withTls: Boolean): EmbeddedServer<*, *> = embeddedServer(
            Netty,
            configure = {
                for (host in hosts) {
                    connector { this.host = host; this.port = httpPort }
                }
                if (withTls && material != null) {
                    val password = java.util.UUID.randomUUID().toString().toCharArray()
                    val keyStore = material.keyStore(password)
                    for (host in hosts) {
                        sslConnector(keyStore, TlsMaterial.ALIAS, { password }, { password }) {
                            this.host = host
                            this.port = httpsPortWanted
                        }
                    }
                }
            },
        ) {
            reelisleModule(repo, service, runtime, cast = castService)
        }

        val tlsAttempt = build(withTls = true)
        val started = try {
            tlsAttempt.start(wait = false)
        } catch (e: Exception) {
            // TLS bind failure (e.g. https port taken) must not kill the HTTP
            // compatibility listener; the UI surfaces httpsPort=0 as a warning
            // and httpsBaseUrl() goes null so no QR points at the dead port.
            // Stop the half-started attempt first or its HTTP connectors may
            // keep the port the fallback needs.
            System.err.println("ReelIsle HTTPS listener failed, HTTP only: ${e.message}")
            runCatching { tlsAttempt.stop(gracePeriodMillis = 100L, timeoutMillis = 1_000L) }
            build(withTls = false).start(wait = false)
        }
        server = started
        val resolved = runCatching {
            runBlocking { started.engine.resolvedConnectors() }
        }.getOrDefault(emptyList())
        boundHttpPort = resolved.firstOrNull { it.type == ConnectorType.HTTP }?.port
            ?: httpPort
        boundHttpsPort = resolved.firstOrNull { it.type == ConnectorType.HTTPS }?.port ?: 0
        runtime.httpPort = boundHttpPort
        runtime.httpsPort = boundHttpsPort
        return boundHttpPort
    }

    override fun stop() {
        synchronized(lock) { stopLocked() }
    }

    private fun stopLocked() {
        val current = server ?: return // idempotent
        server = null
        boundHttpPort = 0
        boundHttpsPort = 0
        runtime.httpPort = 0
        runtime.httpsPort = 0
        runCatching { current.stop(gracePeriodMillis = 500L, timeoutMillis = 2_000L) }
        // Transcode queue keeps running across listener restarts (cert regen).
    }

    companion object {
        const val DEFAULT_HTTP_PORT = 47821
        const val DEFAULT_HTTPS_PORT = 47822
    }
}
