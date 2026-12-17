package app.hermes.companion.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class IncomingCallsTest {
    private val origin = "http://100.64.0.1:9120"
    private val me = "dev_me"
    private val noon = 1_795_953_600_000L // 2026-11-29 12:00 UTC
    private val minute = 60_000L

    private fun invite(
        profile: String = "coder",
        trigger: CallTrigger = CallTrigger.CHAT,
        schedule: String = "",
        expires: Long = noon + 45_000,
        device: String = me,
        state: CallState = CallState.PENDING,
    ) = CallInvitation("inv_1", origin, device, profile, profile, "sess-1", "Deploy is blocked", "", false, trigger, schedule,
        state, noon, expires)

    private fun policy(
        enabled: Boolean = true,
        agents: Set<String> = setOf("coder"),
        schedules: Set<String> = setOf("daily"),
        quiet: QuietHours = QuietHours(),
        cleared: Map<String, Long> = emptyMap(),
    ) = CallPolicy(enabled, quiet, mapOf(origin to HostCallConsent(agents, schedules, cleared)))

    private fun verdict(
        invitation: CallInvitation = invite(),
        policy: CallPolicy = policy(),
        history: List<CallRecord> = emptyList(),
        now: Long = noon,
        offset: Int = 0,
        dnd: Boolean = false,
        busy: Boolean = false,
        testRequested: Boolean = false,
    ) = CallGuard.evaluate(invitation, me, policy, history, now, offset, dnd, busy, testRequested)

    private fun record(outcome: String, at: Long, profile: String = "coder", trigger: CallTrigger = CallTrigger.CHAT, rang: Boolean = true) =
        CallRecord("r$at$outcome", origin, profile, profile, "x", trigger, at, outcome, rang = rang)

    @Test fun consentIsOffByDefault() {
        assertFalse(CallPolicy().enabled)
        assertEquals(CallVerdict.CONSENT_OFF, verdict(policy = CallPolicy()))
        assertEquals(CallVerdict.CONSENT_OFF, verdict(policy = policy(enabled = false)))
        assertEquals(CallVerdict.RING, verdict())
    }

    @Test fun anAgentRingsOnlyWhenItsOwnSwitchIsOn() {
        assertEquals(CallVerdict.AGENT_NOT_ALLOWED, verdict(invite("writer")))
        assertEquals(CallVerdict.AGENT_NOT_ALLOWED, verdict(policy = policy(agents = emptySet())))
        // Consent for the same profile name on another host does not carry over.
        val other = CallPolicy(true, QuietHours(), mapOf("http://other:9120" to HostCallConsent(setOf("coder"))))
        assertEquals(CallVerdict.AGENT_NOT_ALLOWED, verdict(policy = other))
    }

    @Test fun aScheduleNeedsTheUserToMarkIt() {
        val sched = invite(trigger = CallTrigger.SCHEDULE, schedule = "daily")
        assertEquals(CallVerdict.RING, verdict(sched))
        assertEquals(CallVerdict.SCHEDULE_NOT_ALLOWED, verdict(invite(trigger = CallTrigger.SCHEDULE, schedule = "nightly")))
        assertEquals(CallVerdict.SCHEDULE_NOT_ALLOWED, verdict(invite(trigger = CallTrigger.SCHEDULE, schedule = "")))
        assertEquals(CallVerdict.AGENT_NOT_ALLOWED, verdict(sched, policy = policy(agents = emptySet())))
    }

    @Test fun wrongDeviceAndFinishedInvitationsAreInvalid() {
        assertEquals(CallVerdict.INVALID, verdict(invite(device = "dev_other")))
        assertEquals(CallVerdict.INVALID, verdict(invite(state = CallState.ANSWERED)))
        assertEquals(CallVerdict.INVALID, verdict(invite(state = CallState.CANCELLED)))
        assertEquals(CallVerdict.INVALID, verdict(invite(profile = "")))
    }

    @Test fun anExpiredInvitationNeverRings() {
        assertEquals(CallVerdict.EXPIRED, verdict(invite(expires = noon)))
        assertEquals(CallVerdict.EXPIRED, verdict(invite(expires = noon - 1)))
    }

    @Test fun quietHoursWrapMidnightAndFollowThePhoneTimeZone() {
        val quiet = QuietHours()
        val utc = 1_795_910_400_000L // 00:00 UTC that day
        fun at(hour: Int, offset: Int = 0) = quiet.contains(utc + hour * 60 * minute, offset)
        assertTrue(at(22)); assertTrue(at(23)); assertTrue(at(0)); assertTrue(at(7))
        assertFalse(at(8)); assertFalse(at(12)); assertFalse(at(21))
        assertTrue(at(17, offset = 330)) // 22:30 in India
        assertFalse(at(17, offset = 0))
        assertFalse(at(23, offset = -480)) // 15:00 in Los Angeles
        assertFalse(QuietHours(enabled = false).contains(utc, 0))
        assertFalse(QuietHours(startMinute = 600, endMinute = 600).contains(utc + 600 * minute, 0))
        assertTrue(QuietHours(startMinute = 780, endMinute = 840).contains(noon + 90 * minute, 0))
        assertEquals(CallVerdict.QUIET_HOURS, verdict(now = utc + 23 * 60 * minute, invitation = invite(expires = utc + 24 * 60 * minute)))
    }

    @Test fun quietHoursAreNeverOverriddenByUrgency() {
        val at = 1_795_910_400_000L + 23 * 60 * minute
        assertEquals(CallVerdict.QUIET_HOURS, verdict(invite(expires = at + 45_000).copy(urgent = true), now = at))
    }

    @Test fun parsesQuietHoursText() {
        assertEquals(1320, QuietHours.parse("22:00"))
        assertEquals(null, QuietHours.parse("24:00"))
        assertEquals(null, QuietHours.parse("8:00"))
        assertEquals("08:05", QuietHours.hhmm(485))
    }

    @Test fun doNotDisturbIsNeverOverridden() {
        assertEquals(CallVerdict.DND, verdict(dnd = true))
        assertEquals(CallVerdict.DND, verdict(invite(trigger = CallTrigger.TEST), dnd = true, testRequested = true))
    }

    @Test fun oneRingAtATimeAndNoRingDuringACall() {
        assertEquals(CallVerdict.BUSY, verdict(busy = true))
    }

    @Test fun hourlyAndDailyCapsAndCooldownOnThePhone() {
        val three = listOf(record("answered", noon - 50 * minute), record("answered", noon - 40 * minute), record("answered", noon - 30 * minute))
        assertEquals(CallVerdict.LOCAL_CAP, verdict(history = three))
        assertEquals(CallVerdict.RING, verdict(history = three, now = noon + 31 * minute, invitation = invite(expires = noon + 32 * minute)))
        val ten = (1..10).map { record("answered", noon - it * 70 * minute) }
        assertEquals(CallVerdict.LOCAL_CAP, verdict(history = ten))
        for (outcome in listOf("declined", "missed", "expired")) {
            assertEquals(outcome, CallVerdict.COOLDOWN, verdict(history = listOf(record(outcome, noon - 9 * minute))))
            assertEquals(outcome, CallVerdict.RING, verdict(history = listOf(record(outcome, noon - 11 * minute))))
        }
        assertEquals(CallVerdict.RING, verdict(history = listOf(record("answered", noon - 1 * minute))))
    }

    @Test fun refusedAndTestCallsDoNotCountAgainstTheLimits() {
        val blocked = (1..5).map { record("blocked", noon - it * minute, rang = false) }
        assertEquals(CallVerdict.RING, verdict(history = blocked))
        val tests = (1..5).map { record("declined", noon - (it * 15) * minute, trigger = CallTrigger.TEST) }
        assertEquals(CallVerdict.RING, verdict(history = tests))
    }

    @Test fun aTestCallNeedsOnlyTheMasterSwitchAndOnlyWhenTheUserAskedForOne() {
        val test = invite(profile = "", trigger = CallTrigger.TEST)
        assertEquals(CallVerdict.RING, verdict(test, policy = policy(agents = emptySet()), testRequested = true))
        assertEquals(CallVerdict.CONSENT_OFF, verdict(test, policy = CallPolicy(), testRequested = true))
        val night = 1_795_910_400_000L + 23 * 60 * minute
        assertEquals(CallVerdict.RING, verdict(test.copy(expiresAtMs = night + 45_000), now = night, testRequested = true))
    }

    @Test fun aHostCannotMakeATestCallOfItsOwnAccord() {
        // trigger "test" skips agent consent, caps, cooldown and quiet hours: without a test the user just asked for, it is invalid.
        val test = invite(profile = "coder", trigger = CallTrigger.TEST)
        assertEquals(CallVerdict.INVALID, verdict(test))
        assertEquals(CallVerdict.INVALID, verdict(test, policy = policy(agents = emptySet())))
        val night = 1_795_910_400_000L + 23 * 60 * minute
        assertEquals(CallVerdict.INVALID, verdict(test.copy(expiresAtMs = night + 45_000), now = night))
        assertEquals(CallVerdict.INVALID, verdict(test, history = (1..5).map { record("answered", noon - it * minute) }))
    }

    @Test fun twoMissesPauseTheAgentForADayUntilTheUserClearsIt() {
        val misses = listOf(record("missed", noon - 80 * minute), record("missed", noon - 70 * minute))
        assertEquals(CallVerdict.AGENT_PAUSED, verdict(history = misses))
        assertEquals(noon - 70 * minute + IncomingCallLimits.PAUSE_MS, CallGuard.pausedUntil(misses, origin, "coder", 0))
        // Another agent is unaffected; an answered call in between resets; the user can clear it; a day later it is over.
        assertEquals(CallVerdict.AGENT_NOT_ALLOWED, verdict(invite("writer"), history = misses))
        assertEquals(0L, CallGuard.pausedUntil(misses + record("answered", noon - 60 * minute), origin, "coder", 0))
        assertEquals(CallVerdict.RING, verdict(history = misses, policy = policy(cleared = mapOf("coder" to noon - 30 * minute))))
        val later = noon + 24 * 60 * minute
        assertEquals(CallVerdict.RING, verdict(invite(expires = later + 45_000), history = misses, now = later))
    }

    @Test fun aDeclineNeitherPausesNorResetsTheMissCount() {
        val history = listOf(record("missed", noon - 100 * minute), record("declined", noon - 90 * minute), record("missed", noon - 80 * minute))
        assertTrue(CallGuard.pausedUntil(history, origin, "coder", 0) > noon)
        val one = listOf(record("missed", noon - 100 * minute), record("declined", noon - 90 * minute))
        assertEquals(0L, CallGuard.pausedUntil(one, origin, "coder", 0))
    }

    @Test fun displayTextIsPlainAndCapped() {
        assertEquals("Hi there you", CallGuard.clean("Hi‮\nthere\u0000\t  you", 140))
        assertEquals(140, CallGuard.clean("x".repeat(400), 140).length)
        assertEquals("", CallGuard.clean("​‮  \n", 10))
    }

    @Test fun invitationCountdown() {
        assertEquals(30_000, invite().remainingMs(noon + 15_000))
        assertEquals(0, invite().remainingMs(noon + 90_000))
    }
}
