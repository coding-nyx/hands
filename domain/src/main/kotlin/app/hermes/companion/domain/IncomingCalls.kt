package app.hermes.companion.domain

/**
 * Incoming calls ("Hermes calls you"). The phone owns consent and limits: nothing the host sends can
 * start a call unless [CallGuard] says RING. Protocol: docs/protocol/calls.md.
 */
object IncomingCallLimits {
    const val RING_SECONDS = 45
    const val MAX_CALL_SECONDS = 20 * 60
    const val PER_HOUR = 3
    const val PER_DAY = 10
    const val COOLDOWN_MS = 10 * 60 * 1000L
    const val PAUSE_AFTER_MISSES = 2
    const val PAUSE_MS = 24 * 60 * 60 * 1000L
    const val HISTORY_KEEP = 100
    const val REASON_MAX = 140
    const val TEST_MIN_INTERVAL_MS = 30_000L
    const val DEFAULT_QUIET_START = 22 * 60
    const val DEFAULT_QUIET_END = 8 * 60
}

enum class CallTrigger(val wire: String) {
    CHAT("chat"), SCHEDULE("schedule"), TEST("test");

    companion object {
        fun parse(value: String?): CallTrigger? = entries.firstOrNull { it.wire == value }
    }
}

enum class CallState(val wire: String) {
    PENDING("pending"), RINGING("ringing"), ANSWERED("answered"), DECLINED("declined"),
    MISSED("missed"), EXPIRED("expired"), CANCELLED("cancelled");

    val terminal: Boolean get() = this != PENDING && this != RINGING

    companion object {
        fun parse(value: String?): CallState? = entries.firstOrNull { it.wire == value }
    }
}

/** What the host confirmed about one invitation. Display text is untrusted: plain text only, never an action. */
data class CallInvitation(
    val id: String,
    val origin: String,
    val deviceId: String,
    val profile: String,
    val agent: String,
    val sessionId: String,
    val reason: String,
    val context: String,
    val urgent: Boolean,
    val trigger: CallTrigger,
    val scheduleId: String,
    val state: CallState,
    val createdAtMs: Long,
    val expiresAtMs: Long,
    val ringSeconds: Int = IncomingCallLimits.RING_SECONDS,
    val maxCallSeconds: Int = IncomingCallLimits.MAX_CALL_SECONDS,
) {
    fun remainingMs(nowMs: Long): Long = (expiresAtMs - nowMs).coerceAtLeast(0)
}

data class QuietHours(
    val enabled: Boolean = true,
    val startMinute: Int = IncomingCallLimits.DEFAULT_QUIET_START,
    val endMinute: Int = IncomingCallLimits.DEFAULT_QUIET_END,
) {
    /** True when [nowMs] (in the phone's time zone, [utcOffsetMinutes]) falls inside the window; it may wrap midnight. */
    fun contains(nowMs: Long, utcOffsetMinutes: Int): Boolean {
        if (!enabled || startMinute == endMinute) return false
        val minute = Math.floorMod(Math.floorDiv(nowMs, 60_000L) + utcOffsetMinutes, 1440L).toInt()
        return if (startMinute < endMinute) minute in startMinute until endMinute else minute >= startMinute || minute < endMinute
    }

    fun startText(): String = hhmm(startMinute)
    fun endText(): String = hhmm(endMinute)

    companion object {
        fun hhmm(minute: Int): String = "%02d:%02d".format(minute / 60, minute % 60)
        fun parse(text: String): Int? {
            val match = Regex("^([01]\\d|2[0-3]):([0-5]\\d)$").matchEntire(text) ?: return null
            return match.groupValues[1].toInt() * 60 + match.groupValues[2].toInt()
        }
    }
}

/** What the user switched on for one host (a paired Hermes host). Agent and schedule ids are profile names / job ids. */
data class HostCallConsent(
    val agents: Set<String> = emptySet(),
    val schedules: Set<String> = emptySet(),
    /** When the user last re-enabled a paused agent, so a pause earlier than this no longer applies. */
    val pauseClearedAtMs: Map<String, Long> = emptyMap(),
)

/** Consent. Off by default; changed only on the phone. */
data class CallPolicy(
    val enabled: Boolean = false,
    val quiet: QuietHours = QuietHours(),
    val hosts: Map<String, HostCallConsent> = emptyMap(),
) {
    fun consentFor(origin: String): HostCallConsent = hosts[origin] ?: HostCallConsent()
}

/** One finished or refused invitation, kept on the phone for limits and the history list. */
data class CallRecord(
    val id: String,
    val origin: String,
    val profile: String,
    val agent: String,
    val reason: String,
    val trigger: CallTrigger,
    val atMs: Long,
    /** answered, declined, missed, expired or blocked (refused before ringing). */
    val outcome: String,
    /** For blocked records, why. */
    val detail: String = "",
    /** The phone actually rang: only these count against the limits. */
    val rang: Boolean = outcome != "blocked",
)

