package dev.reelisle.lan

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.net.NetworkInterface
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermission
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.Signature
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.interfaces.RSAPrivateCrtKey
import java.security.interfaces.RSAPublicKey
import java.security.spec.PKCS8EncodedKeySpec
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Base64
import java.util.UUID

/** Public facts about the LAN TLS certificate, safe to show on desktop and phone. */
data class CertInfo(
    val fingerprintSha256: String,
    val notAfterMs: Long,
    val sanDns: List<String>,
    val sanIps: List<String>,
    val subject: String,
) {
    val expiresSoon: Boolean get() = notAfterMs - System.currentTimeMillis() < 30L * 24 * 3600 * 1000
    val expired: Boolean get() = notAfterMs <= System.currentTimeMillis()
}

class TlsMaterial(
    val certificate: X509Certificate,
    val privateKey: PrivateKey,
    val info: CertInfo,
) {
    /** In-memory PKCS12 for the Ktor/Netty SSL connector; password never leaves the process. */
    fun keyStore(password: CharArray): KeyStore {
        val ks = KeyStore.getInstance("PKCS12")
        ks.load(null, password)
        ks.setKeyEntry(ALIAS, privateKey, password, arrayOf(certificate))
        return ks
    }

    companion object { const val ALIAS = "reelisle-lan" }
}

/**
 * Self-signed LAN certificate, generated and persisted locally (clean-room DER
 * encoder, no extra dependency). The private key only ever lives in
 * `<dataDir>/tls/key.pkcs8` — never in the repository, never served over HTTP.
 *
 * Apple trust requirements honoured: SAN present, RSA-2048, SHA-256 signature,
 * validity <= 825 days (we use 800), CA:TRUE so the phone can install it as a
 * root and enable full trust. The certificate covers only the addresses the
 * LAN listeners actually bind (plus 127.0.0.1 / localhost) — not every
 * private address the machine happens to have, and not the machine hostname.
 * When a bound address is missing from the SANs, or expiry approaches, a
 * fresh certificate is generated (phones must trust it again — the desktop
 * shows the new fingerprint).
 */
object TlsCertStore {
    private const val VALID_DAYS = 800L
    private val secureRandom = SecureRandom()

    fun tlsDir(dataDir: Path): Path = dataDir.resolve("tls")

    /** All private IPv4 addresses of up interfaces, best-effort. */
    fun localPrivateIpv4s(): List<String> {
        val out = linkedSetOf<String>()
        val interfaces = runCatching { NetworkInterface.getNetworkInterfaces() }.getOrNull()
            ?: return emptyList()
        for (nic in interfaces) {
            if (!runCatching { nic.isUp && !nic.isLoopback }.getOrDefault(false)) continue
            for (address in nic.inetAddresses) {
                val host = address.hostAddress ?: continue
                if (host.count { it == '.' } == 3 && isPrivateIpv4(host)) out += host
            }
        }
        return out.toList()
    }

    /** Only the loopback name; the machine hostname is not a LAN entry point. */
    fun requiredDnsNames(): List<String> = listOf("localhost")

    /**
     * SAN IPs for [boundIps] (the addresses the listeners bind) plus loopback.
     * With no bound set known yet, loopback only — callers that bind pass
     * their addresses so the certificate never covers unbound interfaces.
     */
    fun requiredIps(boundIps: Collection<String> = emptyList()): List<String> =
        (boundIps.filter { isPrivateIpv4(it) && it != "127.0.0.1" } + "127.0.0.1").distinct()

    /**
     * Loads the persisted certificate, regenerating when missing, corrupt,
     * expired / expiring within 30 days, or missing a SAN for a current LAN
     * address. [forceRegenerate] always mints a fresh key pair.
     */
    @Synchronized
    fun loadOrCreate(
        dataDir: Path,
        forceRegenerate: Boolean = false,
        boundIps: Collection<String> = emptyList(),
    ): TlsMaterial {
        val wantedIps = requiredIps(boundIps)
        if (!forceRegenerate) {
            load(dataDir)?.let { existing ->
                // Missing-SAN check looks only at addresses we will bind;
                // unrelated interfaces appearing must not churn the cert.
                val missingIp = wantedIps.any { it !in existing.info.sanIps }
                if (!existing.info.expired && !existing.info.expiresSoon && !missingIp) {
                    return existing
                }
            }
        }
        val material = generate(requiredDnsNames(), wantedIps)
        persist(dataDir, material)
        return material
    }

