package app.hermes.hands.stream

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class, manifest = Config.NONE)
class HandsStreamControllerTest {
    @Test
    fun nacksFastControlWhenDisplayGenerationIsStaleOrOperatorQuietPeriodActive() {
        var elapsed = 10_000L
        var wall = 1_765_972_000_000L
        var released = 0
        val fence = StreamActionFence(
            elapsedClock = { elapsed },
            wallClock = { wall },
            pointerQuietPeriodMs = 400L,
            onEmergencyRelease = { released++ },
        )
        fence.updateDisplayGeneration(2)

        // Matching generation and fresh frame succeeds
        assertNull(fence.checkCommandAllowed(expectedGeneration = 2, frameCapturedAtMs = wall - 150L, maxFrameAgeMs = 2_000L))

        // Stale generation NACKs and releases held pointers
        val staleReason = fence.checkCommandAllowed(expectedGeneration = 1, frameCapturedAtMs = wall - 150L, maxFrameAgeMs = 2_000L)
        assertEquals("stale_generation", staleReason)
        assertEquals(1, released)

        // Excessively stale frame timestamp NACKs
        assertEquals("stale_frame", fence.checkCommandAllowed(expectedGeneration = 2, frameCapturedAtMs = wall - 5_000L, maxFrameAgeMs = 2_000L))
        assertEquals(2, released)

        // Human physical touch triggers quiet period NACK
        fence.recordPhysicalOperatorTouch()
        elapsed += 150L
        assertEquals("user_interrupt", fence.checkCommandAllowed(expectedGeneration = 2, frameCapturedAtMs = wall - 50L, maxFrameAgeMs = 2_000L))
        assertEquals(4, released) // 1 on touch + 1 on NACK

        // Quiet period elapses -> allowed again
        elapsed += 300L
        assertNull(fence.checkCommandAllowed(expectedGeneration = 2, frameCapturedAtMs = wall - 50L, maxFrameAgeMs = 2_000L))
    }

    @Test
    fun gateEvaluatorBlocksFramesWhenPrivacyOrProtectedPackageIsActive() {
        var privacy = false
        var fg = "com.android.settings"
        val gate = StreamSafetyGate(
            isArmed = { true },
            isPrivacyActive = { privacy },
            isPairingProtected = { false },
            foregroundPackage = { fg },
            protectedPackages = { setOf("com.chase.sig.android", "app.hermes.hands") },
        )
        assertNull(gate.blockReason())

        fg = "com.chase.sig.android"
        assertEquals("protected_package", gate.blockReason())

        fg = "com.android.settings"
        privacy = true
        assertEquals("privacy_active", gate.blockReason())
    }

    @Test
    fun duplexControlLoopAcksValidCommandAndNacksBlockedOrStaleCommand() {
        val dispatched = mutableListOf<Pair<String, JSONObject>>()
        val fence = StreamActionFence(elapsedClock = { 1_000L }, wallClock = { 2_000L })
        fence.updateDisplayGeneration(4)
        val gate = StreamSafetyGate(
            isArmed = { true },
            isPrivacyActive = { false },
            isPairingProtected = { false },
            foregroundPackage = { "com.android.settings" },
            protectedPackages = { setOf("app.hermes.hands") },
        )

        val inbound = (
            """{"op":"input.tap","cmd_id":"c1","x":360,"y":820,"display_generation":4,"frame_captured_at_ms":1950}""" + "\n" +
            """{"op":"input.tap","cmd_id":"c2","x":100,"y":200,"display_generation":3}""" + "\n"
        ).toByteArray(Charsets.UTF_8)
        val outbound = ByteArrayOutputStream()

        DuplexControlProcessor.processLines(
            input = ByteArrayInputStream(inbound),
            output = outbound,
            fence = fence,
            safetyGate = gate,
            onCursorUpdate = { _, _ -> },
            onRequestKeyframe = {},
            dispatchAction = { action, args ->
                dispatched += action to args
                JSONObject().put("ok", true)
            },
        )

        assertEquals(1, dispatched.size)
        assertEquals("device.click", dispatched[0].first)
        assertEquals(360.0, dispatched[0].second.getDouble("x"), 0.01)

        val responseStream = ByteArrayInputStream(outbound.toByteArray())
        val firstPacket = checkNotNull(FrameWireCodec.readPacket(responseStream))
        assertEquals(DisplayFramePacket.TYPE_EVENT, firstPacket.type)
        val firstJson = JSONObject(String(firstPacket.payload, Charsets.UTF_8))
        assertEquals("input.ack", firstJson.getString("op"))
        assertEquals("c1", firstJson.getString("cmd_id"))

        val secondPacket = checkNotNull(FrameWireCodec.readPacket(responseStream))
        val secondJson = JSONObject(String(secondPacket.payload, Charsets.UTF_8))
        assertEquals("input.nack", secondJson.getString("op"))
        assertEquals("c2", secondJson.getString("cmd_id"))
        assertEquals("stale_generation", secondJson.getString("reason"))
    }