enum class CallVerdict(val reportReason: String?) {
    RING(null),
    INVALID("invalid"),
    EXPIRED("expired"),
    CONSENT_OFF("consent_off"),
    AGENT_NOT_ALLOWED("agent_not_allowed"),
    SCHEDULE_NOT_ALLOWED("agent_not_allowed"),
    AGENT_PAUSED("agent_paused"),
    BUSY("busy"),
    COOLDOWN("cooldown"),
    LOCAL_CAP("local_cap"),
    QUIET_HOURS("quiet_hours"),
    DND("dnd"),
    /** Android has this app's notifications off, so a call could not be shown. Not the user's miss. */
    NOTIFICATIONS_OFF("notifications_off"),
}

object CallGuard {
    private const val HOUR_MS = 60 * 60 * 1000L
    private const val DAY_MS = 24 * HOUR_MS

    /**
     * Whether a fetched invitation may ring. Every check runs on the phone; the host's own filter is only an early one.
     * [busy] is true while a call or another ring is live. [dndActive] means Do Not Disturb is filtering calls: never overridden.
     */
    fun evaluate(
        invitation: CallInvitation,
        ownDeviceId: String,
        policy: CallPolicy,
        history: List<CallRecord>,
        nowMs: Long,
        utcOffsetMinutes: Int,
        dndActive: Boolean,
        busy: Boolean,
        /** The user asked for a test call a moment ago and none was accepted yet. A host's say-so never counts. */
        testRequested: Boolean = false,
    ): CallVerdict {
        if (invitation.id.isBlank() || invitation.deviceId != ownDeviceId ||
            (invitation.profile.isBlank() && invitation.trigger != CallTrigger.TEST)) return CallVerdict.INVALID
        if (invitation.state.terminal) return CallVerdict.INVALID
        // A test call skips agent consent, caps, cooldown and quiet hours, so only one the user just requested on this phone qualifies.
        if (invitation.trigger == CallTrigger.TEST && !testRequested) return CallVerdict.INVALID
        if (invitation.expiresAtMs <= nowMs) return CallVerdict.EXPIRED
        if (!policy.enabled) return CallVerdict.CONSENT_OFF
        val test = invitation.trigger == CallTrigger.TEST
        if (!test) {
            val consent = policy.consentFor(invitation.origin)
            if (invitation.profile !in consent.agents) return CallVerdict.AGENT_NOT_ALLOWED
            if (invitation.trigger == CallTrigger.SCHEDULE &&
                (invitation.scheduleId.isBlank() || invitation.scheduleId !in consent.schedules)) return CallVerdict.SCHEDULE_NOT_ALLOWED
            if (pausedUntil(history, invitation.origin, invitation.profile, consent.pauseClearedAtMs[invitation.profile] ?: 0L) > nowMs) {
                return CallVerdict.AGENT_PAUSED
            }
        }
        if (busy) return CallVerdict.BUSY
        if (!test) {
            val real = history.filter { it.rang && it.trigger != CallTrigger.TEST }
            val last = real.filter { it.outcome == "declined" || it.outcome == "missed" || it.outcome == "expired" }.maxOfOrNull { it.atMs } ?: 0L
            if (last != 0L && nowMs < last + IncomingCallLimits.COOLDOWN_MS) return CallVerdict.COOLDOWN
            if (real.count { it.atMs > nowMs - HOUR_MS } >= IncomingCallLimits.PER_HOUR ||
                real.count { it.atMs > nowMs - DAY_MS } >= IncomingCallLimits.PER_DAY) return CallVerdict.LOCAL_CAP
            if (policy.quiet.contains(nowMs, utcOffsetMinutes)) return CallVerdict.QUIET_HOURS
        }
        if (dndActive) return CallVerdict.DND
        return CallVerdict.RING
    }

    /** End of the 24-hour pause after two consecutive misses by one agent, or 0 when it is not paused. */
    fun pausedUntil(history: List<CallRecord>, origin: String, profile: String, clearedAtMs: Long): Long {
        var misses = 0
        var lastMiss = 0L
        for (record in history.filter { it.rang && it.origin == origin && it.profile == profile && it.trigger != CallTrigger.TEST }
            .sortedByDescending { it.atMs }) {
            if (record.outcome == "answered") break
            if (record.outcome == "missed" || record.outcome == "expired") {
                misses++
                if (lastMiss == 0L) lastMiss = record.atMs
            }
        }
        if (misses < IncomingCallLimits.PAUSE_AFTER_MISSES || lastMiss <= clearedAtMs) return 0L
        return lastMiss + IncomingCallLimits.PAUSE_MS
    }

    /** Untrusted display text: no control or bidi characters, single spaces, capped. */
    fun clean(text: String, limit: Int): String {
        val spaced = buildString(text.length) {
            for (ch in text) append(if (ch.isISOControl() || ch in '​'..'‏' || ch in '‪'..'‮' || ch in '⁦'..'⁩' || ch == '﻿') ' ' else ch)
        }
        return spaced.replace(Regex("\\s+"), " ").trim().take(limit).trimEnd()
    }
}
