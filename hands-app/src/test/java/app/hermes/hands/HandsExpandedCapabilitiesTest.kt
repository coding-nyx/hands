package app.hermes.hands

import android.app.Application
import android.content.Context
import app.hermes.hands.engine.ShizukuController
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [35],
    application = Application::class,
    instrumentedPackages = ["app.hermes.hands"],
    shadows = [HandsExpandedCapabilitiesTest.NoCredentials::class],
)
class HandsExpandedCapabilitiesTest {

    @Implements(ClientTokens::class, isInAndroidSdk = false)
    class NoCredentials {
        @Implementation fun __constructor__(context: Context) = Unit
        @Implementation fun clients(): List<ClientTokens.Client> = emptyList()
    }

    @Test fun uiMacrosWaitForScrollUntilAndBatchWorkLocally() {
        var calls = 0
        var snapCount = 0
        val acted = mutableListOf<Pair<String, JSONObject>>()

        val waitResult = HandsUiMacros.execute(
            action = "device.ui.wait_for",
            args = JSONObject().put("text", "Confirm").put("timeout_ms", 1500).put("poll_ms", 100),
            checkAllowed = {},
            snapshotFn = {
                calls++
                val text = if (calls >= 2) "Confirm Order" else "Loading..."
                JSONObject()
                    .put("snapshot_id", "snap-$calls")
                    .put("app", "com.example.shop")
                    .put("nodes", JSONArray().put(JSONObject().put("ref", "e1").put("text", text).put("clickable", true)))
            },
            actionFn = { _, _ -> JSONObject() },
        )
        assertTrue(waitResult.getBoolean("matched"))
        assertEquals("Confirm Order", waitResult.getJSONObject("node").getString("text"))

        val scrollResult = HandsUiMacros.execute(
            action = "device.ui.scroll_until",
            args = JSONObject().put("resource_id", "item_42").put("direction", "down").put("max_scrolls", 4).put("settle_ms", 100),
            checkAllowed = {},
            snapshotFn = {
                snapCount++
                val id = if (snapCount >= 3) "com.example:id/item_42" else "com.example:id/item_$snapCount"
                JSONObject()
                    .put("snapshot_id", "s-$snapCount")
                    .put("app", "com.example")
                    .put("nodes", JSONArray().put(JSONObject().put("ref", "e2").put("resource_id", id).put("text", "Row")))
            },
            actionFn = { act, obj -> acted.add(act to obj); JSONObject().put("scrolled", true) },
        )
        assertTrue(scrollResult.getBoolean("found"))
        assertEquals(2, scrollResult.getInt("scrolls"))

        acted.clear()
        val batchResult = HandsUiMacros.execute(
            action = "device.ui.batch",
            args = JSONObject().put(
                "steps",
                JSONArray()
                    .put(JSONObject().put("action", "device.click").put("args", JSONObject().put("find_text", "Continue")))
                    .put(JSONObject().put("action", "device.wait").put("args", JSONObject().put("ms", 10))),
            ),
            checkAllowed = {},
            snapshotFn = {
                JSONObject()
                    .put("snapshot_id", "batch-snap")
                    .put("app", "com.example")
                    .put("nodes", JSONArray().put(JSONObject().put("ref", "e7").put("text", "Continue")))
            },
            actionFn = { act, obj -> acted.add(act to obj); JSONObject().put("clicked", true) },
        )
        assertTrue(batchResult.getBoolean("ok"))
        assertEquals(2, batchResult.getInt("completed"))
        assertEquals("device.click", acted.single().first)
        assertEquals("e7", acted.single().second.getString("ref"))
        assertEquals("batch-snap", acted.single().second.getString("snapshot_id"))
    }

    @Test fun eventEngineEmitsPollsStreamsAndManagesWebhooks() {
        val ctx = RuntimeEnvironment.getApplication()
        val engine = HandsEventEngine(ctx, webhookStore = { ctx.getSharedPreferences("test-webhooks", Context.MODE_PRIVATE) })
        val received = CopyOnWriteArrayList<JSONObject>()
        val unsub = engine.addStreamListener { received.add(it) }
        try {
            val subRes = engine.execute("device.events.subscribe", "c1", JSONObject().put("events", JSONArray(listOf("battery", "notification")))) {}
            assertEquals(2, subRes!!.getJSONArray("subscribed").length())

            engine.emit("battery", JSONObject().put("level_pct", 14).put("charging", false))
            engine.emit("network", JSONObject().put("connected", true).put("transports", "wifi"))
            assertEquals(2, received.size)

            val polled = engine.execute("device.events.poll", "c1", JSONObject().put("types", JSONArray(listOf("battery")))) {}!!
            assertEquals(1, polled.getInt("count"))
            assertEquals(14, polled.getJSONArray("events").getJSONObject(0).getJSONObject("payload").getInt("level_pct"))

            val setHook = engine.execute(
                "device.webhooks.set",
                "c1",
                JSONObject().put("id", "hk-1").put("url", "http://127.0.0.1:9120/companion/hands/event").put("secret", "s3cr3t").put("target_type", "hermes"),
            ) {}!!
            assertFalse(setHook.has("secret"))
            assertTrue(setHook.getBoolean("has_secret"))

            val listHooks = engine.execute("device.webhooks.list", "c1", JSONObject()) {}!!
            assertEquals(1, listHooks.getInt("count"))

            val delHook = engine.execute("device.webhooks.delete", "c1", JSONObject().put("id", "hk-1")) {}!!
            assertTrue(delHook.getBoolean("existed"))
        } finally {
            unsub()
        }
    }