    fun load(dataDir: Path): TlsMaterial? = runCatching {
        val dir = tlsDir(dataDir)
        val certBytes = Files.readAllBytes(dir.resolve("cert.der"))
        val keyBytes = Files.readAllBytes(dir.resolve("key.pkcs8"))
        val cert = CertificateFactory.getInstance("X.509")
            .generateCertificate(ByteArrayInputStream(certBytes)) as X509Certificate
        val key = KeyFactory.getInstance("RSA")
            .generatePrivate(PKCS8EncodedKeySpec(keyBytes))
        // The persisted key must belong to the certificate.
        val pub = cert.publicKey as? RSAPublicKey ?: return null
        val priv = key as? RSAPrivateCrtKey ?: return null
        if (pub.modulus != priv.modulus) return null
        TlsMaterial(cert, key, infoOf(cert))
    }.getOrNull()

    private fun persist(dataDir: Path, material: TlsMaterial) {
        val dir = tlsDir(dataDir)
        Files.createDirectories(dir)
        Files.write(dir.resolve("cert.der"), material.certificate.encoded)
        val keyPath = dir.resolve("key.pkcs8")
        Files.write(keyPath, material.privateKey.encoded)
        // Best-effort owner-only permissions (POSIX); Windows ACLs inherit the data dir.
        runCatching {
            Files.setPosixFilePermissions(
                keyPath,
                setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE),
            )
        }
    }

    fun infoOf(cert: X509Certificate): CertInfo {
        val digest = MessageDigest.getInstance("SHA-256").digest(cert.encoded)
        val fingerprint = digest.joinToString(":") { "%02X".format(it) }
        val dns = mutableListOf<String>()
        val ips = mutableListOf<String>()
        cert.subjectAlternativeNames?.forEach { entry ->
            when (entry.getOrNull(0)) {
                2 -> (entry.getOrNull(1) as? String)?.let { dns += it }
                7 -> (entry.getOrNull(1) as? String)?.let { ips += it }
            }
        }
        return CertInfo(
            fingerprintSha256 = fingerprint,
            notAfterMs = cert.notAfter.time,
            sanDns = dns,
            sanIps = ips,
            subject = cert.subjectX500Principal.name,
        )
    }

    /** DER certificate bytes (public) for phone download. */
    fun certificateDer(material: TlsMaterial): ByteArray = material.certificate.encoded

    /**
     * iOS configuration profile (.mobileconfig) carrying the root certificate.
     * Installing it is only step one on iOS: the user must then enable full
     * trust in Settings > General > About > Certificate Trust Settings.
     */
    fun mobileConfig(material: TlsMaterial): ByteArray {
        val certB64 = Base64.getMimeEncoder(64, "\n".toByteArray())
            .encodeToString(material.certificate.encoded)
        val seed = material.info.fingerprintSha256.replace(":", "")
        fun uuid(salt: String): String =
            UUID.nameUUIDFromBytes((seed + salt).toByteArray(Charsets.UTF_8)).toString().uppercase()
        val plist = """
            <?xml version="1.0" encoding="UTF-8"?>
            <!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
            <plist version="1.0">
            <dict>
              <key>PayloadContent</key>
              <array>
                <dict>
                  <key>PayloadCertificateFileName</key>
                  <string>ReelIsle-LAN.cer</string>
                  <key>PayloadContent</key>
                  <data>
            $certB64
                  </data>
                  <key>PayloadDescription</key>
                  <string>映屿 ReelIsle 局域网 HTTPS 证书</string>
                  <key>PayloadDisplayName</key>
                  <string>映屿 ReelIsle 局域网证书</string>
                  <key>PayloadIdentifier</key>
                  <string>dev.reelisle.lan.cert</string>
                  <key>PayloadType</key>
                  <string>com.apple.security.root</string>
                  <key>PayloadUUID</key>
                  <string>${uuid("cert")}</string>
                  <key>PayloadVersion</key>
                  <integer>1</integer>
                </dict>
              </array>
              <key>PayloadDescription</key>
              <string>信任电脑上映屿 ReelIsle 的局域网 HTTPS 证书，安装后还需在「设置 &gt; 通用 &gt; 关于本机 &gt; 证书信任设置」中开启完全信任。</string>
              <key>PayloadDisplayName</key>
              <string>映屿 ReelIsle 局域网证书</string>
              <key>PayloadIdentifier</key>
              <string>dev.reelisle.lan.profile</string>
              <key>PayloadOrganization</key>
              <string>MaxxSpace</string>
              <key>PayloadRemovalDisallowed</key>
              <false/>
              <key>PayloadType</key>
              <string>Configuration</string>
              <key>PayloadUUID</key>
              <string>${uuid("profile")}</string>
              <key>PayloadVersion</key>
              <integer>1</integer>
            </dict>
            </plist>
        """.trimIndent()
        return plist.toByteArray(Charsets.UTF_8)
    }

    // ------------------------------------------------------------------
    // Certificate minting (minimal ASN.1 DER writer)
    // ------------------------------------------------------------------

    internal fun generate(dnsNames: List<String>, ips: List<String>): TlsMaterial {
        val keyPair = KeyPairGenerator.getInstance("RSA").apply { initialize(2048, secureRandom) }
            .generateKeyPair()
        val now = Instant.now()
        val notBefore = now.minusSeconds(24 * 3600)
        val notAfter = now.plusSeconds(VALID_DAYS * 24 * 3600)
        val serial = ByteArray(16).also { secureRandom.nextBytes(it) }
        serial[0] = (serial[0].toInt() and 0x7F).toByte()
        if (serial.all { it == 0.toByte() }) serial[15] = 1

        val algId = Der.sequence(
            Der.oid("1.2.840.113549.1.1.11"), // sha256WithRSAEncryption
            Der.nullValue(),
        )
        val name = Der.sequence(
            Der.set(Der.sequence(Der.oid("2.5.4.3"), Der.utf8("ReelIsle LAN"))),
            Der.set(Der.sequence(Der.oid("2.5.4.10"), Der.utf8("MaxxSpace"))),
        )
        val ski = MessageDigest.getInstance("SHA-1")
            .digest((keyPair.public as RSAPublicKey).modulus.toByteArray())

        val sanEntries = mutableListOf<ByteArray>()
        dnsNames.distinct().forEach { sanEntries += Der.contextPrimitive(2, it.toByteArray(Charsets.US_ASCII)) }
        ips.distinct().forEach { ip ->
            val bytes = ip.split('.').map { it.toInt().toByte() }.toByteArray()
            if (bytes.size == 4) sanEntries += Der.contextPrimitive(7, bytes)
        }

        fun extension(oid: String, critical: Boolean, valueDer: ByteArray): ByteArray =
            if (critical) {
                Der.sequence(Der.oid(oid), Der.boolean(true), Der.octetString(valueDer))
            } else {
                Der.sequence(Der.oid(oid), Der.octetString(valueDer))
            }

        val extensions = Der.sequence(
            // basicConstraints CA:TRUE (critical) — installable as a trust root.
            extension("2.5.29.19", true, Der.sequence(Der.boolean(true))),
            // keyUsage (critical): digitalSignature, keyEncipherment, keyCertSign, cRLSign.
            extension("2.5.29.15", true, Der.bitString(byteArrayOf(0xA6.toByte()), unusedBits = 1)),
            // extKeyUsage: serverAuth.
            extension("2.5.29.37", false, Der.sequence(Der.oid("1.3.6.1.5.5.7.3.1"))),
            // subjectAltName.
            extension("2.5.29.17", false, Der.sequence(*sanEntries.toTypedArray())),
            // subjectKeyIdentifier / authorityKeyIdentifier.
            extension("2.5.29.14", false, Der.octetString(ski)),
            extension("2.5.29.35", false, Der.sequence(Der.contextPrimitive(0, ski))),
        )

        val tbs = Der.sequence(
            Der.contextConstructed(0, Der.integer(byteArrayOf(2))), // version v3
            Der.integer(serial),
            algId,
            name, // issuer (self-signed)
            Der.sequence(Der.utcTime(notBefore), Der.utcTime(notAfter)),
            name, // subject
            keyPair.public.encoded, // subjectPublicKeyInfo, already DER
            Der.contextConstructed(3, extensions),
        )
        val signature = Signature.getInstance("SHA256withRSA").run {
            initSign(keyPair.private)
            update(tbs)
            sign()
        }
        val certDer = Der.sequence(tbs, algId, Der.bitString(signature, unusedBits = 0))
        val cert = CertificateFactory.getInstance("X.509")
            .generateCertificate(ByteArrayInputStream(certDer)) as X509Certificate
        cert.verify(keyPair.public)
        return TlsMaterial(cert, keyPair.private, infoOf(cert))
    }

    private fun isPrivateIpv4(raw: String): Boolean {
        val parts = raw.split('.')
        if (parts.size != 4) return false
        val octets = parts.map { it.toIntOrNull() ?: return false }
        if (octets.any { it !in 0..255 }) return false
        val (a, b) = octets[0] to octets[1]
        return a == 127 || a == 10 || (a == 172 && b in 16..31) ||
            (a == 192 && b == 168) || (a == 169 && b == 254)
    }
}