    @Test
    fun terminalDisarmClosesControlLoopEvenOnStreamPing() {
        val fence = StreamActionFence(elapsedClock = { 1_000L }, wallClock = { 2_000L })
        val gate = StreamSafetyGate(
            isArmed = { false },
            isPrivacyActive = { false },
            isPairingProtected = { false },
            foregroundPackage = { "com.android.settings" },
            protectedPackages = { emptySet() },
        )
        val inbound = (
            """{"op":"stream.ping","cmd_id":"p1"}""" + "\n" +
            """{"op":"input.tap","cmd_id":"c1","x":10,"y":20}""" + "\n"
        ).toByteArray(Charsets.UTF_8)
        val outbound = ByteArrayOutputStream()

        var dispatched = 0
        DuplexControlProcessor.processLines(
            input = ByteArrayInputStream(inbound),
            output = outbound,
            fence = fence,
            safetyGate = gate,
            onCursorUpdate = { _, _ -> },
            onRequestKeyframe = {},
            dispatchAction = { _, _ -> dispatched++; JSONObject().put("ok", true) },
        )

        assertEquals(0, dispatched)
        val responseStream = ByteArrayInputStream(outbound.toByteArray())
        val firstPacket = checkNotNull(FrameWireCodec.readPacket(responseStream))
        val firstJson = JSONObject(String(firstPacket.payload, Charsets.UTF_8))
        assertEquals("stream.closed", firstJson.getString("op"))
        assertEquals("disarmed", firstJson.getString("reason"))
        assertNull(FrameWireCodec.readPacket(responseStream))
    }

    @Test
    fun malformedControlArgumentsEmitBadArgsNackInsteadOfCrashingLoop() {
        val fence = StreamActionFence(elapsedClock = { 1_000L }, wallClock = { 2_000L })
        val gate = StreamSafetyGate(
            isArmed = { true },
            isPrivacyActive = { false },
            isPairingProtected = { false },
            foregroundPackage = { "com.android.settings" },
            protectedPackages = { emptySet() },
        )
        val inbound = (
            """{"op":"input.tap","cmd_id":"bad1","x":"not-a-number"}""" + "\n" +
            """{"op":"stream.ping","cmd_id":"ok1"}""" + "\n"
        ).toByteArray(Charsets.UTF_8)
        val outbound = ByteArrayOutputStream()

        DuplexControlProcessor.processLines(
            input = ByteArrayInputStream(inbound),
            output = outbound,
            fence = fence,
            safetyGate = gate,
            onCursorUpdate = { _, _ -> },
            onRequestKeyframe = {},
            dispatchAction = { _, _ -> JSONObject().put("ok", true) },
        )

        val responseStream = ByteArrayInputStream(outbound.toByteArray())
        val nack = JSONObject(String(checkNotNull(FrameWireCodec.readPacket(responseStream)).payload, Charsets.UTF_8))
        assertEquals("input.nack", nack.getString("op"))
        assertEquals("bad1", nack.getString("cmd_id"))
        assertEquals("bad_args", nack.getString("reason"))

        val pong = JSONObject(String(checkNotNull(FrameWireCodec.readPacket(responseStream)).payload, Charsets.UTF_8))
        assertEquals("stream.pong", pong.getString("op"))
        assertEquals("ok1", pong.getString("cmd_id"))
    }

    @Test
    fun gateBlocksWhenDisplay0LockedOrForegroundUnknown() {
        var locked = true
        var fg: String? = "com.android.settings"
        val gate = StreamSafetyGate(
            isArmed = { true },
            isPrivacyActive = { false },
            isPairingProtected = { false },
            foregroundPackage = { fg },
            protectedPackages = { emptySet() },
            isDisplayLockedOrOff = { locked },
            requireKnownForeground = { true },
        )
        assertEquals("screen_locked", gate.blockReason())

        locked = false
        fg = null
        assertEquals("screen_unavailable", gate.blockReason())

        fg = "com.android.settings"
        assertNull(gate.blockReason())
    }
}
