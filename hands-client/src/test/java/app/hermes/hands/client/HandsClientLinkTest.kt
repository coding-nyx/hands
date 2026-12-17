package app.hermes.hands.client

import kotlinx.coroutines.test.runTest
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The Companion side of the Hands link against a fake Hands that answers with the real response shapes. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class HandsClientLinkTest {
    private lateinit var server: MockWebServer
    private lateinit var store: Store
    private var now = 1_000_000L
    private val snakeCase = Regex("[a-z]+_[a-z_]+")

    @Before fun setup() {
        server = MockWebServer().also { it.start() }
        val endpoint = server.url("/").toString().trimEnd('/')
        store = Store(HandsConnection(endpoint, "approved-secret"))
        endpointUnderTest = endpoint
    }
    @After fun teardown() { runCatching { server.shutdown() } }

    private lateinit var endpointUnderTest: String
    private fun client(companionVersion: Int = 10) = HandsClient(store, endpointAllowed = { it == endpointUnderTest },
        clock = { now }, companionVersion = companionVersion)

    private fun status(armed: Boolean, extra: String = "") =
        MockResponse().setBody("""{"ok":true,"result":{"service":"hands","protocol_version":1,"armed":$armed,"a11y_bound":true,
            "screen_control_available":true,"capabilities":["device.status"]$extra}}""")

    @Test fun `a selected Hands we have not asked yet is unknown, not off`() {
        val c = client()
        assertEquals(HandsControl.UNKNOWN, c.state.value.control)
        assertFalse(c.state.value.armed)
        assertNull(c.state.value.lastStatusAtMs)
    }

    @Test fun `nothing selected is simply off`() {
        store.clear()
        assertEquals(HandsControl.OFF, client().state.value.control)
    }

    @Test fun `armed Hands reads as on, disarmed as off, and the answer time is kept`() = runTest {
        val c = client()
        server.enqueue(status(true))
        val on = c.refresh()
        assertEquals(HandsControl.ON, on.control); assertTrue(on.armed); assertTrue(on.reachable)
        assertEquals(1_000_000L, on.lastStatusAtMs)
        assertNull(on.problem)

        now += 5_000
        server.enqueue(status(false))
        val off = c.refresh()
        assertEquals(HandsControl.OFF, off.control); assertFalse(off.armed)
        assertEquals(5_000L, 1_005_000L - 1_000_000L)
        assertEquals(1_005_000L, off.lastStatusAtMs)
        assertEquals(0L, off.statusAgeMs(1_005_000L))
    }

    @Test fun `losing Hands while armed becomes unknown, keeps the last seen state, and is never reported armed`() = runTest {
        val c = client()
        server.enqueue(status(true)); c.refresh()
        server.shutdown()
        now += 60_000
        val lost = c.refresh()
        assertEquals(HandsControl.UNKNOWN, lost.control)
        assertTrue(lost.controlUnknown)
        assertEquals(HandsControl.ON, lost.lastKnownControl)
        assertFalse("gating must not treat an unreadable Hands as armed", lost.armed)
        assertFalse(lost.reachable)
        assertEquals(HandsLinkError.UNREACHABLE, lost.linkError)
        assertEquals("hands_unavailable", lost.error)
        assertEquals(60_000L, lost.statusAgeMs(1_060_000L))
    }

    @Test fun `unknown then a disarmed answer is off`() = runTest {
        val c = client()
        server.enqueue(MockResponse().setResponseCode(500))
        assertEquals(HandsControl.UNKNOWN, c.refresh().control)
        server.enqueue(status(false))
        val back = c.refresh()
        assertEquals(HandsControl.OFF, back.control)
        assertEquals(HandsControl.OFF, back.lastKnownControl)
        assertNull(back.linkError)
    }

    @Test fun `unknown then an armed answer is on`() = runTest {
        val c = client()
        server.enqueue(MockResponse().setResponseCode(500))
        c.refresh()
        server.enqueue(status(true))
        assertEquals(HandsControl.ON, c.refresh().control)
    }

    @Test fun `a refused token is unauthorized, not unreachable`() = runTest {
        val c = client()
        server.enqueue(MockResponse().setResponseCode(401).setBody("""{"ok":false,"error":{"code":"unauthorized"}}"""))
        val s = c.refresh()
        assertEquals(HandsLinkError.UNAUTHORIZED, s.linkError)
        assertEquals(HandsControl.UNKNOWN, s.control)
        assertFalse(s.reachable)
    }

    @Test fun `an unreadable answer is an invalid response`() = runTest {
        val c = client()
        server.enqueue(MockResponse().setBody("<html>nope</html>"))
        assertEquals(HandsLinkError.INVALID_RESPONSE, c.refresh().linkError)
    }

    @Test fun `an unusable endpoint is reported as such`() = runTest {
        val c = HandsClient(store, endpointAllowed = { false }, clock = { now })
        val s = c.refresh()
        assertEquals(HandsLinkError.INVALID_ENDPOINT, s.linkError)
        assertEquals(HandsControl.UNKNOWN, s.control)
    }

    @Test fun `unreadable credentials are reported without a raw code`() = runTest {
        val broken = object : HandsConnectionStore {
            override fun load(): HandsConnection? = null
            override fun isSelected() = true
            override fun save(connection: HandsConnection) = Unit
            override fun clear() = Unit
        }
        val s = HandsClient(broken, clock = { now }).refresh()
        assertEquals(HandsLinkError.CREDENTIALS_UNAVAILABLE, s.linkError)
        assertEquals(HandsControl.UNKNOWN, s.control)
    }

    @Test fun `no failure path puts a raw code in the sentence people read`() = runTest {
        val states = mutableListOf<HandsClientState>()
        val c = client()
        server.enqueue(MockResponse().setResponseCode(401)); states += c.refresh()
        server.enqueue(MockResponse().setBody("garbage")); states += c.refresh()
        server.enqueue(status(true)); c.refresh()
        server.enqueue(MockResponse().setBody("""{"ok":false,"error":{"code":"bad_args","message":"x must be int"}}"""))
        val reply = c.command("device.click", "{}", "owner")
        states += c.state.value
        server.shutdown()
        states += c.refresh()
        assertEquals("bad_args", reply.errorCode) // the host plugin still sees Hands' own code
        for (s in states) {
            val text = requireNotNull(s.problem)
            assertFalse(text, snakeCase.containsMatchIn(text))
        }
    }

    @Test fun `a command failure from Hands keeps control as read`() = runTest {
        val c = client()
        server.enqueue(status(true)); c.refresh()
        server.enqueue(MockResponse().setBody("""{"ok":false,"error":{"code":"privacy_active","message":"private entry"}}"""))
        c.command("device.click", "{}", "owner")
        val s = c.state.value
        assertEquals(HandsControl.ON, s.control)
        assertTrue(s.reachable)
        assertEquals("Hands paused phone control for private entry.", s.problem)
    }

    @Test fun `protocol versions map to compatibility`() = runTest {
        fun statusWith(version: String) = MockResponse().setBody("""{"ok":true,"result":{"armed":false$version}}""")
        val c = client(companionVersion = 10)
        server.enqueue(statusWith(""))
        assertEquals(HandsCompat.UNKNOWN, c.refresh().compat)
        server.enqueue(statusWith(""","protocol_version":1"""))
        assertEquals(HandsCompat.COMPATIBLE, c.refresh().compat)
        server.enqueue(statusWith(""","protocol_version":2"""))
        assertEquals(HandsCompat.UPDATE_COMPANION, c.refresh().compat)
        server.enqueue(statusWith(""","protocol_version":0"""))
        assertEquals(HandsCompat.UPDATE_HANDS, c.refresh().compat)
        server.enqueue(statusWith(""","protocol_version":1,"min_companion":99"""))
        assertEquals(HandsCompat.UPDATE_COMPANION, c.refresh().compat)
    }

    @Test fun `status details are kept for the link screen`() = runTest {
        val c = client()
        server.enqueue(MockResponse().setBody("""{"ok":true,"result":${HandsLinkTest.REAL_STATUS}}"""))
        val s = c.refresh()
        assertEquals(1740L, s.details.leaseSecondsLeft)
        assertEquals(false, s.details.batteryUnrestricted)
        assertTrue(s.details.alwaysOn)
        assertEquals(setOf("device.status", "device.snapshot"), s.capabilities)
    }

    private fun okResult(json: String = "{}") = MockResponse().setBody("""{"ok":true,"result":$json}""")

    @Test fun `a success that does not state armed never turns unknown into off`() = runTest {
        val c = client()
        // Never asked yet: an agent command succeeds without saying anything about control.
        server.enqueue(okResult("""{"nodes":[]}"""))
        val s = c.command("device.snapshot", "{}", "owner").let { c.state.value }
        assertEquals(HandsControl.UNKNOWN, s.control)
        assertTrue(s.reachable)
        assertNull(s.lastKnownControl)
        assertEquals(1, server.requestCount)
        // Only a status reply decides.
        server.enqueue(status(true))
        assertEquals(HandsControl.ON, c.refresh().control)
    }

    @Test fun `after the link recovers a non-status success reads status straight away`() = runTest {
        val c = client()
        server.enqueue(status(true)); c.refresh()
        server.enqueue(MockResponse().setResponseCode(500)); c.refresh()
        assertEquals(HandsControl.UNKNOWN, c.state.value.control)
        assertEquals(HandsControl.ON, c.state.value.lastKnownControl)
        server.enqueue(okResult("""{"nodes":[]}"""))
        server.enqueue(status(false))
        c.command("device.snapshot", "{}", "owner")
        assertEquals(HandsControl.OFF, c.state.value.control)
        assertEquals(HandsControl.OFF, c.state.value.lastKnownControl)
        assertNull(c.state.value.linkError)
        assertEquals("status, failed status, command, status read right after it", 4, server.requestCount)
    }

    @Test fun `if the status read right after recovery fails the state stays unknown and keeps the last seen control`() = runTest {
        val c = client()
        server.enqueue(status(true)); c.refresh()
        server.enqueue(MockResponse().setResponseCode(500)); c.refresh()
        server.enqueue(okResult("{}"))
        server.enqueue(MockResponse().setResponseCode(500))
        c.command("device.snapshot", "{}", "owner")
        assertEquals(HandsControl.UNKNOWN, c.state.value.control)
        assertEquals(HandsControl.ON, c.state.value.lastKnownControl)
    }

    @Test fun `holdsControl follows the leases this client issued`() = runTest {
        val c = client()
        assertFalse(c.holdsControl())
        server.enqueue(okResult("""{"armed":true,"lease_id":"lease-a"}"""))
        c.command("device.arm", "{}", "host/profile")
        assertTrue(c.holdsControl())
        server.enqueue(okResult("""{"armed":false}"""))
        c.command("device.disarm", """{"lease_id":"lease-a"}""", "host/profile")
        assertFalse(c.holdsControl())
    }

    private class Store(private var connection: HandsConnection?) : HandsConnectionStore {
        override fun load() = connection
        override fun save(connection: HandsConnection) { this.connection = connection }
        override fun clear() { connection = null }
    }
}
