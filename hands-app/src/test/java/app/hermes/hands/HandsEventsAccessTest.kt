package app.hermes.hands

import android.app.Application
import android.content.Context
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * /v1/events carries phone events (battery, network, screen, scheduler, arm state, notifications). It needs a valid client
 * token, never a lease, and notification text only reaches the client the owner chose for notification sharing.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class HandsEventsAccessTest {
    private val ctx: Context get() = RuntimeEnvironment.getApplication()
    private val notification = JSONObject().put("delivery_id", "d1").put("package", "app.synthetic.mail").put("title", "Alex")
        .put("text", "Your code is 123456").put("category", "msg").put("content_mode", "full").put("captured_at_ms", 1234L)

    private fun engine() = HandsEventEngine(ctx, webhookStore = { ctx.getSharedPreferences("events-access-${System.nanoTime()}", Context.MODE_PRIVATE) })

    private fun request(port: Int, path: String = "/v1/events", token: String?): List<String> {
        Socket("127.0.0.1", port).use { sock ->
            sock.soTimeout = 3000
            val auth = if (token == null) "" else "Authorization: Bearer $token\r\n"
            sock.getOutputStream().write("GET $path HTTP/1.1\r\nHost: 127.0.0.1:$port\r\n$auth\r\n".toByteArray())
            val reader = BufferedReader(InputStreamReader(sock.getInputStream()))
            val lines = mutableListOf<String>()
            while (true) { val line = reader.readLine() ?: break; lines += line; if (line.isEmpty() && lines.size > 1) break }
            return lines
        }
    }

    private fun serverFor(engine: HandsEventEngine, valid: () -> Boolean = { true }) =
        HandsHttpServer({ if (it == "good" && valid()) ClientTokens.Client("c1", "Test") else null }, { ok() }, { _, _ -> ok() }, port = 0,
            streamEvents = { reader, listener -> engine.addClientStreamListener(reader.id, listener) })

    private fun listen(port: Int, ready: CountDownLatch, ended: CountDownLatch? = null) = Thread {
        runCatching { Socket("127.0.0.1", port).use { sock ->
            sock.soTimeout = 15_000
            sock.getOutputStream().write("GET /v1/events HTTP/1.1\r\nHost: 127.0.0.1:$port\r\nAuthorization: Bearer good\r\n\r\n".toByteArray())
            val reader = BufferedReader(InputStreamReader(sock.getInputStream()))
            while (true) {
                val line = reader.readLine() ?: break
                if (line.startsWith("event: ready")) { ready.countDown(); if (ended == null) break }
            }
        } }
        ended?.countDown()
    }.apply { isDaemon = true; start() }

    @Test fun theStreamRefusesRequestsWithoutAValidToken() {
        serverFor(engine()).use { server ->
            server.start()
            assertTrue(request(server.localPort, token = null).first().contains("401"))
            assertTrue(request(server.localPort, token = "bad").first().contains("401"))
            assertTrue(request(server.localPort, "/v1/events?types=notification", token = "").first().contains("401"))
        }
    }

    @Test fun anAuthenticatedClientCanListenWithoutAnyLease() {
        // No lease or arming exists in this server: a plain valid token is enough, by design.
        val ready = CountDownLatch(1)
        serverFor(engine()).use { server ->
            server.start()
            listen(server.localPort, ready)
            assertTrue(ready.await(3, TimeUnit.SECONDS))
        }
    }

    @Test fun aRevokedTokenEndsAnOpenStreamWithinSeconds() {
        val valid = java.util.concurrent.atomic.AtomicBoolean(true)
        val ready = CountDownLatch(1); val ended = CountDownLatch(1)
        serverFor(engine()) { valid.get() }.use { server ->
            server.start()
            listen(server.localPort, ready, ended)
            assertTrue(ready.await(3, TimeUnit.SECONDS))
            valid.set(false)
            assertTrue("a revoked client must not keep reading events", ended.await(6, TimeUnit.SECONDS))
        }
    }

    @Test fun onlyTheChosenClientSeesNotificationText() {
        val engine = engine()
        engine.mayReadNotificationContent = { it == "chosen" }
        val chosen = CopyOnWriteArrayList<JSONObject>(); val other = CopyOnWriteArrayList<JSONObject>()
        val a = engine.addClientStreamListener("chosen") { chosen += it }
        val b = engine.addClientStreamListener("someone-else") { other += it }
        engine.emit("notification", notification)
        engine.emit("battery", JSONObject().put("level_pct", 14))
        a(); b()
        assertEquals("Your code is 123456", chosen[0].getJSONObject("payload").getString("text"))
        assertEquals("app.synthetic.mail", chosen[0].getJSONObject("payload").getString("package"))
        val redacted = other[0].getJSONObject("payload")
        assertEquals("redacted", redacted.getString("content_mode"))
        assertEquals(setOf("content_mode", "captured_at_ms"), redacted.keys().asSequence().toSet())
        assertFalse(other[0].toString().contains("123456") || other[0].toString().contains("synthetic"))
        // Everything that is not a notification is the same for both.
        assertEquals(14, other[1].getJSONObject("payload").getInt("level_pct"))
        assertEquals(14, chosen[1].getJSONObject("payload").getInt("level_pct"))
    }

    @Test fun nobodyIsChosenByDefault() {
        val engine = engine()
        val seen = CopyOnWriteArrayList<JSONObject>()
        val off = engine.addClientStreamListener("anyone") { seen += it }
        engine.emit("notification", notification)
        off()
        assertEquals("redacted", seen.single().getJSONObject("payload").getString("content_mode"))
    }

    @Test fun pollingAppliesTheSameRule() {
        val engine = engine()
        engine.mayReadNotificationContent = { it == "chosen" }
        engine.emit("notification", notification)
        fun polled(client: String) = engine.execute("device.events.poll", client, JSONObject().put("types", JSONArray().put("notification"))) {}!!
            .getJSONArray("events").getJSONObject(0).getJSONObject("payload")
        assertEquals("Alex", polled("chosen").getString("title"))
        assertEquals("redacted", polled("someone-else").getString("content_mode"))
        assertFalse(polled("someone-else").has("title"))
    }

    private val scheduled = JSONObject().put("id", "job-1").put("action", "device.sms.send")
        .put("args", JSONObject().put("address", "+15550100").put("body", "Meet me at 6"))

    @Test fun aScheduledRunsArgumentsAreShownOnlyToTheClientThatScheduledItEvenWithSharingOff() {
        val engine = engine() // notification sharing is off by default: nobody is the chosen client
        val creator = CopyOnWriteArrayList<JSONObject>(); val other = CopyOnWriteArrayList<JSONObject>(); val sharing = CopyOnWriteArrayList<JSONObject>()
        engine.mayReadNotificationContent = { it == "sharing-client" }
        val a = engine.addClientStreamListener("creator") { creator += it }
        val b = engine.addClientStreamListener("someone-else") { other += it }
        val c = engine.addClientStreamListener("sharing-client") { sharing += it }
        engine.emit("scheduler", scheduled, owner = "creator")
        a(); b(); c()
        assertEquals("+15550100", creator.single().getJSONObject("payload").getJSONObject("args").getString("address"))
        for (seen in listOf(other.single(), sharing.single())) {
            val redacted = seen.getJSONObject("payload")
            assertEquals(setOf("id", "action", "content_mode"), redacted.keys().asSequence().toSet())
            assertEquals("job-1", redacted.getString("id"))
            assertFalse(seen.toString().contains("15550100") || seen.toString().contains("Meet me"))
        }
        // The internal owner marker never reaches any reader, the creator included.
        for (seen in creator + other + sharing) assertFalse(seen.toString(), seen.toString().contains("_owner") || seen.toString().contains("creator"))
    }

    @Test fun pollingAppliesTheSameOwnerRule() {
        val engine = engine()
        engine.emit("scheduler", scheduled, owner = "creator")
        fun polled(client: String) = engine.execute("device.events.poll", client, JSONObject().put("types", JSONArray().put("scheduler"))) {}!!
            .getJSONArray("events").getJSONObject(0)
        assertTrue(polled("creator").getJSONObject("payload").has("args"))
        assertFalse(polled("someone-else").getJSONObject("payload").has("args"))
        assertFalse(polled("someone-else").toString().contains("_owner"))
    }

    @Test fun aRunWhoseCreatorIsUnknownIsShownToNobody() {
        val engine = engine()
        engine.mayReadNotificationContent = { true }
        val seen = CopyOnWriteArrayList<JSONObject>()
        val off = engine.addClientStreamListener("anyone") { seen += it }
        engine.emit("scheduler", scheduled) // an older record with no creator
        off()
        assertFalse(seen.single().getJSONObject("payload").has("args"))
    }

    @Test fun otherEventTypesAreNeverChangedAndNeverCarryAnOwnerMarker() {
        val battery = JSONObject().put("type", "battery").put("payload", JSONObject().put("level_pct", 9))
        assertSame(battery, HandsEventEngine.forReader(battery, readerClientId = null, mayReadNotifications = false))
        val engine = engine()
        val seen = CopyOnWriteArrayList<JSONObject>()
        val off = engine.addClientStreamListener("anyone") { seen += it }
        engine.emit("battery", JSONObject().put("level_pct", 9), owner = "creator")
        off()
        assertEquals(9, seen.single().getJSONObject("payload").getInt("level_pct"))
        assertFalse(seen.single().has("_owner"))
    }
}
