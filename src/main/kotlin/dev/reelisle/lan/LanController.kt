package dev.reelisle.lan

import dev.reelisle.data.LibraryRepository

/**
 * Embedded LAN service: REST API + SSE + PWA hosting. Implemented in LanServer.kt.
 *
 * Two listeners: HTTPS (self-signed, PWA main entry, pairing QR target) on
 * [httpsPort] and plain HTTP on [port] kept for compatibility — devices paired
 * over HTTP keep working and are prompted in the PWA to migrate to HTTPS.
 */
interface LanController {
    val running: Boolean
    /** HTTP (compatibility) port, 0 when stopped. */
    val port: Int
    /** HTTPS port, 0 when stopped or when the TLS listener failed to bind. */
    val httpsPort: Int
    /** Best LAN IPv4 address for display / QR code, or null when offline. */
    fun lanAddress(): String?
    /** Starts HTTP on [port] and HTTPS on port+1 (both ephemeral when port=0). */
    fun start(port: Int = 47821): Int
    fun stop()
    /** Certificate facts for display; generates/persists the cert on first use. */
    fun certInfo(): CertInfo?
    /** Mints a fresh certificate; restarts the listeners when running. Phones must re-trust. */
    fun regenerateCertificate(): CertInfo?
    fun httpsBaseUrl(): String?
    fun httpBaseUrl(): String?
    /** Transcode queue snapshot for the desktop queue view. */
    fun transcodeJobs(): List<TranscodeJob>
    /** pause | resume | cancel | retry */
    fun transcodeControl(jobId: String, action: String): TranscodeJob?
    /** DLNA MediaRenderer discovery for the desktop cast view (may be empty). */
    fun discoverCastDevices(): List<CastDevice>
}

fun createLanController(repo: LibraryRepository): LanController = LanServer(repo)
