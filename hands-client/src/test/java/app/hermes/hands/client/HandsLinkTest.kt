package app.hermes.hands.client

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class HandsLinkTest {
    private val snakeCase = Regex("[a-z]+_[a-z_]+")

    private val everyWireCode = HandsLinkError.entries.map { it.wire } +
        listOf("privacy_active", "disarmed", "lease_mismatch", "lease_expired", "unauthorized", "rate_limited",
            "recorder_disabled", "bad_args", "a11y_unavailable", "something_new_in_a_later_hands")

    @Test fun `no wire code ever reaches the screen copy`() {
        for (error in HandsLinkError.entries) {
            val text = requireNotNull(HandsLinkCopy.message(error))
            assertFalse("$error: $text", snakeCase.containsMatchIn(text))
            assertFalse(text.contains(error.wire))
            assertTrue("sentence case with a full stop: $text", text.first().isUpperCase() && text.endsWith("."))
        }
        for (code in everyWireCode) {
            val text = HandsLinkCopy.message(code)!!
            assertFalse("$code -> $text", snakeCase.containsMatchIn(text))
            assertFalse(text.contains(code))
        }
    }

    @Test fun `unknown codes fall back to one generic sentence`() {
        assertEquals(HandsLinkCopy.GENERIC, HandsLinkCopy.message("bad_args"))
        assertEquals(HandsLinkCopy.GENERIC, HandsLinkCopy.message("something_new_in_a_later_hands"))
        assertNull(HandsLinkCopy.message(null as String?))
        assertNull(HandsLinkCopy.message(""))
        assertNull(HandsLinkCopy.message(null as HandsLinkError?))
    }

    @Test fun `lease problems say who holds control, not that time ran out`() {
        assertEquals("Another controller holds phone control. Stop it in Hands, then try again.", HandsLinkCopy.message("lease_mismatch"))
        assertEquals("Phone control ran out of time. Turn it on again.", HandsLinkCopy.message("lease_expired"))
    }

    @Test fun `one-off notices are plain too`() {
        val notices = listOf(HandsLinkCopy.CONNECT_FAILED, HandsLinkCopy.CONNECT_BLOCKED_BY_ACTIVE_CONTROL,
            HandsLinkCopy.DISCONNECT_BLOCKED, HandsLinkCopy.STOP_BLOCKED, HandsLinkCopy.NOT_INSTALLED, HandsLinkCopy.HOST_REJECTED_DEVICE)
        notices.forEach { assertFalse(it, snakeCase.containsMatchIn(it)) }
    }

    @Test fun `wire codes keep their spelling for the host plugin`() {
        // The plugin maps `hands_unavailable` to a hint; renaming it would silently lose that.
        assertEquals("hands_unavailable", HandsLinkError.UNREACHABLE.wire)
        assertEquals("hands_unauthorized", HandsLinkError.UNAUTHORIZED.wire)
        assertEquals(HandsLinkError.UNREACHABLE, HandsLinkError.fromWire("hands_unavailable"))
        assertNull(HandsLinkError.fromWire("nope"))
    }

    @Test fun `protocol evaluation covers the supported range`() {
        val range = HandsProtocol.MIN_SUPPORTED..HandsProtocol.MAX_SUPPORTED
        assertEquals(HandsCompat.UNKNOWN, HandsProtocol.evaluate(null, null, 10))
        for (version in range) assertEquals(HandsCompat.COMPATIBLE, HandsProtocol.evaluate(version, null, 10))
        assertEquals(HandsCompat.UPDATE_COMPANION, HandsProtocol.evaluate(HandsProtocol.MAX_SUPPORTED + 1, null, 10))
        assertEquals(HandsCompat.UPDATE_HANDS, HandsProtocol.evaluate(HandsProtocol.MIN_SUPPORTED - 1, null, 10))
    }

    @Test fun `minimum companion build is honoured only when this build is known`() {
        assertEquals(HandsCompat.UPDATE_COMPANION, HandsProtocol.evaluate(1, 20, 10))
        assertEquals(HandsCompat.COMPATIBLE, HandsProtocol.evaluate(1, 20, 20))
        assertEquals(HandsCompat.COMPATIBLE, HandsProtocol.evaluate(1, 20, 0))
        assertEquals(HandsCompat.COMPATIBLE, HandsProtocol.evaluate(null, 5, 10))
    }

    @Test fun `update states have plain copy and compatible ones none`() {
        assertEquals("Update Hands to keep using phone control.", HandsLinkCopy.updateNeeded(HandsCompat.UPDATE_HANDS))
        assertEquals("Update Companion to keep using phone control.", HandsLinkCopy.updateNeeded(HandsCompat.UPDATE_COMPANION))
        assertNull(HandsLinkCopy.updateNeeded(HandsCompat.COMPATIBLE))
        assertNull(HandsLinkCopy.updateNeeded(HandsCompat.UNKNOWN))
    }

    @Test fun `status details read the real Hands status shape`() {
        val details = HandsStatusDetails.from(JSONObject(REAL_STATUS))
        assertEquals(1, details.protocolVersion)
        assertTrue(details.alwaysOn)
        assertEquals(true, details.allowUnattendedRearm)
        assertEquals(false, details.batteryUnrestricted)
        assertEquals(1740L, details.leaseSecondsLeft)
        assertEquals("agent", details.effectiveTarget)
        assertEquals(true, details.permissions["notifications"])
        assertEquals(false, details.permissions["contacts"])
        assertEquals(true, details.shizuku?.installed)
        assertNull(details.minCompanion)
    }

    @Test fun `an old status without the new fields leaves them unset`() {
        val details = HandsStatusDetails.from(JSONObject("""{"armed":false}"""))
        assertNull(details.protocolVersion)
        assertNull(details.leaseSecondsLeft)
        assertNull(details.batteryUnrestricted)
        assertTrue(details.permissions.isEmpty())
        assertNull(details.shizuku)
    }

    companion object {
        /** Mirrors HandsRuntime.status() / docs/protocol/hands-http-api.md. */
        const val REAL_STATUS = """{"service":"hands","protocol_version":1,"always_on":true,"allow_unattended_rearm":true,
            "battery_unrestricted":false,"armed":true,"consent_approved":true,"backend":"accessibility","target":"auto",
            "effective_target":"agent","expires_in_seconds":1740,"a11y_bound":true,"screen_control_available":true,
            "protected_packages":[],"keep_awake":{"enabled":false},"privacy_active":false,"client":"Hermes Companion",
            "capabilities":["device.status","device.snapshot"],"permissions":{"notifications":true,"contacts":false},
            "lanes":"l0+l1","agent_screen":{"active":false},
            "shizuku":{"installed":true,"running":false,"permission_granted":false,"bound":false,"message":"Not running"}}"""
    }
}