/** Minimal DER encoder: only the types a self-signed X.509 certificate needs. */
internal object Der {
    private fun length(out: ByteArrayOutputStream, len: Int) {
        if (len < 128) {
            out.write(len)
        } else {
            val bytes = mutableListOf<Int>()
            var v = len
            while (v > 0) { bytes.add(0, v and 0xFF); v = v ushr 8 }
            out.write(0x80 or bytes.size)
            bytes.forEach { out.write(it) }
        }
    }

    private fun tlv(tag: Int, content: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(tag)
        length(out, content.size)
        out.write(content)
        return out.toByteArray()
    }

    private fun concat(parts: Array<out ByteArray>): ByteArray {
        val out = ByteArrayOutputStream()
        parts.forEach { out.write(it) }
        return out.toByteArray()
    }

    fun sequence(vararg parts: ByteArray): ByteArray = tlv(0x30, concat(parts))
    fun set(vararg parts: ByteArray): ByteArray = tlv(0x31, concat(parts))
    fun octetString(bytes: ByteArray): ByteArray = tlv(0x04, bytes)
    fun utf8(value: String): ByteArray = tlv(0x0C, value.toByteArray(Charsets.UTF_8))
    fun nullValue(): ByteArray = byteArrayOf(0x05, 0x00)
    fun boolean(value: Boolean): ByteArray = tlv(0x01, byteArrayOf(if (value) 0xFF.toByte() else 0))

