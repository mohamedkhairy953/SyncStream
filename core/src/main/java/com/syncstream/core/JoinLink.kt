package com.syncstream.core

import android.net.Uri

/**
 * The host:port:pin a client needs to dial a master, decoded from a join QR code.
 *
 * When the master hosts its own local-only hotspot, the QR also carries that network's
 * credentials ([wifiSsid], [wifiPassphrase], [wifiSecurity]) so the guest app can connect to it
 * and join the room in one step. All three are absent when the room is shared over a normal LAN.
 *
 * [fingerprint] is the lowercase hex SHA-256 of the master's TLS certificate (DER); the guest
 * pins the master's identity to it. It is null for the manual `host:port:pin` path, which then
 * trusts the master's certificate on first use for the session.
 */
data class JoinInfo(
    val host: String,
    val port: Int,
    val pin: String,
    val wifiSsid: String? = null,
    val wifiPassphrase: String? = null,
    val wifiSecurity: String? = null,
    val fingerprint: String? = null,
)

/**
 * Single source of truth for the join-link format carried by the master's QR code. The master
 * [build]s the link from its endpoint + PIN; the client [parse]s a scanned QR back into [JoinInfo].
 *
 * The link is a scheme-guarded URI — `parse` returns `null` for anything that is not a SyncStream
 * join link, so the client scanner silently ignores foreign QR codes instead of mis-connecting.
 *
 * Format: `syncstream://join?h=<host>&p=<port>&pin=<pin>&fp=<hex>[&ssid=<ssid>&pass=<pass>&wsec=<wpa2|wpa3|open>]`
 */
object JoinLink {
    const val SCHEME = "syncstream"
    const val HOST = "join"

    /**
     * Builds the QR payload. The certificate [fingerprint] pins the guest's TLS trust. The
     * optional Wi-Fi fields are only added when this room is shared over the master's local-only
     * hotspot; older clients ignore the unknown parameters.
     */
    fun build(
        host: String,
        port: Int,
        pin: String,
        wifiSsid: String? = null,
        wifiPassphrase: String? = null,
        wifiSecurity: String? = null,
        fingerprint: String? = null,
    ): String = Uri.Builder()
        .scheme(SCHEME)
        .authority(HOST)
        .appendQueryParameter("h", host)
        .appendQueryParameter("p", port.toString())
        .appendQueryParameter("pin", pin)
        .apply {
            if (!fingerprint.isNullOrBlank()) appendQueryParameter("fp", fingerprint)
            if (!wifiSsid.isNullOrBlank()) {
                appendQueryParameter("ssid", wifiSsid)
                if (!wifiPassphrase.isNullOrBlank()) appendQueryParameter("pass", wifiPassphrase)
                if (!wifiSecurity.isNullOrBlank()) appendQueryParameter("wsec", wifiSecurity)
            }
        }
        .build()
        .toString()

    fun parse(text: String): JoinInfo? {
        val uri = runCatching { Uri.parse(text) }.getOrNull() ?: return null
        if (!uri.scheme.equals(SCHEME, ignoreCase = true)) return null
        if (!uri.host.equals(HOST, ignoreCase = true)) return null
        val host = uri.getQueryParameter("h")?.takeIf { it.isNotBlank() } ?: return null
        val port = uri.getQueryParameter("p")?.toIntOrNull()?.takeIf { it in 1..65535 } ?: return null
        val pin = uri.getQueryParameter("pin")?.takeIf { it.isNotBlank() } ?: return null
        return JoinInfo(
            host = host,
            port = port,
            pin = pin,
            wifiSsid = uri.getQueryParameter("ssid")?.takeIf { it.isNotBlank() },
            wifiPassphrase = uri.getQueryParameter("pass")?.takeIf { it.isNotBlank() },
            wifiSecurity = uri.getQueryParameter("wsec")?.takeIf { it.isNotBlank() },
            fingerprint = uri.getQueryParameter("fp")?.takeIf { it.isNotBlank() },
        )
    }

    /**
     * A short, human-typeable form of a join link — `host:port:pin` — for manual entry on devices
     * without a camera (e.g. Android TV). This is what the master displays as its "manual code".
     */
    fun buildCode(host: String, port: Int, pin: String): String = "$host:$port:$pin"

    /**
     * Parses a manually-entered string. Accepts both the full QR URI ([parse]) and the compact
     * `host:port:pin` [buildCode] form. Returns null if it is neither a valid link nor a valid
     * code. The compact form carries no certificate fingerprint, so the guest then trusts the
     * master's certificate on first use for the session.
     */
    fun parseCode(text: String): JoinInfo? {
        val trimmed = text.trim()
        parse(trimmed)?.let { return it }
        val parts = trimmed.split(":")
        if (parts.size != 3) return null
        val host = parts[0].takeIf { it.isNotBlank() } ?: return null
        val port = parts[1].toIntOrNull()?.takeIf { it in 1..65535 } ?: return null
        val pin = parts[2].takeIf { it.isNotBlank() } ?: return null
        return JoinInfo(host, port, pin)
    }
}
