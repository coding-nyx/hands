package app.hermes.hands.client

import org.json.JSONObject

/**
 * Whether Hands is known to be holding phone control.
 *
 * [UNKNOWN] means Companion could not read Hands (stopped, in Doze, restarting, credentials unreadable).
 * It is not "off": a Hands that re-arms by itself may be armed while Companion cannot see it.
 */
enum class HandsControl { OFF, ON, UNKNOWN }

/** How Companion and the installed Hands fit together. */
enum class HandsCompat {
    /** Hands did not say (older build or no status yet): nothing is blocked. */
    UNKNOWN,
    COMPATIBLE,
    /** Hands speaks an older protocol than this Companion supports. */
    UPDATE_HANDS,
    /** Hands needs a newer Companion (a newer protocol, or it names a minimum Companion build). */
    UPDATE_COMPANION,
}

/** Why the link to Hands is not healthy. [wire] is the code the host plugin and logs see; never shown to people. */
enum class HandsLinkError(val wire: String) {
    NOT_CONNECTED("hands_not_connected"),
    CREDENTIALS_UNAVAILABLE("hands_credentials_unavailable"),
    UNAUTHORIZED("hands_unauthorized"),
    UNREACHABLE("hands_unavailable"),
    INVALID_RESPONSE("hands_invalid_response"),
    INVALID_ENDPOINT("hands_invalid_endpoint"),
    RELEASE_UNCERTAIN("hands_release_uncertain"),
    OWNER_ACTIVE("hands_owner_active"),
    COMMAND_IN_PROGRESS("hands_command_in_progress"),
    OWNER_CHANGED("hands_owner_changed"),
    VERSION_MISMATCH("hands_version_mismatch"),
    /** Hands answered, but refused or failed the command. The code is Hands' own. */
    COMMAND_FAILED("hands_command_failed");

    companion object {
        fun fromWire(raw: String?): HandsLinkError? = entries.firstOrNull { it.wire == raw }
    }
}

data class ShizukuStatus(
    val installed: Boolean = false,
    val running: Boolean = false,
    val permissionGranted: Boolean = false,
    val bound: Boolean = false,
    val message: String = "",
)

/** Everything `/v1/status` says about Hands beyond whether control is on. Absent fields stay null. */
data class HandsStatusDetails(
    val protocolVersion: Int? = null,
    val appVersion: String? = null,
    val minCompanion: Int? = null,
    val alwaysOn: Boolean = false,
    val allowUnattendedRearm: Boolean? = null,
    val batteryUnrestricted: Boolean? = null,
    val consentApproved: Boolean = false,
    val effectiveTarget: String = "",
    val leaseSecondsLeft: Long? = null,
    val clientName: String = "",
    val permissions: Map<String, Boolean> = emptyMap(),
    val shizuku: ShizukuStatus? = null,
) {
    companion object {
        fun from(status: JSONObject): HandsStatusDetails = HandsStatusDetails(
            protocolVersion = status.intOrNull("protocol_version"),
            appVersion = status.optString("app_version").takeIf { it.isNotBlank() },
            minCompanion = status.intOrNull("min_companion"),
            alwaysOn = status.optBoolean("always_on", false),
            allowUnattendedRearm = status.booleanOrNull("allow_unattended_rearm"),
            batteryUnrestricted = status.booleanOrNull("battery_unrestricted"),
            consentApproved = status.optBoolean("consent_approved", false),
            effectiveTarget = status.optString("effective_target"),
            leaseSecondsLeft = status.longOrNull("expires_in_seconds")?.takeIf { it >= 0 },
            clientName = status.optString("client"),
            permissions = status.optJSONObject("permissions")?.let { rows ->
                rows.keys().asSequence().take(64).mapNotNull { key -> (rows.opt(key) as? Boolean)?.let { key to it } }.toMap()
            }.orEmpty(),
            shizuku = status.optJSONObject("shizuku")?.let {
                ShizukuStatus(it.optBoolean("installed"), it.optBoolean("running"), it.optBoolean("permission_granted"),
                    it.optBoolean("bound"), it.optString("message").take(200))
            },
        )

        private fun JSONObject.intOrNull(key: String): Int? = (opt(key) as? Number)?.toInt()
        private fun JSONObject.longOrNull(key: String): Long? = (opt(key) as? Number)?.toLong()
        private fun JSONObject.booleanOrNull(key: String): Boolean? = opt(key) as? Boolean
    }
}

/**
 * The Hands protocol range this Companion understands.
 *
 * Supported: protocol version 1 (`protocol_version` in `/v1/status`, present since the first standalone Hands).
 * A Hands may also name the oldest Companion build it works with (`min_companion`, a version code).
 * Nothing is blocked when Hands says nothing; a mismatch is only declared on evidence.
 */
object HandsProtocol {
    const val MIN_SUPPORTED = 1
    const val MAX_SUPPORTED = 1

