package app.hermes.companion.domain

import java.net.URI

/**
 * Rules for call push (UnifiedPush through the user's own ntfy server). A push is only a nudge: it carries an
 * invitation id, and the phone fetches the invitation from the authenticated host before anything rings.
 */
object CallPushPolicy {
    private val ID = Regex("^inv_[0-9a-f]{24}$")
    private const val MESSAGE_MAX_BYTES = 512

    /**
     * The server the user typed, reduced to scheme://host[:port], or null when it isn't usable: an empty setting means
     * no call push. Plain http is only for a private or Tailscale address, like every other connection in the app.
     */
    fun serverOrigin(input: String): String? {
        val text = input.trim().trimEnd('/')
        if (text.isBlank()) return null
        val uri = runCatching { URI(text) }.getOrNull() ?: return null
        val scheme = uri.scheme?.lowercase() ?: return null
        val host = uri.host?.lowercase() ?: return null
        if (scheme != "https" && scheme != "http") return null
        if (uri.userInfo != null || host.isBlank()) return null
        if (scheme == "http" && !OriginPolicy.privateHost(host)) return null
        val port = if (uri.port in 1..65535) ":${uri.port}" else ""
        return "$scheme://$host$port"
    }

    /** The endpoint a distributor gave us must live on the configured server, or we would hand the host a stranger's URL. */
    fun endpointAllowed(endpoint: String, server: String): Boolean {
        val wanted = serverOrigin(server) ?: return false
        val uri = runCatching { URI(endpoint.trim()) }.getOrNull() ?: return false
        if (uri.userInfo != null || uri.host.isNullOrBlank()) return false
        val port = if (uri.port in 1..65535) ":${uri.port}" else ""
        return "${uri.scheme?.lowercase()}://${uri.host.lowercase()}$port" == wanted
    }

    /** The invitation id inside a pushed message, or null. Anything else (other types, extra shapes, oversize) is ignored. */
    fun parseMessage(content: ByteArray): String? {
        if (content.isEmpty() || content.size > MESSAGE_MAX_BYTES) return null
        val text = runCatching { content.toString(Charsets.UTF_8) }.getOrNull() ?: return null
        val type = Regex("\"type\"\\s*:\\s*\"([^\"]*)\"").find(text)?.groupValues?.get(1)
        val id = Regex("\"id\"\\s*:\\s*\"([^\"]*)\"").find(text)?.groupValues?.get(1)
        if (type != "call.invite" || id == null || !ID.matches(id)) return null
        return id
    }
}