    @Test fun httpServerStreamsSseEventsOverGetEvents() {
        val ctx = RuntimeEnvironment.getApplication()
        val engine = HandsEventEngine(ctx)
        HandsHttpServer(
            authenticate = { if (it == "test-token") ClientTokens.Client("c1", "Test") else null },
            status = { ok(JSONObject()) },
            command = { _, _ -> ok(JSONObject()) },
            port = 0,
            streamEvents = { reader, listener -> engine.addClientStreamListener(reader.id, listener) },
        ).use { server ->
            server.start()
            val readyLatch = CountDownLatch(1)
            val batteryLatch = CountDownLatch(1)
            val lines = CopyOnWriteArrayList<String>()

            val readerThread = Thread {
                Socket("127.0.0.1", server.localPort).use { sock ->
                    sock.soTimeout = 4000
                    sock.getOutputStream().write(
                        ("GET /v1/events HTTP/1.1\r\nHost: 127.0.0.1:${server.localPort}\r\n" +
                            "Authorization: Bearer test-token\r\nAccept: text/event-stream\r\n\r\n").toByteArray(),
                    )
                    val reader = BufferedReader(InputStreamReader(sock.getInputStream()))
                    while (true) {
                        val line = reader.readLine() ?: break
                        lines.add(line)
                        if (line.startsWith("event: ready")) readyLatch.countDown()
                        if (line.contains("\"level_pct\":88")) {
                            batteryLatch.countDown()
                            break
                        }
                    }
                }
            }.apply { isDaemon = true; start() }

            assertTrue("SSE ready frame expected", readyLatch.await(2, TimeUnit.SECONDS))
            engine.emit("battery", JSONObject().put("level_pct", 88))
            assertTrue("SSE battery event expected", batteryLatch.await(2, TimeUnit.SECONDS))
            readerThread.join(1000)
        }
    }

    @Test fun runtimeCapabilitiesContainAllWavesAndUnattendedRearmSetting() {
        val ctx = RuntimeEnvironment.getApplication()
        val shizuku = ShizukuController(ctx)
        val runtime = HandsRuntime(ctx, shizuku)
        try {
            assertTrue(runtime.state.value.allowUnattendedRearm)
            runtime.setAllowUnattendedRearm(false)
            assertFalse(runtime.state.value.allowUnattendedRearm)
            runtime.setAllowUnattendedRearm(true)
            assertTrue(runtime.state.value.allowUnattendedRearm)

            val required = setOf(
                "device.long_press", "device.double_tap", "device.pinch", "device.display.move_task",
                "device.ui.wait_for", "device.ui.scroll_until", "device.ui.batch",
                "device.wifi.status", "device.wifi.scan", "device.wifi.set",
                "device.bluetooth.status", "device.bluetooth.devices", "device.bluetooth.set",
                "device.network.control", "device.location.current", "device.sensors.list", "device.sensors.read",
                "device.haptics.vibrate", "device.audio.route", "device.calls.state", "device.calls.control",
                "device.calendar.create", "device.calendar.update", "device.calendar.delete",
                "device.contacts.create", "device.contacts.update", "device.contacts.delete",
                "device.mediastore.recent", "device.scheduler.set", "device.scheduler.list", "device.scheduler.cancel",
                "device.open_uri", "device.intent.launch", "device.packages.inspect", "device.packages.manage",
                "device.camera.capture", "device.camera.scan_qr", "device.ocr_snapshot",
                "device.events.subscribe", "device.events.unsubscribe", "device.events.list", "device.events.poll",
                "device.webhooks.set", "device.webhooks.list", "device.webhooks.delete", "device.webhooks.test",
            )
            assertTrue(HandsRuntime.CAPABILITIES.containsAll(required))
        } finally {
            shizuku.close()
        }
    }
}
