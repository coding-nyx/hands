package app.hermes.hands.engine

import org.junit.Assert.*
import org.junit.Test

class ShizukuBindWatchdogTest {
    @Test fun stalledBindTimesOutAndBacksOffAutoRetryUntilCooldownOrReset() {
        var now = 1_000L
        val watchdog = ShizukuBindWatchdog(
            clock = { now },
            timeoutMs = 8_000L,
            retryBackoffMs = 30_000L,
        )

        assertTrue(watchdog.shouldAutoConnect(running = true, granted = true, alive = false))
        watchdog.onStartBind()
        assertTrue(watchdog.connecting)
        assertFalse(watchdog.timedOut)
        assertFalse(watchdog.shouldAutoConnect(running = true, granted = true, alive = false))

        // Before timeout -> still connecting
        now += 7_999L
        assertFalse(watchdog.checkTimeout(alive = false))
        assertTrue(watchdog.connecting)

        // At timeout -> expires, reports timedOut, suppresses auto-connect during backoff
        now += 1L
        assertTrue(watchdog.checkTimeout(alive = false))
        assertFalse(watchdog.connecting)
        assertTrue(watchdog.timedOut)
        assertFalse(watchdog.shouldAutoConnect(running = true, granted = true, alive = false))

        // Still inside 30s backoff
        now += 29_999L
        assertFalse(watchdog.shouldAutoConnect(running = true, granted = true, alive = false))

        // After 30s backoff -> allows retry
        now += 1L
        assertTrue(watchdog.shouldAutoConnect(running = true, granted = true, alive = false))

        // Successful bind clears both connecting and timedOut
        watchdog.onStartBind()
        watchdog.onBound()
        assertFalse(watchdog.connecting)
        assertFalse(watchdog.timedOut)
        assertFalse(watchdog.shouldAutoConnect(running = true, granted = true, alive = true))
    }
}