    fun integer(bytes: ByteArray): ByteArray {
        var content = bytes.dropWhile { it == 0.toByte() }.toByteArray()
        if (content.isEmpty()) content = byteArrayOf(0)
        if (content[0].toInt() and 0x80 != 0) content = byteArrayOf(0) + content
        return tlv(0x02, content)
    }

    fun bitString(bytes: ByteArray, unusedBits: Int): ByteArray =
        tlv(0x03, byteArrayOf(unusedBits.toByte()) + bytes)

    fun oid(dotted: String): ByteArray {
        val parts = dotted.split('.').map { it.toInt() }
        val out = ByteArrayOutputStream()
        out.write(parts[0] * 40 + parts[1])
        for (part in parts.drop(2)) {
            if (part == 0) { out.write(0); continue }
            val stack = mutableListOf<Int>()
            var v = part
            while (v > 0) { stack.add(0, v and 0x7F); v = v ushr 7 }
            stack.forEachIndexed { i, b -> out.write(if (i < stack.size - 1) b or 0x80 else b) }
        }
        return tlv(0x06, out.toByteArray())
    }

    private val utcFormat: DateTimeFormatter =
        DateTimeFormatter.ofPattern("yyMMddHHmmss'Z'").withZone(ZoneOffset.UTC)

    fun utcTime(instant: Instant): ByteArray =
        tlv(0x17, utcFormat.format(instant).toByteArray(Charsets.US_ASCII))

    /** [n] IMPLICIT primitive (dNSName, iPAddress, keyIdentifier). */
    fun contextPrimitive(n: Int, content: ByteArray): ByteArray = tlv(0x80 or n, content)

    /** [n] EXPLICIT constructed (version, extensions). */
    fun contextConstructed(n: Int, content: ByteArray): ByteArray = tlv(0xA0 or n, content)
}
