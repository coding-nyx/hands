package app.hermes.hands

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.BatteryManager
import android.os.Build
import org.json.JSONArray
import org.json.JSONObject
import java.net.InetAddress
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import okhttp3.Dns
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.UUID
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * One destination that webhooks point at (scheme, host and port, e.g. `https://hooks.example.com:443`), and whether the
 * owner has allowed it in Hands. A [blocked] entry is a stored webhook whose address no longer passes the rules (an older
 * build saved it): it never receives anything and the owner can remove it, which also deletes its stored secret.
 * [authority] is the key the screen passes back; [label] is what it shows.
 */
data class WebhookDestination(
    val authority: String,
    val approved: Boolean,
    val webhooks: Int,
    val blocked: Boolean = false,
    val label: String = authority,
)

/**
 * Push event bus + webhook dispatcher + SSE stream producer for proactive phone events
 * (notifications, battery, network transitions, screen unlock, scheduled runs, arm state).
 */
internal class HandsEventEngine(
    private val context: Context,
    /** Webhook records carry secrets, so they live in encrypted storage. Tests pass plain preferences. */
    webhookStore: () -> SharedPreferences = { WebhookStorage.encrypted(context) },
    /** Destinations the owner has approved in Hands (host:port). Not secret. */
    approvedStore: () -> SharedPreferences = { context.getSharedPreferences(PREFS_APPROVED, Context.MODE_PRIVATE) },
) {
    data class Webhook(
        val id: String,
        val url: String,
        val secret: String,
        val events: Set<String>,
        val targetType: String, // "generic" | "hermes" | "openclaw"
        val hookName: String,
    )

    private val lock = Any()
    private val seq = AtomicLong(0L)
    private val ring = ArrayDeque<JSONObject>(MAX_EVENTS)
    private val subscriptions = linkedMapOf<String, MutableSet<String>>() // clientId -> event types
    private val streamListeners = CopyOnWriteArrayList<(JSONObject) -> Unit>()
    /** Name resolution, replaceable in tests. Called once per delivery, from [pinnedDns]. */
    internal var resolver: (String) -> Array<InetAddress> = { InetAddress.getAllByName(it) }
    /** How long a delivery waits for a name to resolve. */
    internal var dnsTimeoutMs: Long = 4_000
    private val dnsExecutor = Executors.newCachedThreadPool { r -> Thread(r, "hands-webhook-dns").apply { isDaemon = true } }
    private val httpBase: OkHttpClient by lazy {
        // Never through a proxy (for example the Wi-Fi proxy): a proxy would resolve the name itself, or for https tunnel
        // with CONNECT, and the vetted address would not be the one that is used.
        OkHttpClient.Builder().proxy(java.net.Proxy.NO_PROXY).followRedirects(false).followSslRedirects(false)
            .connectTimeout(5, TimeUnit.SECONDS).readTimeout(8, TimeUnit.SECONDS).writeTimeout(8, TimeUnit.SECONDS).callTimeout(15, TimeUnit.SECONDS)
            .retryOnConnectionFailure(false).build()
    }
    private val webhookExecutor = Executors.newSingleThreadExecutor()
    private val webhookPrefs by lazy { webhookStore().also { WebhookStorage.migrateLegacy(context, it) } }
    // Approvals saved by an earlier build were keyed host:port; they are carried over to the scheme each webhook uses.
    private val approvedPrefs by lazy { approvedStore().also { migrateApprovals(it) } }
    /**
     * Opens both stores. The first open of the encrypted one can be slow (Android Keystore), so every path calls this
     * before it takes [lock]: a slow first open must never hold up event polling, subscriptions or emits.
     */
    private fun openStores() { webhookPrefs; approvedPrefs }
    private val destinationFlow = MutableStateFlow<List<WebhookDestination>>(emptyList())
    private val destinationsLoaded = java.util.concurrent.atomic.AtomicBoolean(false)
    @Volatile private var monitoring = false
    @Volatile private var lastBatteryBucket: Int = -1
    @Volatile private var lastCharging: Boolean? = null
    @Volatile private var lastNetworkState: String? = null

    private val systemReceiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context?, intent: Intent?) {
            val action = intent?.action ?: return
            when (action) {
                Intent.ACTION_BATTERY_CHANGED -> {
                    val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
                    val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, 100).coerceAtLeast(1)
                    val pct = (level * 100) / scale
                    val status = intent.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
                    val charging = status == BatteryManager.BATTERY_STATUS_CHARGING || status == BatteryManager.BATTERY_STATUS_FULL
                    val bucket = when {
                        pct <= 15 -> 15
                        pct <= 30 -> 30
                        pct == 100 -> 100
                        else -> (pct / 25) * 25
                    }
                    if (lastCharging != null && lastCharging != charging) {
                        emit("battery", JSONObject().put("level_pct", pct).put("charging", charging).put("reason", "power_state"))
                    } else if (lastBatteryBucket != -1 && bucket != lastBatteryBucket && pct <= 15) {
                        emit("battery", JSONObject().put("level_pct", pct).put("charging", charging).put("reason", "low_battery"))
                    }
                    lastCharging = charging
                    lastBatteryBucket = bucket
                }
                Intent.ACTION_SCREEN_ON -> emit("screen", JSONObject().put("state", "screen_on"))
                Intent.ACTION_SCREEN_OFF -> emit("screen", JSONObject().put("state", "screen_off"))
                Intent.ACTION_USER_PRESENT -> emit("screen", JSONObject().put("state", "unlocked"))
            }
        }
    }

    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
            val transports = buildList {
                if (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) add("wifi")
                if (caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) add("cellular")
                if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) add("vpn")
            }.joinToString("+")
            if (transports != lastNetworkState) {
                lastNetworkState = transports
                emit("network", JSONObject().put("connected", true).put("transports", transports))
            }
        }

        override fun onLost(network: Network) {
            emit("network", JSONObject().put("connected", false).put("transports", ""))
            lastNetworkState = ""
        }
    }

    fun startMonitoring() {
        if (monitoring) return
        monitoring = true
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_BATTERY_CHANGED)
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_USER_PRESENT)
        }
        runCatching {
            if (Build.VERSION.SDK_INT >= 33) {
                context.registerReceiver(systemReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                @Suppress("DEPRECATION")
                context.registerReceiver(systemReceiver, filter)
            }
        }
        runCatching {
            context.getSystemService(ConnectivityManager::class.java)?.registerDefaultNetworkCallback(networkCallback)
        }
    }

    fun stopMonitoring() {
        if (!monitoring) return
        monitoring = false
        runCatching { context.unregisterReceiver(systemReceiver) }
        runCatching { context.getSystemService(ConnectivityManager::class.java)?.unregisterNetworkCallback(networkCallback) }
    }

    fun onClientRevoked(clientId: String) { synchronized(lock) { subscriptions.remove(clientId) } }

    /**
     * Whether a client may read the content of events that can carry personal or agent-written text (notification
     * title and text, scheduled-run arguments). Only the one client the owner chose for notification sharing may; the
     * runtime sets this from the notification consent. Everyone else, and every webhook, sees that the event happened.
     */
    @Volatile internal var mayReadNotificationContent: (clientId: String) -> Boolean = { false }

    fun addStreamListener(listener: (JSONObject) -> Unit): () -> Unit {
        streamListeners.add(listener)
        return { streamListeners.remove(listener) }
    }

    /** The stream as [clientId] is allowed to see it (see [mayReadNotificationContent]). */
    fun addClientStreamListener(clientId: String, listener: (JSONObject) -> Unit): () -> Unit =
        addStreamListener { ev -> listener(forReader(ev, clientId, mayReadNotificationContent(clientId))) }

    /** [owner] is the client an event belongs to (the one that scheduled a run); only it may read that event's content. */
    fun emit(type: String, payload: JSONObject, owner: String? = null) {
        val event = JSONObject()
            .put("seq", seq.incrementAndGet())
            .put("type", type)
            .put("timestamp_ms", System.currentTimeMillis())
            .put("payload", payload)
            .apply { owner?.let { put(OWNER_KEY, it) } }
        synchronized(lock) {
            if (ring.size >= MAX_EVENTS) ring.removeFirst()
            ring.addLast(event)
        }
        streamListeners.forEach { listener -> runCatching { listener(event) } }
        dispatchWebhooks(type, forReader(event, readerClientId = null, mayReadNotifications = false))
    }

    fun poll(afterSeq: Long = 0L, limit: Int = 50, types: Set<String> = emptySet()): List<JSONObject> {
        synchronized(lock) {
            return ring.filter { ev ->
                ev.getLong("seq") > afterSeq && (types.isEmpty() || "*" in types || ev.getString("type") in types)
            }.takeLast(limit.coerceIn(1, 200))
        }
    }

    fun execute(action: String, clientId: String, args: JSONObject, checkAllowed: () -> Unit): JSONObject? {
        if (action !in ACTIONS) return null
        checkAllowed()
        return when (action) {
            "device.events.subscribe" -> {
                val raw = args.optJSONArray("events")
                val set = if (raw == null || raw.length() == 0) mutableSetOf("*")
                else (0 until raw.length()).map { raw.getString(it) }.toMutableSet()
                synchronized(lock) {
                    val existing = subscriptions.getOrPut(clientId) { mutableSetOf() }
                    existing.addAll(set)
                }
                JSONObject().put("subscribed", JSONArray(subscriptions[clientId]?.sorted().orEmpty()))
            }
            "device.events.unsubscribe" -> {
                val raw = args.optJSONArray("events")
                synchronized(lock) {
                    if (raw == null || raw.length() == 0) subscriptions.remove(clientId)
                    else {
                        val removeSet = (0 until raw.length()).map { raw.getString(it) }.toSet()
                        subscriptions[clientId]?.removeAll(removeSet)
                    }
                }
                JSONObject().put("subscribed", JSONArray(subscriptions[clientId]?.sorted().orEmpty()))
            }
            "device.events.list" -> {
                val subs = synchronized(lock) { subscriptions[clientId]?.sorted().orEmpty() }
                JSONObject()
                    .put("subscribed", JSONArray(subs))
                    .put("latest_seq", seq.get())
                    .put("buffered", synchronized(lock) { ring.size })
                    .put("available_types", JSONArray(KNOWN_TYPES))
            }
            "device.events.poll" -> {
                val after = args.optLong("after_seq", 0L)
                val limit = args.optInt("limit", 50)
                val filterRaw = args.optJSONArray("types")
                val types = if (filterRaw == null) emptySet() else (0 until filterRaw.length()).map { filterRaw.getString(it) }.toSet()
                val mayRead = mayReadNotificationContent(clientId)
                val items = poll(after, limit, types).map { forReader(it, clientId, mayRead) }
                JSONObject()
                    .put("events", JSONArray(items))
                    .put("count", items.size)
                    .put("latest_seq", seq.get())
            }
            "device.webhooks.set" -> setWebhook(args)
            "device.webhooks.list" -> listWebhooks()
            "device.webhooks.delete" -> deleteWebhook(args)
            "device.webhooks.test" -> testWebhook(args)
            else -> null
        }
    }

    /** What the Hands screen lists: every destination agents asked for, with the owner's decision. */
    val destinations: StateFlow<List<WebhookDestination>>
        get() {
            // Loaded here, on the caller's thread and outside [lock]: [publishDestinations] runs under the lock, so a lazy
            // initialiser that took the lock could be taken in the opposite order and deadlock.
            if (destinationsLoaded.compareAndSet(false, true)) destinationFlow.value = runCatching { loadDestinations() }.getOrDefault(emptyList())
            return destinationFlow
        }

    /** Local UI only (never reachable from a command): allow events to go to this destination. */
    fun approveDestination(authority: String) {
        openStores()
        synchronized(lock) {
            require(destinationFlow.value.any { it.authority == authority && !it.blocked }) { "unknown_destination" }
            check(approvedPrefs.edit().putStringSet(KEY_APPROVED, approvedAuthorities() + authority).commit()) { "approval_not_saved" }
            hooksCache = null
            publishDestinations()
        }
    }

    /**
     * Local UI only: forget this destination, its approval and every webhook that points at it. For a blocked entry this
     * deletes that one stored webhook, secret included.
     */
    fun removeDestination(authority: String) {
        openStores()
        synchronized(lock) {
            val editor = webhookPrefs.edit()
            if (authority.startsWith(BLOCKED_PREFIX)) editor.remove(authority.removePrefix(BLOCKED_PREFIX))
            else loadWebhooks().filter { authorityOf(it)?.authority == authority }.forEach { editor.remove(it.id) }
            check(editor.commit()) { "webhook_not_saved" }
            hooksCache = null
            pruneApprovals()
            publishDestinations()
        }
    }

    /** An approval lasts only as long as a webhook uses the destination: the last one deleted takes the approval with it. */
    private fun pruneApprovals() {
        val inUse = loadWebhooks().mapNotNull { authorityOf(it)?.authority }.toSet()
        val kept = approvedAuthorities().filter { it in inUse }.toSet()
        if (kept != approvedAuthorities()) check(approvedPrefs.edit().putStringSet(KEY_APPROVED, kept).commit()) { "approval_not_saved" }
    }

    private fun approvedAuthorities(): Set<String> = approvedPrefs.getStringSet(KEY_APPROVED, emptySet()).orEmpty().toSet()
    private fun authorityOf(hook: Webhook): WebhookPolicy.Destination? = runCatching { WebhookPolicy.parse(hook.url) }.getOrNull()
    private fun isApproved(hook: Webhook): Boolean = authorityOf(hook)?.authority?.let { it in approvedAuthorities() } == true

    private fun loadDestinations(): List<WebhookDestination> {
        val approved = approvedAuthorities()
        val counts = loadWebhooks().mapNotNull { authorityOf(it)?.authority }.groupingBy { it }.eachCount()
        val live = counts.keys.toSortedSet().map { WebhookDestination(it, it in approved, counts[it] ?: 0) }
        // Stored webhooks the rules no longer allow (or that cannot be read): listed so the owner can remove them.
        val blocked = webhookPrefs.all.filter { (_, raw) ->
            val hook = runCatching { raw as String }.getOrNull()?.let { runCatching { JSONObject(it) }.getOrNull() }
            hook == null || runCatching { WebhookPolicy.parse(hook.optString("url")) }.isFailure
        }.map { (key, raw) ->
            val url = runCatching { JSONObject(raw as String).optString("url") }.getOrDefault("")
            WebhookDestination(BLOCKED_PREFIX + key, approved = false, webhooks = 1, blocked = true, label = displayHost(url))
        }.sortedBy { it.label }
        return live + blocked
    }

    /** The scheme and host of a stored address, never its credentials, path, query or secret. */
    private fun displayHost(url: String): String = runCatching {
        val uri = java.net.URI(url.trim())
        "${uri.scheme.lowercase()}://${uri.host.lowercase()}"
    }.getOrDefault("Unreadable address")

    private fun publishDestinations() { destinationsLoaded.set(true); destinationFlow.value = loadDestinations() }

    private fun setWebhook(args: JSONObject): JSONObject {
        openStores()
        val destination = WebhookPolicy.parse(args.getString("url"))
        val id = args.optString("id").takeIf { it.isNotBlank() } ?: UUID.randomUUID().toString()
        require(id.length <= 100 && id.none { it.code < 32 }) { "invalid_webhook_id" }
        val secret = args.optString("secret")
        val targetType = args.optString("target_type", "generic").lowercase()
        require(targetType in setOf("generic", "hermes", "openclaw")) { "invalid_target_type" }
        val hookName = args.optString("hook_name", "Hands Phone Event")
        val eventsArr = args.optJSONArray("events")
        val events = if (eventsArr == null || eventsArr.length() == 0) listOf("*")
        else (0 until eventsArr.length()).map { eventsArr.getString(it) }

        val saved = JSONObject()
            .put("id", id)
            .put("url", destination.url)
            .put("secret", secret)
            .put("target_type", targetType)
            .put("hook_name", hookName)
            .put("events", JSONArray(events))
        synchronized(lock) {
            if (!webhookPrefs.contains(id)) check(webhookPrefs.all.size < MAX_WEBHOOKS) { "webhook_limit" }
            check(webhookPrefs.edit().putString(id, saved.toString()).commit()) { "webhook_not_saved" }
            hooksCache = null
            pruneApprovals()
            publishDestinations()
        }
        val approved = destination.authority in approvedAuthorities()
        return JSONObject(saved.toString()).apply {
            remove("secret"); put("has_secret", secret.isNotEmpty())
            put("destination", destination.authority)
            put("status", if (approved) "active" else "pending_approval")
            if (!approved) put("message", "No events are sent until the phone owner allows this destination in Hands (Alerts tab).")
        }
    }

    private fun listWebhooks(): JSONObject {
        openStores()
        val arr = JSONArray()
        val approved = approvedAuthorities()
        webhookPrefs.all.values.forEach { raw ->
            runCatching { JSONObject(raw as String) }.getOrNull()?.let { obj ->
                val hasSecret = obj.optString("secret").isNotEmpty()
                obj.remove("secret")
                obj.put("has_secret", hasSecret)
                val destination = runCatching { WebhookPolicy.parse(obj.optString("url")) }.getOrNull()
                obj.put("destination", destination?.authority ?: JSONObject.NULL)
                obj.put("status", when {
                    destination == null -> "blocked"
                    destination.authority in approved -> "active"
                    else -> "pending_approval"
                })
                arr.put(obj)
            }
        }
        return JSONObject().put("webhooks", arr).put("count", arr.length())
    }

    private fun deleteWebhook(args: JSONObject): JSONObject {
        openStores()
        val id = args.getString("id")
        val existed = webhookPrefs.contains(id)
        synchronized(lock) {
            check(webhookPrefs.edit().remove(id).commit()) { "webhook_not_saved" }
            hooksCache = null
            pruneApprovals()
            publishDestinations()
        }
        return JSONObject().put("deleted", true).put("existed", existed).put("id", id)
    }

    private fun testWebhook(args: JSONObject): JSONObject {
        val sample = JSONObject()
            .put("seq", seq.incrementAndGet())
            .put("type", "webhook_test")
            .put("timestamp_ms", System.currentTimeMillis())
            .put("payload", JSONObject().put("message", args.optString("message", "Hands push event test")))
        val id = args.optString("id").takeIf { it.isNotBlank() }
        val targets = loadWebhooks().filter { id == null || it.id == id }
        require(targets.isNotEmpty()) { "webhook_not_found" }
        val outcomes = JSONArray()
        targets.forEach { hook ->
            outcomes.put(if (isApproved(hook)) postWebhookSync(hook, sample)
            else JSONObject().put("id", hook.id).put("ok", false).put("error", "destination_not_approved"))
        }
        return JSONObject().put("sent", true).put("results", outcomes)
    }

    // Guarded by [lock], as are all writes to the store: a read can never publish a list that a later write already replaced.
    private var hooksCache: List<Webhook>? = null
    private fun loadWebhooks(): List<Webhook> {
        openStores()
        return synchronized(lock) { hooksCache ?: readWebhooks().also { hooksCache = it } }
    }

    /** Old approvals ("host:port") stay valid for the scheme the stored webhook actually uses; the old key is dropped. */
    private fun migrateApprovals(store: SharedPreferences) {
        val old = store.getStringSet(KEY_APPROVED, emptySet()).orEmpty().filter { "://" !in it }
        if (old.isEmpty()) return
        val carried = readWebhooks().mapNotNull { hook -> authorityOf(hook) }
            .filter { destination -> old.any { it == destination.authority.substringAfter("://") } }
            .map { it.authority }
        val kept = store.getStringSet(KEY_APPROVED, emptySet()).orEmpty().filter { "://" in it }.toSet() + carried
        store.edit().putStringSet(KEY_APPROVED, kept).commit()
    }

    private fun readWebhooks(): List<Webhook> {
        return webhookPrefs.all.values.mapNotNull { raw ->
            runCatching {
                val obj = JSONObject(raw as String)
                val evArr = obj.optJSONArray("events")
                val evSet = if (evArr == null) setOf("*") else (0 until evArr.length()).map { evArr.getString(it) }.toSet()
                Webhook(
                    id = obj.getString("id"),
                    url = obj.getString("url"),
                    secret = obj.optString("secret"),
                    events = evSet,
                    targetType = obj.optString("target_type", "generic"),
                    hookName = obj.optString("hook_name", "Hands Phone Event"),
                )
            }.getOrNull()
        }
    }

    private fun dispatchWebhooks(eventType: String, event: JSONObject) {
        val matching = runCatching { loadWebhooks().filter { ("*" in it.events || eventType in it.events) && isApproved(it) } }
            .getOrDefault(emptyList())
        if (matching.isEmpty()) return
        matching.forEach { hook ->
            webhookExecutor.execute { runCatching { postWebhookSync(hook, event) } }
        }
    }

    private fun postWebhookSync(hook: Webhook, event: JSONObject): JSONObject {
        val bodyJson = when (hook.targetType) {
            "openclaw" -> {
                val summary = "Hands phone event [${event.optString("type")}]: ${event.optJSONObject("payload")}"
                JSONObject()
                    .put("text", summary.take(800))
                    .put("mode", "now")
                    .put("name", hook.hookName)
                    .put("hands_event", event)
            }
            else -> event
        }
        val bodyBytes = bodyJson.toString().toByteArray(Charsets.UTF_8)
        // The stored address must still pass the rules at the moment of sending.
        val destination = runCatching { WebhookPolicy.parse(hook.url) }.getOrNull()
            ?: return JSONObject().put("id", hook.id).put("ok", false).put("error", WebhookPolicy.INVALID_URL)
        val request = Request.Builder().url(destination.url)
            .post(bodyBytes.toRequestBody("application/json; charset=utf-8".toMediaType()))
            .header("X-Hands-Event", event.optString("type"))
            .apply {
                if (hook.secret.isNotBlank()) {
                    val mac = Mac.getInstance("HmacSHA256")
                    mac.init(SecretKeySpec(hook.secret.toByteArray(Charsets.UTF_8), "HmacSHA256"))
                    val sig = mac.doFinal(bodyBytes).joinToString("") { "%02x".format(it) }
                    header("X-Hands-Signature", "sha256=$sig")
                    header("Authorization", "Bearer ${hook.secret}")
                }
            }.build()
        return try {
            // One lookup, vetted, and the connection goes to exactly the addresses that passed: the name cannot be
            // re-pointed between the check and the connect.
            httpBase.newBuilder().dns(pinnedDns(destination)).build().newCall(request).execute().use { response ->
                JSONObject().put("id", hook.id).put("status", response.code).put("ok", response.isSuccessful)
            }
        } catch (t: Exception) {
            val code = (generateSequence<Throwable>(t) { it.cause }.firstOrNull { it.message in DNS_CODES })?.message
            JSONObject().put("id", hook.id).put("ok", false).put("error", code ?: "delivery_failed")
        }
    }

    /** Resolves with a deadline, then refuses any answer the rules do not allow for this destination. */
    private fun pinnedDns(destination: WebhookPolicy.Destination) = object : Dns {
      override fun lookup(hostname: String): List<InetAddress> {
        val host = hostname
        val future = dnsExecutor.submit<List<InetAddress>> { resolver(host).toList() }
        val resolved = try { future.get(dnsTimeoutMs, TimeUnit.MILLISECONDS) }
        catch (_: TimeoutException) { future.cancel(true); throw UnknownHostException(DNS_TIMEOUT) }
        catch (_: Exception) { throw UnknownHostException(DNS_FAILED) }
        if (!WebhookPolicy.resolvedAddressAllowed(destination, resolved)) throw UnknownHostException(WebhookPolicy.HOST_NOT_ALLOWED)
        return resolved
      }
    }

    companion object {
        /** Internal marker on a stored event: the client it belongs to. Never leaves the engine. */
        private const val OWNER_KEY = "_owner"

        /**
         * Events that can carry someone's text lose it for readers who may not see it.
         *  - A notification keeps only its time unless the reader is the client chosen for notification sharing.
         *  - A scheduled run keeps its id and action name, but its arguments only for the client that scheduled it (and
         *    for nobody when the owner is unknown): they are agent-written and are deleted from the store after the run.
         * Webhooks are never a reader ([readerClientId] null, no notification access).
         */
        internal fun forReader(event: JSONObject, readerClientId: String?, mayReadNotifications: Boolean): JSONObject {
            val owner = event.optString(OWNER_KEY)
            val payload = event.optJSONObject("payload") ?: JSONObject()
            val redacted: JSONObject? = when (event.optString("type")) {
                "notification" -> if (mayReadNotifications) null
                    else JSONObject().put("content_mode", "redacted").put("captured_at_ms", payload.optLong("captured_at_ms"))
                "scheduler" -> if (readerClientId != null && owner.isNotEmpty() && owner == readerClientId) null
                    else JSONObject().put("id", payload.optString("id")).put("action", payload.optString("action")).put("content_mode", "redacted")
                else -> null
            }
            if (redacted == null && !event.has(OWNER_KEY)) return event
            return JSONObject(event.toString()).apply { remove(OWNER_KEY); redacted?.let { put("payload", it) } }
        }

        const val PREFS_WEBHOOKS_LEGACY = "hands.webhooks"
        const val PREFS_WEBHOOKS = "hands.webhooks.enc"
        private const val PREFS_APPROVED = "hands.webhook_hosts"
        private const val KEY_APPROVED = "approved"
        private const val MAX_WEBHOOKS = 16
        private const val BLOCKED_PREFIX = "blocked:"
        const val DNS_TIMEOUT = "webhook_dns_timeout"
        const val DNS_FAILED = "webhook_dns_failed"
        private val DNS_CODES = setOf(DNS_TIMEOUT, DNS_FAILED, WebhookPolicy.HOST_NOT_ALLOWED)
        private const val MAX_EVENTS = 250
        private val KNOWN_TYPES = listOf(
            "notification",
            "battery",
            "network",
            "screen",
            "scheduler",
            "arm_state",
            "webhook_test",
        )
        val ACTIONS = setOf(
            "device.events.subscribe",
            "device.events.unsubscribe",
            "device.events.list",
            "device.events.poll",
            "device.webhooks.set",
            "device.webhooks.list",
            "device.webhooks.delete",
            "device.webhooks.test",
        )
    }
}
