package dev.reelisle.lan

import dev.reelisle.data.LibraryRepository

/** Embedded LAN service: REST API + SSE + PWA hosting. Implemented in LanServer.kt. */
interface LanController {
    val running: Boolean
    val port: Int
    /** Best LAN IPv4 address for display / QR code, or null when offline. */
    fun lanAddress(): String?
    fun start(port: Int = 47821): Int
    fun stop()
}

fun createLanController(repo: LibraryRepository): LanController = LanServer(repo)
