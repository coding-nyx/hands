package app.hermes.hands

import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.URI

/**
 * Where Hands may send phone events. Rules, in order:
 *  - only `http` and `https`, no user name or password in the address;
 *  - loopback, link-local, multicast and unspecified addresses never qualify as public hosts and the last three are refused outright;
 *  - plain `http` is allowed only to loopback, a private LAN (RFC 1918, fc00::/7), or Tailscale (100.64.0.0/10, `*.ts.net`);
 *  - everything else must use `https`;
 *  - a destination host:port the phone owner has not approved in Hands never receives an event (see [HandsEventEngine]).
 *
 * Syntax only: this never resolves a name. [resolvedAddressAllowed] re-checks the real addresses right before a delivery.
 * Rejections are typed codes (the message of an [IllegalStateException]) so agents get a stable error, not prose.
 */
internal object WebhookPolicy {
    enum class HostClass { LOOPBACK, PRIVATE, TAILSCALE, PUBLIC, BLOCKED, INVALID }

    /**
     * A validated destination. [authority] is `scheme://host:port` with the port spelled out; it is what the owner
     * approves, so approving `https://hooks.example.com:443` never covers `http://hooks.example.com:80`.
     */
    data class Destination(val url: String, val scheme: String, val host: String, val port: Int, val hostClass: HostClass) {
        val authority: String get() = if (':' in host) "$scheme://[$host]:$port" else "$scheme://$host:$port"
    }

    const val INVALID_URL = "invalid_webhook_url"
    const val CREDENTIALS = "webhook_url_credentials"
    const val REQUIRES_HTTPS = "webhook_requires_https"
    const val HOST_NOT_ALLOWED = "webhook_host_not_allowed"

    fun parse(raw: String): Destination {
        val text = raw.trim()
        if (text.isEmpty() || text.length > 2048 || text.any { it.code <= 32 || it.code >= 127 }) throw IllegalStateException(INVALID_URL)
        val uri = try { URI(text) } catch (_: Exception) { throw IllegalStateException(INVALID_URL) }
        val scheme = uri.scheme?.lowercase() ?: throw IllegalStateException(INVALID_URL)
        if (scheme != "http" && scheme != "https") throw IllegalStateException(INVALID_URL)
        if (uri.rawUserInfo != null) throw IllegalStateException(CREDENTIALS)
        val host = (uri.host ?: throw IllegalStateException(INVALID_URL)).removeSurrounding("[", "]").lowercase().removeSuffix(".")
        val port = if (uri.port == -1) (if (scheme == "https") 443 else 80) else uri.port
        if (port !in 1..65535 || host.isEmpty()) throw IllegalStateException(INVALID_URL)
        val hostClass = classify(host)
        when {
            hostClass == HostClass.INVALID -> throw IllegalStateException(INVALID_URL)
            hostClass == HostClass.BLOCKED -> throw IllegalStateException(HOST_NOT_ALLOWED)
            scheme == "http" && hostClass == HostClass.PUBLIC -> throw IllegalStateException(REQUIRES_HTTPS)
        }
        return Destination(text, scheme, host, port, hostClass)
    }

    fun classify(host: String): HostClass {
        if (':' in host) {
            if (!host.matches(Regex("[0-9a-f:.]+"))) return HostClass.INVALID
            val address = runCatching { InetAddress.getByName(host) }.getOrNull() ?: return HostClass.INVALID
            return classify(address)
        }
        val labels = host.split('.')
        // A numeric last label is an IPv4 address (WHATWG rule). Only the canonical dotted form is accepted, so
        // 2130706433, 0x7f.1, 127.1 and 0177.0.0.1 are refused instead of being guessed at.
        if (labels.last().all { it.isDigit() } || labels.last().startsWith("0x")) {
            val octets = labels.map { part -> part.takeIf { it.matches(Regex("0|[1-9][0-9]{0,2}")) }?.toInt() }
            if (labels.size != 4 || octets.any { it == null || it > 255 }) return HostClass.INVALID
            return classify(InetAddress.getByAddress(ByteArray(4) { octets[it]!!.toByte() }))
        }
        if (host.length > 253 || labels.any { !it.matches(Regex("[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?")) }) return HostClass.INVALID
        return when {
            host == "localhost" || host.endsWith(".localhost") -> HostClass.LOOPBACK
            host.endsWith(".ts.net") -> HostClass.TAILSCALE
            else -> HostClass.PUBLIC
        }
    }

    fun classify(address: InetAddress): HostClass {
        val b = address.address
        return when (address) {
            is Inet4Address -> {
                val a = b[0].toInt() and 0xff
                val c = b[1].toInt() and 0xff
                when {
                    a == 127 -> HostClass.LOOPBACK
                    a == 10 || (a == 172 && c in 16..31) || (a == 192 && c == 168) -> HostClass.PRIVATE
                    a == 100 && c in 64..127 -> HostClass.TAILSCALE
                    a == 0 || (a == 169 && c == 254) || a >= 224 -> HostClass.BLOCKED
                    else -> HostClass.PUBLIC
                }
            }
            is Inet6Address -> {
                val first = b[0].toInt() and 0xff
                val second = b[1].toInt() and 0xff
                when {
                    address.isLoopbackAddress -> HostClass.LOOPBACK
                    address.isAnyLocalAddress || first == 0xff || (first == 0xfe && (second and 0xc0) == 0x80) -> HostClass.BLOCKED
                    (first and 0xfe) == 0xfc -> HostClass.PRIVATE // fc00::/7, which includes Tailscale's fd7a:115c:a1e0::/48
                    else -> HostClass.PUBLIC
                }
            }
            else -> HostClass.INVALID
        }
    }

    /** The addresses a name really resolved to, checked right before connecting (a name can change after approval). */
    fun resolvedAddressAllowed(destination: Destination, addresses: List<InetAddress>): Boolean {
        if (addresses.isEmpty()) return false
        val classes = addresses.map(::classify)
        if (classes.any { it == HostClass.BLOCKED || it == HostClass.INVALID }) return false
        return destination.scheme == "https" || classes.none { it == HostClass.PUBLIC }
    }
}
