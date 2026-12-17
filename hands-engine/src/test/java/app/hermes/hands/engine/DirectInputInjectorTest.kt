package app.hermes.hands.engine

import org.junit.Assert.*
import org.junit.Test

class DirectInputInjectorTest {
    data class RecordedMotion(
        val displayId: Int,
        val action: Int,
        val downTime: Long,
        val eventTime: Long,
        val x: Float,
        val y: Float,
    )

    data class RecordedKey(
        val displayId: Int,
        val action: Int,
        val eventTime: Long,
        val keyCode: Int,
    )

    @Test
    fun statefulTouchLifecycleTracksDownMoveAndReleaseAll() {
        var now = 1_000L
        val events = mutableListOf<RecordedMotion>()
        val injector = DirectInputInjector(
            motionSink = { displayId, action, downTime, eventTime, x, y ->
                events += RecordedMotion(displayId, action, downTime, eventTime, x, y)
                true
            },
            keySink = { _, _, _, _ -> true },
            clock = { now },
            sleeper = { delta -> now += delta },
        )

        assertTrue(injector.touch(displayId = 34, phase = "down", x = 120f, y = 340f))
        now += 16L
        assertTrue(injector.touch(displayId = 34, phase = "move", x = 180f, y = 400f))
        assertEquals(2, events.size)
        assertEquals(DirectInputInjector.ACTION_DOWN, events[0].action)
        assertEquals(DirectInputInjector.ACTION_MOVE, events[1].action)
        assertEquals(events[0].downTime, events[1].downTime)

        // Emergency disarm / NACK releases active pointer with ACTION_CANCEL
        injector.releaseAll()
        assertEquals(3, events.size)
        assertEquals(DirectInputInjector.ACTION_CANCEL, events[2].action)
        assertEquals(34, events[2].displayId)
    }

    @Test
    fun moveAndUpWithoutActiveDownFailClosed() {
        val injector = DirectInputInjector(
            motionSink = { _, _, _, _, _, _ -> true },
            keySink = { _, _, _, _ -> true },
            clock = { 500L },
            sleeper = {},
        )
        assertFalse(injector.touch(displayId = 34, phase = "move", x = 10f, y = 20f))
        assertFalse(injector.touch(displayId = 34, phase = "up", x = 10f, y = 20f))
        assertTrue(injector.touch(displayId = 34, phase = "cancel", x = 0f, y = 0f))
    }

    @Test
    fun tapAndKeyEmitPairedDownAndUpOnTargetDisplay() {
        var now = 5_000L
        val motions = mutableListOf<RecordedMotion>()
        val keys = mutableListOf<RecordedKey>()
        val injector = DirectInputInjector(
            motionSink = { displayId, action, downTime, eventTime, x, y ->
                motions += RecordedMotion(displayId, action, downTime, eventTime, x, y)
                true
            },
            keySink = { displayId, action, eventTime, keyCode ->
                keys += RecordedKey(displayId, action, eventTime, keyCode)
                true
            },
            clock = { now },
            sleeper = { delta -> now += delta },
        )

        assertTrue(injector.tap(displayId = 9, x = 250f, y = 640f))
        assertEquals(listOf(DirectInputInjector.ACTION_DOWN, DirectInputInjector.ACTION_UP), motions.map { it.action })
        assertTrue(motions.all { it.displayId == 9 })

        assertTrue(injector.key(displayId = 9, keyCode = 4))
        assertEquals(2, keys.size)
        assertEquals(9, keys[0].displayId)
        assertEquals(4, keys[0].keyCode)
    }

    @Test
    fun interpolatedSwipeEmitsDownIntermediateMovesAndUpOnTargetDisplay() {
        var now = 2_000L
        val events = mutableListOf<RecordedMotion>()
        val injector = DirectInputInjector(
            motionSink = { displayId, action, downTime, eventTime, x, y ->
                events += RecordedMotion(displayId, action, downTime, eventTime, x, y)
                true
            },
            keySink = { _, _, _, _ -> true },
            clock = { now },
            sleeper = { delta -> now += delta },
        )

        assertTrue(injector.swipe(displayId = 12, x1 = 100f, y1 = 200f, x2 = 100f, y2 = 600f, durationMs = 80))
        assertTrue(events.size >= 4)
        assertEquals(DirectInputInjector.ACTION_DOWN, events.first().action)
        assertEquals(DirectInputInjector.ACTION_UP, events.last().action)
        assertTrue(events.all { it.displayId == 12 })
        assertEquals(600f, events.last().y, 0.01f)
    }

    @Test
    fun rejectsNonFiniteCoordinatesAndResolvesFallbackInputManager() {
        val injector = DirectInputInjector(
            motionSink = { _, _, _, _, _, _ -> true },
            keySink = { _, _, _, _ -> true },
            clock = { 100L },
            sleeper = {},
        )
        assertFalse(injector.touch(displayId = 1, phase = "down", x = Float.NaN, y = 10f))
        assertFalse(injector.touch(displayId = 1, phase = "down", x = 10f, y = Float.POSITIVE_INFINITY))
        assertNull(DirectInputInjector.resolveInjectorFromClassNames("no.such.InputManagerGlobal", "no.such.InputManager"))
    }
}
