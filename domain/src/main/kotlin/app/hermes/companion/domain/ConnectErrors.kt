package app.hermes.companion.domain

/** A connection failure in plain words, with the raw technical text kept for support. */
data class ConnectError(val summary: String, val detail: String?)

/**
 * Turns raw connect failures (exception messages, `401 · unauthorized`, internal sentinels)
 * into one sentence a non-technical person can act on. Unknown errors still say what to check.
 */
object ConnectErrors {
    fun describe(raw: String): ConnectError {
        val text = raw.trim()
        val lower = text.lowercase()
        val summary = when {
            text.isBlank() || lower == "origin required" -> "Enter your Hermes address first."
            lower == "username and password required" -> "Enter your username and password to sign in."
            lower.contains("cleartext") ->
                "This address isn't secure. Use an https:// address, or a private network address."
            lower.contains("unable to resolve host") || lower.contains("unknownhost") ||
                lower.contains("no address associated") ->
                "Couldn't find that address. Check it for typos and make sure this phone can reach your Hermes."
            lower.contains("timeout") || lower.contains("timed out") ->
                "Hermes didn't answer in time. Check that it's running and that this phone can reach it."
            lower.contains("refused") || lower.contains("failed to connect") || lower.contains("connectexception") ||
                lower.contains("network is unreachable") ->
                "Couldn't reach Hermes at that address. Check that it's running and the address is right."
            lower.contains("ssl") || lower.contains("certificate") || lower.contains("certpath") ||
                lower.contains("handshake") ->
                "This phone couldn't confirm the connection is secure. Check the address and the host's certificate."
            Regex("""\b(401|403)\b""").containsMatchIn(lower) || lower.contains("unauthorized") ||
                lower.contains("forbidden") || lower.contains("invalid credentials") ->
                "Hermes didn't accept that username or password."
            Regex("""\b404\b""").containsMatchIn(lower) -> "That address doesn't look like a Hermes dashboard."
            Regex("""\b5\d\d\b""").containsMatchIn(lower) -> "Hermes had a problem on its side. Try again in a moment."
            else -> "Couldn't connect to Hermes. Check the address and try again."
        }
        val detail = text.takeIf { it.isNotBlank() && it.lowercase() != "origin required" && it.lowercase() != "username and password required" }
        return ConnectError(summary, detail)
    }
}
