package app.hermes.hands

import android.app.Application
import android.content.Context
import android.content.SharedPreferences
import java.net.InetAddress
import java.net.ServerSocket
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

/** Where phone events may go: URL rules, the owner's allowlist, encrypted storage and delivery. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class HandsWebhookTest {
    private val ctx: Context get() = RuntimeEnvironment.getApplication()
    private var counter = 0

    private fun prefs(name: String): SharedPreferences = ctx.getSharedPreferences("$name-${counter}", Context.MODE_PRIVATE)
    private fun engine(store: SharedPreferences = prefs("hooks"), approved: SharedPreferences = prefs("approved")) =
        HandsEventEngine(ctx, webhookStore = { store }, approvedStore = { approved })

    private fun set(engine: HandsEventEngine, url: String, id: String = "hk", secret: String = "") =
        engine.execute("device.webhooks.set", "client", JSONObject().put("id", id).put("url", url).put("secret", secret)) {}!!

    private fun codeOf(url: String): String =
        try { WebhookPolicy.parse(url); "accepted" } catch (e: IllegalStateException) { e.message.orEmpty() }

    // ---- URL rules ----

    @Test fun malformedAndNonHttpAddressesAreRejected() {
        for (url in listOf("", "   ", "not a url", "ftp://example.com/hook", "file:///sdcard/x", "javascript:alert(1)", "content://x/y",
            "https://", "https:///path", "//example.com/hook", "example.com/hook", "https://exa mple.com", "https://example.com\nHost: evil",
            "https://exämple.com/hook", "https://a_b.example.com/hook", "https://example.com:0/hook", "https://example.com:70000/hook",
            "https://" + "a".repeat(64) + ".example.com/hook", "https://example.com/" + "x".repeat(2100))) {
            assertEquals(url, WebhookPolicy.INVALID_URL, codeOf(url))
        }
    }

    @Test fun addressesWithCredentialsAreRejected() {
        for (url in listOf("https://user@example.com/hook", "https://user:pass@example.com/hook", "http://admin:x@192.168.1.5/hook"))
            assertEquals(url, WebhookPolicy.CREDENTIALS, codeOf(url))
    }

    @Test fun plainHttpToAPublicHostIsRejected() {
        for (url in listOf("http://example.com/hook", "http://example.com:8080/hook", "HTTP://Example.COM/hook", "http://8.8.8.8/hook",
            "http://172.32.0.1/hook", "http://172.15.0.1/hook", "http://100.63.255.255/hook", "http://100.128.0.1/hook", "http://192.169.0.1/hook",
            "http://[2001:4860:4860::8888]/hook", "http://localhost.example.com/hook", "http://ts.net.example.com/hook", "http://notts.net/hook",
            "http://myhost/hook", "http://[::ffff:8.8.8.8]/hook"))
            assertEquals(url, WebhookPolicy.REQUIRES_HTTPS, codeOf(url))
    }

    @Test fun ambiguousNumericHostsAreRejected() {
        // Decimal, octal, hex and short forms of loopback and private addresses must not slip past as "a name".
        for (url in listOf("http://2130706433/hook", "http://0x7f.0.0.1/hook", "http://0177.0.0.1/hook", "http://127.1/hook", "http://127.0.0/hook",
            "http://10.1/hook", "https://2130706433/hook", "http://256.1.1.1/hook", "http://1.2.3.4.5/hook", "http://01.2.3.4/hook"))
            assertEquals(url, WebhookPolicy.INVALID_URL, codeOf(url))
    }

    @Test fun linkLocalMulticastAndUnspecifiedAddressesAreRefusedEvenOverHttps() {
        for (url in listOf("https://169.254.169.254/latest/meta-data", "http://169.254.1.1/hook", "https://0.0.0.0/hook", "https://224.0.0.1/hook",
            "https://255.255.255.255/hook", "https://[fe80::1]/hook", "https://[ff02::1]/hook", "https://[::]/hook"))
            assertEquals(url, WebhookPolicy.HOST_NOT_ALLOWED, codeOf(url))
    }

    @Test fun httpsToAnyHostAndPlainHttpToLocalNetworksAreAccepted() {
        for (url in listOf("https://example.com/hook", "https://example.com:8443/hook", "https://8.8.8.8/hook", "https://[2001:4860:4860::8888]/hook",
            "http://127.0.0.1:9120/companion/hands/event", "http://localhost:9120/x", "http://app.localhost/x", "http://[::1]:9120/x",
            "http://10.0.0.5/hook", "http://172.16.0.1/hook", "http://172.31.255.254/hook", "http://192.168.1.100:8080/hook",
            "http://[fd12:3456::1]/hook", "http://100.64.0.1/hook", "http://100.127.255.255/hook", "http://100.105.213.54:8765/hook",
            "http://[fd7a:115c:a1e0::1]/hook", "http://phone.tail1234.ts.net/hook", "http://phone.tail1234.ts.net:8080/hook"))
            assertEquals(url, "accepted", codeOf(url))
    }

    @Test fun authorityNamesTheHostAndPortTheOwnerApproves() {
        assertEquals("https://example.com:443", WebhookPolicy.parse("https://Example.COM./hook").authority)
        assertEquals("http://192.168.1.5:80", WebhookPolicy.parse("http://192.168.1.5/hook").authority)
        assertEquals("http://[::1]:9120", WebhookPolicy.parse("http://[::1]:9120/x").authority)
    }

    @Test fun deliveryRecheckRefusesNamesThatResolveSomewhereElse() {
        val local = WebhookPolicy.parse("http://phone.tail1234.ts.net/hook")
        val tailscale = InetAddress.getByName("100.105.213.54")
        val public = InetAddress.getByName("8.8.8.8")
        val metadata = InetAddress.getByName("169.254.169.254")
        assertTrue(WebhookPolicy.resolvedAddressAllowed(local, listOf(tailscale)))
        assertFalse("http may not reach a public address even by name", WebhookPolicy.resolvedAddressAllowed(local, listOf(public)))
        assertFalse(WebhookPolicy.resolvedAddressAllowed(local, listOf(tailscale, public)))
        assertFalse(WebhookPolicy.resolvedAddressAllowed(local, emptyList()))
        val secure = WebhookPolicy.parse("https://example.com/hook")
        assertTrue(WebhookPolicy.resolvedAddressAllowed(secure, listOf(public)))
        assertFalse("never link-local, even over https", WebhookPolicy.resolvedAddressAllowed(secure, listOf(metadata)))
    }

    // ---- the engine: typed errors, approval, storage, delivery ----

    @Test fun everyRejectedClassIsATypedErrorAndNothingIsStored() {
        val store = prefs("hooks")
        val engine = engine(store)
        for ((url, code) in listOf("ftp://example.com/x" to "invalid_webhook_url", "http://example.com/x" to "webhook_requires_https",
            "https://u:p@example.com/x" to "webhook_url_credentials", "https://169.254.169.254/x" to "webhook_host_not_allowed",
            "http://2130706433/x" to "invalid_webhook_url")) {
            val failure = runCatching { set(engine, url) }.exceptionOrNull()
            assertTrue(url, failure is IllegalStateException)
            assertEquals(url, code, failure!!.message)
        }
        assertTrue(store.all.isEmpty())
        assertTrue(engine.destinations.value.isEmpty())
    }

    @Test fun aNewDestinationWaitsForTheOwnerAndNeverEchoesTheSecret() {
        val engine = engine()
        val saved = set(engine, "https://hooks.example.com/in", secret = "s3cr3t")
        assertEquals("pending_approval", saved.getString("status"))
        assertEquals("https://hooks.example.com:443", saved.getString("destination"))
        assertFalse(saved.has("secret"))
        assertTrue(saved.getBoolean("has_secret"))
        assertEquals(listOf(WebhookDestination("https://hooks.example.com:443", approved = false, webhooks = 1)), engine.destinations.value)
        val listed = engine.execute("device.webhooks.list", "client", JSONObject()) {}!!.getJSONArray("webhooks").getJSONObject(0)
        assertEquals("pending_approval", listed.getString("status"))
        assertFalse(listed.has("secret"))
        engine.approveDestination("https://hooks.example.com:443")
        assertEquals("active", engine.execute("device.webhooks.list", "client", JSONObject()) {}!!.getJSONArray("webhooks").getJSONObject(0).getString("status"))
        assertEquals("active", set(engine, "https://hooks.example.com/other", id = "second").getString("status"))
    }

    @Test fun onlyAListedDestinationCanBeApproved() {
        val engine = engine()
        assertEquals("unknown_destination", runCatching { engine.approveDestination("evil.example.com:443") }.exceptionOrNull()?.message)
        assertTrue(engine.destinations.value.isEmpty())
    }

    @Test fun removingADestinationDropsItsWebhooksAndItsApproval() {
        val approved = prefs("approved")
        val engine = engine(approved = approved)
        set(engine, "https://one.example.com/a", id = "a"); set(engine, "https://one.example.com/b", id = "b"); set(engine, "https://two.example.com/c", id = "c")
        engine.approveDestination("https://one.example.com:443")
        engine.removeDestination("https://one.example.com:443")
        assertEquals(listOf("https://two.example.com:443"), engine.destinations.value.map { it.authority })
        assertEquals(1, engine.execute("device.webhooks.list", "client", JSONObject()) {}!!.getInt("count"))
        assertTrue(approved.getStringSet("approved", emptySet()).orEmpty().isEmpty())
    }

    @Test fun approvalSurvivesARestartOfTheEngine() {
        val hooks = prefs("hooks"); val approved = prefs("approved")
        val first = engine(hooks, approved)
        set(first, "https://hooks.example.com/in"); first.approveDestination("https://hooks.example.com:443")
        val second = engine(hooks, approved)
        assertEquals(listOf(WebhookDestination("https://hooks.example.com:443", true, 1)), second.destinations.value)
    }

    @Test fun thereIsALimitOnHowManyWebhooksAgentsCanRegister() {
        val engine = engine()
        repeat(16) { set(engine, "https://h$it.example.com/x", id = "id$it") }
        assertEquals("webhook_limit", runCatching { set(engine, "https://more.example.com/x", id = "one-too-many") }.exceptionOrNull()?.message)
        set(engine, "https://h0.example.com/changed", id = "id0") // updating an existing one is still fine
    }

    @Test fun secretsAreNeverWrittenToThePlainLegacyFileAndOldRowsAreMovedAndWiped() {
        val legacy = ctx.getSharedPreferences(HandsEventEngine.PREFS_WEBHOOKS_LEGACY, Context.MODE_PRIVATE)
        legacy.edit().putString("old", JSONObject().put("id", "old").put("url", "http://example.com/in").put("secret", "plain-secret")
            .put("target_type", "generic").put("hook_name", "x").put("events", JSONArray().put("*")).toString()).commit()
        val store = prefs("encrypted-stand-in")
        val engine = engine(store)
        val listed = engine.execute("device.webhooks.list", "client", JSONObject()) {}!!.getJSONArray("webhooks")
        assertEquals(1, listed.length())
        // The old address used plain http to a public host: carried over, but it can never be sent to.
        assertEquals("blocked", listed.getJSONObject(0).getString("status"))
        assertTrue("migrated into the encrypted store", store.contains("old"))
        assertTrue("the plain copy is wiped", legacy.all.isEmpty())
        set(engine, "https://hooks.example.com/in", secret = "fresh-secret")
        assertTrue(legacy.all.isEmpty())
    }

    @Test fun theDefaultStoreIsTheEncryptedOne() {
        // Keystore is not available here, so check the wiring instead of opening it.
        assertEquals("hands.webhooks.enc", HandsEventEngine.PREFS_WEBHOOKS)
        assertNotEquals(HandsEventEngine.PREFS_WEBHOOKS_LEGACY, HandsEventEngine.PREFS_WEBHOOKS)
    }

    private class Receiver(val port: Int, val request: StringBuilder, val got: CountDownLatch, val server: ServerSocket)

    private fun receiver(status: String = "200 OK", extra: String = ""): Receiver {
        val server = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        val text = StringBuilder(); val got = CountDownLatch(1)
        Thread {
            runCatching {
                server.accept().use { socket ->
                    val input = socket.getInputStream().bufferedReader()
                    var contentLength = 0
                    while (true) {
                        val line = input.readLine() ?: break
                        text.append(line).append('\n')
                        if (line.startsWith("Content-Length:", true)) contentLength = line.substringAfter(':').trim().toInt()
                        if (line.isEmpty()) break
                    }
                    val body = CharArray(contentLength); var read = 0
                    while (read < contentLength) { val n = input.read(body, read, contentLength - read); if (n < 0) break; read += n }
                    text.append(String(body, 0, read))
                    socket.getOutputStream().write("HTTP/1.1 $status\r\nContent-Length: 0\r\n$extra\r\n".toByteArray())
                }
                got.countDown()
            }
        }.apply { isDaemon = true; start() }
        return Receiver(server.localPort, text, got, server)
    }

    @Test fun noEventIsSentUntilTheOwnerAllowsTheDestinationThenItIs() {
        val target = receiver()
        try {
            val engine = engine()
            set(engine, "http://127.0.0.1:${target.port}/hook", secret = "shh")
            engine.emit("battery", JSONObject().put("level_pct", 9))
            assertFalse("pending destination must not receive events", target.got.await(700, TimeUnit.MILLISECONDS))
            val test = engine.execute("device.webhooks.test", "client", JSONObject().put("id", "hk")) {}!!
            assertEquals("destination_not_approved", test.getJSONArray("results").getJSONObject(0).getString("error"))
            assertFalse(target.got.await(300, TimeUnit.MILLISECONDS))

            engine.approveDestination("http://127.0.0.1:${target.port}")
            engine.emit("battery", JSONObject().put("level_pct", 8))
            assertTrue("approved destination receives the event", target.got.await(5, TimeUnit.SECONDS))
            val sent = target.request.toString()
            assertTrue(sent, sent.startsWith("POST /hook HTTP/1.1"))
            assertTrue(sent, sent.contains("\"level_pct\":8"))
            assertTrue(sent, sent.contains("X-Hands-Signature: sha256=", ignoreCase = true))
        } finally { target.server.close() }
    }

    @Test fun aWebhookNeverGetsNotificationTextEvenWhenAClientMayReadIt() {
        val target = receiver()
        try {
            val engine = engine()
            engine.mayReadNotificationContent = { true }
            set(engine, "http://127.0.0.1:${target.port}/hook")
            engine.approveDestination("http://127.0.0.1:${target.port}")
            engine.emit("notification", JSONObject().put("package", "app.synthetic.mail").put("title", "Alex")
                .put("text", "Your code is 123456").put("content_mode", "full").put("captured_at_ms", 5L))
            assertTrue(target.got.await(5, TimeUnit.SECONDS))
            val sent = target.request.toString()
            assertTrue(sent, sent.contains("\"content_mode\":\"redacted\""))
            assertFalse(sent, sent.contains("123456") || sent.contains("Alex") || sent.contains("synthetic"))
        } finally { target.server.close() }
    }

    @Test fun aWebhookNeverGetsScheduledRunArguments() {
        val target = receiver()
        try {
            val engine = engine()
            engine.mayReadNotificationContent = { true }
            set(engine, "http://127.0.0.1:${target.port}/hook")
            engine.approveDestination("http://127.0.0.1:${target.port}")
            engine.emit("scheduler", JSONObject().put("id", "job-1").put("action", "device.sms.send").put("args", JSONObject().put("body", "Meet me at 6")), owner = "creator")
            assertTrue(target.got.await(5, TimeUnit.SECONDS))
            val sent = target.request.toString()
            assertTrue(sent, sent.contains("\"id\":\"job-1\""))
            assertFalse(sent, sent.contains("Meet me") || sent.contains("creator"))
        } finally { target.server.close() }
    }

    @Test fun approvingHttpsDoesNotApproveHttpToTheSameHostAndPort() {
        val engine = engine()
        set(engine, "https://192.168.1.5:8080/x", id = "secure"); set(engine, "http://192.168.1.5:8080/x", id = "plain")
        engine.approveDestination("https://192.168.1.5:8080")
        assertEquals(listOf(WebhookDestination("http://192.168.1.5:8080", false, 1), WebhookDestination("https://192.168.1.5:8080", true, 1)),
            engine.destinations.value)
        val listed = engine.execute("device.webhooks.list", "client", JSONObject()) {}!!.getJSONArray("webhooks")
        val status = (0 until listed.length()).associate { listed.getJSONObject(it).getString("id") to listed.getJSONObject(it).getString("status") }
        assertEquals(mapOf("secure" to "active", "plain" to "pending_approval"), status)
    }

    @Test fun deletingTheLastWebhookOfADestinationTakesItsApprovalWithIt() {
        val approved = prefs("approved")
        val engine = engine(approved = approved)
        set(engine, "https://hooks.example.com/a", id = "a"); set(engine, "https://hooks.example.com/b", id = "b")
        engine.approveDestination("https://hooks.example.com:443")
        engine.execute("device.webhooks.delete", "client", JSONObject().put("id", "a")) {}
        assertEquals("one webhook still uses it", setOf("https://hooks.example.com:443"), approved.getStringSet("approved", emptySet()))
        engine.execute("device.webhooks.delete", "client", JSONObject().put("id", "b")) {}
        assertTrue(approved.getStringSet("approved", emptySet()).orEmpty().isEmpty())
        assertTrue(engine.destinations.value.isEmpty())
        assertEquals("a fresh webhook for the same host must be approved again", "pending_approval", set(engine, "https://hooks.example.com/c", id = "c").getString("status"))
    }

    @Test fun movingAWebhookToAnotherHostDropsTheOldApprovalToo() {
        val approved = prefs("approved")
        val engine = engine(approved = approved)
        set(engine, "https://old.example.com/a", id = "a"); engine.approveDestination("https://old.example.com:443")
        assertEquals("pending_approval", set(engine, "https://new.example.com/a", id = "a").getString("status"))
        assertTrue(approved.getStringSet("approved", emptySet()).orEmpty().isEmpty())
    }

    @Test fun aBlockedLegacyWebhookIsListedWithoutItsSecretAndRemovingItWipesTheRecord() {
        val legacy = ctx.getSharedPreferences(HandsEventEngine.PREFS_WEBHOOKS_LEGACY, Context.MODE_PRIVATE)
        legacy.edit().putString("old", JSONObject().put("id", "old").put("url", "http://user:pw@example.com/in?token=abc").put("secret", "plain-secret")
            .put("target_type", "generic").put("hook_name", "x").put("events", JSONArray().put("*")).toString())
            .putString("garbled", "not json at all").commit()
        val store = prefs("encrypted-stand-in")
        val engine = engine(store)
        val entries = engine.destinations.value
        assertEquals(listOf("http://example.com", "Unreadable address"), entries.map { it.label }.sortedBy { if (it.startsWith("http")) 0 else 1 })
        assertTrue(entries.all { it.blocked && !it.approved })
        for (entry in entries) assertFalse(entry.toString(), entry.toString().contains("pw") || entry.toString().contains("token=abc") || entry.toString().contains("plain-secret"))
        assertEquals("unknown_destination", runCatching { engine.approveDestination(entries.first().authority) }.exceptionOrNull()?.message)
        entries.forEach { engine.removeDestination(it.authority) }
        assertTrue("every record and its secret is gone", store.all.isEmpty())
        assertTrue(engine.destinations.value.isEmpty())
    }

    @Test fun deliveryUsesOneVettedLookupAndConnectsToThatAddress() {
        val target = receiver()
        try {
            val engine = engine()
            val lookups = java.util.concurrent.atomic.AtomicInteger()
            engine.resolver = { lookups.incrementAndGet(); arrayOf(InetAddress.getByName("127.0.0.1")) }
            set(engine, "http://hook.localhost:${target.port}/hook")
            engine.approveDestination("http://hook.localhost:${target.port}")
            val result = engine.execute("device.webhooks.test", "client", JSONObject().put("id", "hk")) {}!!.getJSONArray("results").getJSONObject(0)
            assertTrue(result.toString(), result.getBoolean("ok"))
            assertEquals("the name is looked up once, not checked and then looked up again", 1, lookups.get())
            assertTrue(target.request.toString(), target.request.toString().contains("Host: hook.localhost:${target.port}", ignoreCase = true))
        } finally { target.server.close() }
    }

    @Test fun aNameThatNeverResolvesTimesOutInsteadOfHangingTheDelivery() {
        val engine = engine()
        engine.dnsTimeoutMs = 300
        engine.resolver = { Thread.sleep(10_000); arrayOf(InetAddress.getByName("127.0.0.1")) }
        set(engine, "http://hook.localhost:9/hook"); engine.approveDestination("http://hook.localhost:9")
        val started = System.nanoTime()
        val result = engine.execute("device.webhooks.test", "client", JSONObject().put("id", "hk")) {}!!.getJSONArray("results").getJSONObject(0)
        assertEquals("webhook_dns_timeout", result.getString("error"))
        assertTrue("took ${(System.nanoTime() - started) / 1_000_000} ms", System.nanoTime() - started < 5_000_000_000L)
    }

    @Test fun aFailingLookupIsATypedErrorToo() {
        val engine = engine()
        engine.resolver = { throw java.net.UnknownHostException("nope") }
        set(engine, "http://hook.localhost:9/hook"); engine.approveDestination("http://hook.localhost:9")
        val result = engine.execute("device.webhooks.test", "client", JSONObject().put("id", "hk")) {}!!.getJSONArray("results").getJSONObject(0)
        assertEquals("webhook_dns_failed", result.getString("error"))
    }

    @Test fun readsNeverPublishAListThatALaterWriteAlreadyReplaced() {
        val engine = engine()
        val stop = java.util.concurrent.atomic.AtomicBoolean(false)
        // A background reader hammers the cached list (as every event dispatch does) while webhooks are added and removed.
        val reader = Thread { while (!stop.get()) engine.emit("battery", JSONObject().put("level_pct", 50)) }.apply { isDaemon = true; start() }
        try {
            repeat(45) { i ->
                set(engine, "https://h$i.example.com/x", id = "k$i")
                if (i % 3 != 0) engine.execute("device.webhooks.delete", "client", JSONObject().put("id", "k$i")) {}
            }
        } finally { stop.set(true); reader.join(2000) }
        val expected = (0 until 45).filter { it % 3 == 0 }.map { "https://h$it.example.com:443" }.toSortedSet().toList()
        assertEquals(expected, engine.destinations.value.map { it.authority })
        val listed = engine.execute("device.webhooks.list", "client", JSONObject()) {}!!.getInt("count")
        assertEquals(expected.size, listed)
    }

    /** Stands in for a Wi-Fi proxy: every connection the default ProxySelector hands out lands here. */
    private class ProxyTrap : AutoCloseable {
        val server = ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))
        val connections = java.util.concurrent.atomic.AtomicInteger()
        private val previous = java.net.ProxySelector.getDefault()
        init {
            Thread { while (!server.isClosed) { runCatching { server.accept().use { connections.incrementAndGet() } } } }.apply { isDaemon = true; start() }
            java.net.ProxySelector.setDefault(object : java.net.ProxySelector() {
                override fun select(uri: java.net.URI?) = listOf(java.net.Proxy(java.net.Proxy.Type.HTTP, java.net.InetSocketAddress("127.0.0.1", server.localPort)))
                override fun connectFailed(uri: java.net.URI?, sa: java.net.SocketAddress?, ioe: java.io.IOException?) = Unit
            })
        }
        override fun close() { java.net.ProxySelector.setDefault(previous); server.close() }
    }

    @Test fun anHttpWebhookToAnIpAddressNeverGoesThroughTheSystemProxy() {
        val target = receiver()
        ProxyTrap().use { proxy ->
            try {
                val engine = engine()
                set(engine, "http://127.0.0.1:${target.port}/hook"); engine.approveDestination("http://127.0.0.1:${target.port}")
                val result = engine.execute("device.webhooks.test", "client", JSONObject().put("id", "hk")) {}!!.getJSONArray("results").getJSONObject(0)
                assertTrue(result.toString(), result.getBoolean("ok"))
                assertEquals("the proxy must not see the delivery", 0, proxy.connections.get())
            } finally { target.server.close() }
        }
    }

    @Test fun anHttpWebhookToANameConnectsToTheVettedAddressNotThroughTheProxy() {
        val target = receiver()
        ProxyTrap().use { proxy ->
            try {
                val engine = engine()
                engine.resolver = { arrayOf(InetAddress.getByName("127.0.0.1")) }
                set(engine, "http://hook.localhost:${target.port}/hook"); engine.approveDestination("http://hook.localhost:${target.port}")
                val result = engine.execute("device.webhooks.test", "client", JSONObject().put("id", "hk")) {}!!.getJSONArray("results").getJSONObject(0)
                assertTrue(result.toString(), result.getBoolean("ok"))
                assertEquals(0, proxy.connections.get())
                assertTrue(target.request.toString().contains("Host: hook.localhost", ignoreCase = true))
            } finally { target.server.close() }
        }
    }

    @Test fun anHttpsWebhookIsNotTunnelledThroughTheProxyEither() {
        // A raw listener stands in for the https server. The TLS handshake fails against it, which is fine here: what
        // matters is where the connection went. Through a proxy it would be a CONNECT to the proxy; direct, it is to the target.
        val target = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        val hello = java.util.concurrent.CountDownLatch(1)
        Thread { runCatching { target.accept().use { it.getInputStream().read(); hello.countDown() } } }.apply { isDaemon = true; start() }
        ProxyTrap().use { proxy ->
            try {
                val engine = engine()
                engine.resolver = { arrayOf(InetAddress.getByName("127.0.0.1")) }
                set(engine, "https://hook.localhost:${target.localPort}/hook"); engine.approveDestination("https://hook.localhost:${target.localPort}")
                val result = engine.execute("device.webhooks.test", "client", JSONObject().put("id", "hk")) {}!!.getJSONArray("results").getJSONObject(0)
                assertFalse(result.toString(), result.getBoolean("ok"))
                assertTrue("the TLS hello reached the vetted address directly", hello.await(3, TimeUnit.SECONDS))
                assertEquals("no CONNECT went to the proxy", 0, proxy.connections.get())
            } finally { target.close() }
        }
    }

    @Test fun approvalsSavedByAnEarlierBuildAreCarriedToTheSchemeEachWebhookUses() {
        val hooks = prefs("hooks"); val approved = prefs("approved")
        // The earlier build saved these (and keyed approvals host:port).
        fun record(id: String, url: String) = JSONObject().put("id", id).put("url", url).put("secret", "").put("target_type", "generic")
            .put("hook_name", "x").put("events", JSONArray().put("*")).toString()
        hooks.edit().putString("a", record("a", "https://hooks.example.com/x")).putString("b", record("b", "http://192.168.1.5/x"))
            .putString("c", record("c", "https://other.example.com/x")).commit()
        approved.edit().putStringSet("approved", setOf("hooks.example.com:443", "192.168.1.5:80", "removed.example.com:443")).commit()
        val engine = engine(hooks, approved)
        assertEquals(listOf(WebhookDestination("http://192.168.1.5:80", true, 1), WebhookDestination("https://hooks.example.com:443", true, 1),
            WebhookDestination("https://other.example.com:443", false, 1)), engine.destinations.value)
        assertEquals("no old-style key survives, and a destination with no webhook is not carried over",
            setOf("http://192.168.1.5:80", "https://hooks.example.com:443"), approved.getStringSet("approved", emptySet()))
        assertEquals("active", engine.execute("device.webhooks.list", "client", JSONObject()) {}!!.getJSONArray("webhooks").let { list ->
            (0 until list.length()).map { list.getJSONObject(it) }.first { it.getString("id") == "a" }.getString("status") })
    }

    @Test fun aCarriedApprovalNeverCoversTheOtherScheme() {
        val hooks = prefs("hooks"); val approved = prefs("approved")
        fun record(id: String, url: String) = JSONObject().put("id", id).put("url", url).put("secret", "").put("target_type", "generic")
            .put("hook_name", "x").put("events", JSONArray().put("*")).toString()
        hooks.edit().putString("b", record("b", "http://192.168.1.5:8080/x")).commit()
        approved.edit().putStringSet("approved", setOf("192.168.1.5:8080")).commit()
        val engine = engine(hooks, approved)
        assertEquals("pending_approval", set(engine, "https://192.168.1.5:8080/x", id = "s").getString("status"))
    }

    @Test fun aSlowFirstOpenOfTheEncryptedStoreNeverBlocksPollingOrSubscribing() {
        val release = java.util.concurrent.CountDownLatch(1)
        val opening = java.util.concurrent.CountDownLatch(1)
        val engine = HandsEventEngine(ctx, webhookStore = { opening.countDown(); release.await(10, TimeUnit.SECONDS); prefs("slow") }, approvedStore = { prefs("approved") })
        val opener = Thread { runCatching { set(engine, "https://hooks.example.com/x") } }.apply { isDaemon = true; start() }
        try {
            assertTrue(opening.await(3, TimeUnit.SECONDS))
            val started = System.nanoTime()
            engine.execute("device.events.subscribe", "c1", JSONObject()) {}
            engine.execute("device.events.poll", "c1", JSONObject()) {}
            engine.execute("device.events.list", "c1", JSONObject()) {}
            assertTrue("took ${(System.nanoTime() - started) / 1_000_000} ms while the store was opening", System.nanoTime() - started < 1_500_000_000L)
        } finally { release.countDown(); opener.join(3000) }
        assertEquals(1, engine.destinations.value.size)
    }

    @Test fun readingTheDestinationsWhileWebhooksAreChangingNeverDeadlocksOrShowsAStaleList() {
        repeat(25) { round ->
            val engine = engine(prefs("hooks-$round"), prefs("approved-$round"))
            val start = java.util.concurrent.CountDownLatch(1)
            val reader = Thread { start.await(); engine.destinations.value }.apply { isDaemon = true }
            val writer = Thread { start.await(); set(engine, "https://h$round.example.com/x", id = "k") }.apply { isDaemon = true }
            reader.start(); writer.start(); start.countDown()
            reader.join(5000); writer.join(5000)
            assertFalse("round $round: reader stuck", reader.isAlive); assertFalse("round $round: writer stuck", writer.isAlive)
            assertEquals(listOf("https://h$round.example.com:443"), engine.destinations.value.map { it.authority })
        }
    }

    @Test fun aRedirectIsNeverFollowed() {
        val elsewhere = receiver()
        val target = receiver("302 Found", "Location: http://127.0.0.1:${elsewhere.port}/stolen\r\n")
        try {
            val engine = engine()
            set(engine, "http://127.0.0.1:${target.port}/hook", secret = "shh")
            engine.approveDestination("http://127.0.0.1:${target.port}")
            val result = engine.execute("device.webhooks.test", "client", JSONObject().put("id", "hk")) {}!!.getJSONArray("results").getJSONObject(0)
            assertEquals(302, result.getInt("status"))
            assertFalse(result.getBoolean("ok"))
            assertFalse("the redirect target must never be contacted", elsewhere.got.await(500, TimeUnit.MILLISECONDS))
        } finally { target.server.close(); elsewhere.server.close() }
    }

    @Test fun aNameThatNowResolvesToAPublicAddressIsNotContactedOverHttp() {
        val engine = engine()
        engine.resolver = { arrayOf(InetAddress.getByName("8.8.8.8")) }
        set(engine, "http://phone.tail1234.ts.net/hook")
        engine.approveDestination("http://phone.tail1234.ts.net:80")
        val result = engine.execute("device.webhooks.test", "client", JSONObject().put("id", "hk")) {}!!.getJSONArray("results").getJSONObject(0)
        assertEquals("webhook_host_not_allowed", result.getString("error"))
    }
}