    /** [companionVersion] of 0 or less means "unknown build": the minimum-build check is skipped. */
    fun evaluate(protocolVersion: Int?, minCompanion: Int?, companionVersion: Int): HandsCompat {
        if (protocolVersion == null && minCompanion == null) return HandsCompat.UNKNOWN
        if (minCompanion != null && companionVersion > 0 && companionVersion < minCompanion) return HandsCompat.UPDATE_COMPANION
        if (protocolVersion != null) {
            if (protocolVersion > MAX_SUPPORTED) return HandsCompat.UPDATE_COMPANION
            if (protocolVersion < MIN_SUPPORTED) return HandsCompat.UPDATE_HANDS
        }
        return HandsCompat.COMPATIBLE
    }
}

/**
 * The only place link problems become sentences. Plain, sentence case, no protocol words.
 * Raw wire codes (`hands_unavailable`, `bad_args`, ...) go to logs and the host plugin, never to the screen.
 */
object HandsLinkCopy {
    const val GENERIC = "Hands couldn't do that."

    fun message(error: HandsLinkError?): String? = when (error) {
        null -> null
        HandsLinkError.NOT_CONNECTED -> "Connect Hands to use phone control."
        HandsLinkError.CREDENTIALS_UNAVAILABLE -> "Companion can't read its connection to Hands. Open Hands and connect again."
        HandsLinkError.UNAUTHORIZED -> "Hands no longer recognises Companion. Open Hands and connect again."
        HandsLinkError.UNREACHABLE -> "Companion can't reach Hands. Open Hands to start it."
        HandsLinkError.INVALID_RESPONSE -> "Hands sent an answer Companion couldn't read. Open Hands and try again."
        HandsLinkError.INVALID_ENDPOINT -> "Companion can't use this Hands connection. Open Hands and connect again."
        HandsLinkError.RELEASE_UNCERTAIN -> "Companion couldn't confirm that phone control stopped. Open Hands and check."
        HandsLinkError.OWNER_ACTIVE -> "Phone control is still on. Stop it in Hands first."
        HandsLinkError.COMMAND_IN_PROGRESS -> "Hands is still working on a request. Try again in a moment."
        HandsLinkError.OWNER_CHANGED -> "Hands was reconnected while this was running. Try again."
        HandsLinkError.VERSION_MISMATCH -> "Companion and Hands need matching updates before they can work together."
        HandsLinkError.COMMAND_FAILED -> GENERIC
    }

    /** Any raw code, known or not, mapped to a sentence. Never returns the code itself. */
    fun message(raw: String?): String? {
        if (raw.isNullOrBlank()) return null
        HandsLinkError.fromWire(raw)?.let { return message(it) }
        return when (raw) {
            "privacy_active" -> "Hands paused phone control for private entry."
            "disarmed" -> "Phone control is off."
            "lease_mismatch" -> "Another controller holds phone control. Stop it in Hands, then try again."
            "lease_expired" -> "Phone control ran out of time. Turn it on again."
            "unauthorized" -> message(HandsLinkError.UNAUTHORIZED)
            "rate_limited" -> "Hands is busy. Try again in a moment."
            "recorder_disabled" -> "Recording isn't available in this version of Hands."
            else -> GENERIC
        }
    }

    /** Like [message], but only for problems with the link itself; null for Hands refusing one particular request. */
    fun linkMessage(raw: String?): String? = HandsLinkError.fromWire(raw)?.takeIf { it != HandsLinkError.COMMAND_FAILED }?.let(::message)

    fun updateNeeded(compat: HandsCompat): String? = when (compat) {
        HandsCompat.UPDATE_HANDS -> "Update Hands to keep using phone control."
        HandsCompat.UPDATE_COMPANION -> "Update Companion to keep using phone control."
        else -> null
    }

    // Messages for the coordinator's one-off notices, kept here so the words live in one place.
    const val CONNECT_FAILED = "Open Hands and approve Companion again."
    const val CONNECT_BLOCKED_BY_ACTIVE_CONTROL = "Phone control is still on in Hands. Stop it there, then connect again."
    const val DISCONNECT_BLOCKED = "Stop phone control in Hands before disconnecting."
    const val DISCONNECT_REFUSED = "Hands didn't accept the request, so Companion is still connected. Try again, or open Hands."
    const val DISCONNECT_ALREADY_REMOVED = "Disconnected. Hands had already removed this phone's access."
    const val DISCONNECT_LEFT_ACCESS = "Disconnected here, but Hands could not be reached to remove access. Remove Companion under Approved agents in Hands."
    const val STOP_BLOCKED = "Open Hands to stop phone control."
    const val NOT_INSTALLED = "Install Hands, then open it."
    const val HOST_REJECTED_DEVICE = "Hermes doesn't recognise this phone. Pair it again."
}
