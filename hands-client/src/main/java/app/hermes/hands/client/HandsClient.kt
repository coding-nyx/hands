package app.hermes.hands.client

import java.net.URI
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject

data class HandsClientState(
    val configured: Boolean = false,
    val reachable: Boolean = false,
    val armed: Boolean = false,
    val backend: String = "",
    val target: String = "",
    val a11yBound: Boolean = false,
    val screenControlAvailable: Boolean = false,
    val privacyActive: Boolean = false,
    val agentScreen: Boolean = false,
    val capabilities: Set<String> = emptySet(),
    val protectedPackages: Set<String> = emptySet(),
    val keepAwakeJson: String = """{"enabled":false,"available":false}""",
    /** Raw wire code of the last problem. For logs and the host plugin only: use [HandsLinkCopy] for anything people read. */
    val error: String? = null,
    /** [armed] is a gating value (false unless Hands said true); [control] is the honest one. */
    val control: HandsControl = HandsControl.OFF,
    val linkError: HandsLinkError? = null,
    val details: HandsStatusDetails = HandsStatusDetails(),
    val compat: HandsCompat = HandsCompat.UNKNOWN,
    /** When Hands last answered `/v1/status` (epoch ms), or null if it never has. */
    val lastStatusAtMs: Long? = null,
    /** The last control state we actually read before losing sight of Hands (ON or OFF), or null. */
    val lastKnownControl: HandsControl? = null,
) {
    /** True when we cannot currently see Hands. */
    val controlUnknown: Boolean get() = control == HandsControl.UNKNOWN
    fun statusAgeMs(now: Long): Long? = lastStatusAtMs?.let { (now - it).coerceAtLeast(0) }
    /** The sentence to show for the current problem, if any. */
    val problem: String? get() = if (linkError == null || linkError == HandsLinkError.COMMAND_FAILED) HandsLinkCopy.message(error)
        else HandsLinkCopy.message(linkError)
}

/** [httpStatus] is Hands' HTTP status when it answered (0 when there was no answer), so callers can tell a 401 from a 403. */
data class HandsReply(val ok: Boolean, val resultJson: String = "{}", val errorCode: String = "", val message: String = "", val httpStatus: Int = 0)

/** The selected external owner never falls back to Companion's local control implementation. */
class HandsClient(
    private val store: HandsConnectionStore,
    private val http: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(5, TimeUnit.SECONDS).readTimeout(125, TimeUnit.SECONDS)
        .followRedirects(false).followSslRedirects(false).build(),
    private val endpointAllowed: (String) -> Boolean = ::isHandsEndpoint,
    private val clock: () -> Long = System::currentTimeMillis,
    /** This build's version code, for the minimum-Companion check. 0 skips that check. */
    private val companionVersion: Int = 0,
) {
    // A selected Hands we have not asked yet is "unknown", not "off".
    private val mutable = MutableStateFlow(HandsClientState(configured = store.isSelected(),
        control = if (store.isSelected()) HandsControl.UNKNOWN else HandsControl.OFF))
    val state: StateFlow<HandsClientState> = mutable
    private val leases = mutableMapOf<String, LinkedHashSet<String>>()
    private val snapshots = mutableMapOf<String, String>()
    private val observationEpochs = mutableMapOf<String, Long>()
    private val controllerEpochs = mutableMapOf<String, Long>()
    private var inFlight = 0
    private var controlEpoch = 0L
    private val lock = Mutex()
    private data class Prepared(val connection: HandsConnection, val controlEpoch: Long,
        val observationEpoch: Long, val controllerEpoch: Long)

    suspend fun connect(token: String, endpoint: String): Boolean = lock.withLock {
        require(token.isNotBlank() && token.length <= 4096 && !token.any { it.isISOControl() }) { "Invalid Hands token" }
        require(endpointAllowed(endpoint)) { "Hands must use the approved loopback endpoint" }
        val connection = HandsConnection(endpoint.trimEnd('/'), token)
        if (store.isSelected() && !releaseAll()) {
            // A fresh local approval can repair unreadable credentials only after proving control is off.
            if (store.load() != null) return@withLock false
            val status = request(connection, "/v1/status")
            if (!status.ok || JSONObject(status.resultJson).optBoolean("armed") || JSONObject(status.resultJson).optBoolean("privacy_active")) return@withLock false
        }
        store.save(connection)
        controlEpoch++
        snapshots.clear()
        observationEpochs.clear()
        mutable.value = HandsClientState(configured = true, control = HandsControl.UNKNOWN)
        // Keep the approved owner selected even if its foreground server has stopped.
        refreshUnlocked()
        true
    }

    suspend fun refresh(): HandsClientState = lock.withLock { refreshUnlocked(); mutable.value }

    /** Whether this Companion currently holds any Hands control holder (a lease it issued and has not released). */
    suspend fun holdsControl(): Boolean = lock.withLock { leases.values.any { it.isNotEmpty() } }

    /** Queries the live video stream status on Hands. */
    suspend fun streamStatus(controllerId: String): HandsReply =
        command("device.stream.status", "{}", controllerId)

    /** Prepares a lease-bound live video stream session on Hands (`GET /v1/stream`). */
    suspend fun streamStart(
        controllerId: String,
        codec: String = "jpeg",
        maxEdge: Int = 768,
        fps: Int = 5,
        bitrateKbps: Int = 1500,
        jpegQuality: Int = 72,
        compositeCursor: Boolean = true,
        dedupeStaticFrames: Boolean = true,
    ): HandsReply {
        val args = JSONObject()
            .put("codec", codec)
            .put("max_edge", maxEdge)
            .put("fps", fps)
            .put("bitrate_kbps", bitrateKbps)
            .put("jpeg_quality", jpegQuality)
            .put("composite_cursor", compositeCursor)
            .put("dedupe_static_frames", dedupeStaticFrames)
        return command("device.stream.start", args.toString(), controllerId)
    }

    /** Stops any active live video stream on Hands. */
    suspend fun streamStop(controllerId: String): HandsReply =
        command("device.stream.stop", "{}", controllerId)

    /** Injects a stateful low-latency touch event (`down`, `move`, `up`, `cancel`). */
    suspend fun touch(
        controllerId: String,
        phase: String,
        x: Double? = null,
        y: Double? = null,
    ): HandsReply {
        val args = JSONObject().put("phase", phase)
        if (x != null) args.put("x", x)
        if (y != null) args.put("y", y)
        return command("device.touch", args.toString(), controllerId)
    }

    suspend fun command(action: String, argumentsJson: String, controllerId: String): HandsReply {
        if (controllerId.isBlank()) return HandsReply(false, errorCode = "invalid_controller")
        val arguments = try { JSONObject(argumentsJson) } catch (_: Exception) {
            return HandsReply(false, errorCode = "bad_args", message = "Arguments must be an object")
        }
        val requestedLease = arguments.optString("lease_id").takeIf(String::isNotBlank)
        // A host must never borrow a lease supplied by another host/profile or in status metadata.
        arguments.remove("lease_id")
        try {
            arguments.optJSONArray("xy")?.takeIf { it.length() == 2 }?.let {
                if (!arguments.has("x")) arguments.put("x", it.getDouble(0))
                if (!arguments.has("y")) arguments.put("y", it.getDouble(1))
            }
        } catch (_: Exception) { return HandsReply(false, errorCode = "bad_args", message = "Click coordinates must be numeric") }
        val body = JSONObject().put("action", action).put("arguments", arguments).put("controller_id", controllerId)
        val prepared = lock.withLock {
            if (action in setOf("device.disarm", "device.arm.renew") &&
                (requestedLease == null || requestedLease !in leases[controllerId].orEmpty())) {
                return HandsReply(false, errorCode = "lease_mismatch", message = "This controller does not own the requested Hands lease")
            }
            val holder = if (action in setOf("device.disarm", "device.arm.renew")) requestedLease
                else leases[controllerId]?.lastOrNull()
            holder?.let { body.put("lease_id", it) }
            if (action in setOf("device.click", "device.long_press", "device.double_tap", "device.pinch", "device.type", "device.swipe", "device.scroll") &&
                listOf("ref", "from_ref", "to_ref").any { arguments.optString(it).isNotBlank() } && !arguments.has("snapshot_id")) {
                val snapshot = snapshots[controllerId] ?: return HandsReply(false, errorCode = "stale_ref", message = "Obtain a fresh snapshot for this controller")
                arguments.put("snapshot_id", snapshot)
            }
            if (action in INVALIDATE_OBSERVATION) {
                snapshots.remove(controllerId)
                observationEpochs[controllerId] = (observationEpochs[controllerId] ?: 0L) + 1L
            }
            store.load()?.also { inFlight++ }?.let { Prepared(it, controlEpoch,
                observationEpochs[controllerId] ?: 0L, controllerEpochs[controllerId] ?: 0L) }
        } ?: return HandsReply(false, errorCode = if (store.isSelected()) "hands_credentials_unavailable" else "hands_not_connected")
        val (connection, requestEpoch, observationEpoch, controllerEpoch) = prepared
        try {
            val reply = request(connection, "/v1/commands", body)
            return lock.withLock {
                if (store.load() != connection) return@withLock HandsReply(false, errorCode = "hands_owner_changed")
                if (requestEpoch != controlEpoch) return@withLock HandsReply(false, errorCode = "disarmed", message = "Control stopped while the command was running")
                if (controllerEpoch != (controllerEpochs[controllerId] ?: 0L)) {
                    // A disconnected lane must not acquire a holder from a late ARM reply.
                    // This is that controller's own issued holder, never a status lease.
                    if (action == "device.arm" && reply.ok) {
                        val issued = runCatching { JSONObject(reply.resultJson).optString("lease_id") }.getOrNull()
                            ?.takeIf(String::isNotBlank)
                        if (issued != null) {
                            leases.getOrPut(controllerId) { linkedSetOf() }.add(issued)
                            releaseHolder(connection, controllerId, issued)
                        }
                    }
                    return@withLock HandsReply(false, errorCode = "disarmed", message = "This controller lane closed while the command was running")
                }
                if (reply.ok) {
                    val result = runCatching { JSONObject(reply.resultJson) }.getOrDefault(JSONObject())
                    val controlStopped = action == "device.agent_screen.stop" ||
                        result.opt("local_approval_required") == true || result.opt("armed") == false ||
                        result.opt("privacy_active") == true
                    if (controlStopped) {
                        controlEpoch++
                        leases.clear()
                        snapshots.clear()
                        observationEpochs.clear()
                        mutable.value = mutable.value.copy(keepAwakeJson = """{"enabled":false,"available":false}""")
                    }
                    if (!controlStopped && action == "device.arm") result.optString("lease_id").takeIf(String::isNotBlank)?.let {
                        leases.getOrPut(controllerId) { linkedSetOf() }.add(it)
                    }
                    if (action == "device.disarm") leases[controllerId]?.remove(requestedLease)
                    if (!controlStopped && (observationEpochs[controllerId] ?: 0L) == observationEpoch) {
                        val snapshot = if (action == "device.snapshot") result else result.optJSONObject("snapshot")
                        if (snapshot?.optJSONArray("nodes") != null) snapshot.optString("snapshot_id").takeIf(String::isNotBlank)?.let {
                            snapshots[controllerId] = it
                        }
                    }
                    if (result.has("lease_id") && result.optString("lease_id") !in leases[controllerId].orEmpty()) result.remove("lease_id")
                    val linkWasDown = mutable.value.linkError != null
                    updateState(if (controlStopped) JSONObject(result.toString()).put("armed", false) else result,
                        statusMetadata = action in setOf("device.status", "device.agent_screen.status"))
                    // The link just came back but control is still unread: ask Hands right away rather than waiting for a poll.
                    if (linkWasDown && mutable.value.control == HandsControl.UNKNOWN) refreshUnlocked()
                    return@withLock reply.copy(resultJson = result.toString())
                }
                when (reply.errorCode) {
                    "lease_mismatch", "lease_expired" -> leases[controllerId]?.remove(body.optString("lease_id"))
                    "disarmed", "privacy_active" -> { leases.remove(controllerId); snapshots.remove(controllerId); observationEpochs.remove(controllerId) }
                }
                reply
            }
        } finally {
            withContext(NonCancellable) { lock.withLock { inFlight-- } }
        }
    }

    /** Explicit operator stop. Relay callers use command(), which always scopes release to their lease. */
    suspend fun stopAll(): Boolean = lock.withLock {
        val connection = store.load() ?: return@withLock !store.isSelected()
        val reply = request(connection, "/v1/commands", JSONObject().put("action", "device.disarm")
            .put("arguments", JSONObject()).put("controller_id", "companion-local-ui"))
        if (!reply.ok) return@withLock false
        controlEpoch++
        leases.clear()
        snapshots.clear()
        observationEpochs.clear()
        updateState(JSONObject(reply.resultJson).put("armed", false))
        true
    }

    /** How a disconnect ended. Companion's own copy of the credential is cleared in every case except [BLOCKED]. */
    enum class DisconnectOutcome {
        /** Hands confirmed control is off and deleted this phone's credential. */
        REVOKED,
        /** Hands no longer recognised the credential (401): it had already been removed there. */
        ALREADY_REMOVED,
        /** Hands could not be reached, or does not know the command: the credential may still be valid there. */
        NOT_REACHED,
        /** Control is still on (or being used) in Hands, or the credential could not be read: nothing was changed. */
        BLOCKED,
        /** Hands refused the request itself (HTTP 403: a browser Origin, chunked body or wrong Host): nothing was changed, and the credential may still be valid. */
        REFUSED,
    }

    /** The outcome of the last [disconnect] or [disconnectCompletely]. */
    @Volatile var lastDisconnect: DisconnectOutcome = DisconnectOutcome.REVOKED
        private set

    /** False after a disconnect that could not remove this phone's access on the Hands side. */
    val lastDisconnectRevokedAccess: Boolean get() = lastDisconnect != DisconnectOutcome.NOT_REACHED

    /** An uncertain release keeps external mode selected; the operator can stop it in Hands. */
    suspend fun disconnect(): Boolean = lock.withLock { disconnectUnlocked(stopFirst = false) != DisconnectOutcome.BLOCKED }

    /** Stop control, release this phone's holders, delete its credential in Hands, then forget it here. */
    suspend fun disconnectCompletely(): DisconnectOutcome = lock.withLock { disconnectUnlocked(stopFirst = true) }

    /**
     * Hands answers 401 for a token it does not know, but also 403 for a browser Origin, a chunked body or a wrong Host:
     * only a 401 means "already removed". The status travels with the reply, never in shared state.
     */
    private fun unreadableOutcome(reply: HandsReply): DisconnectOutcome? = when {
        reply.errorCode == HandsLinkError.UNAUTHORIZED.wire && reply.httpStatus == 401 -> DisconnectOutcome.ALREADY_REMOVED
        reply.httpStatus == 403 -> DisconnectOutcome.REFUSED
        reply.errorCode == HandsLinkError.UNREACHABLE.wire -> DisconnectOutcome.NOT_REACHED
        else -> null
    }

    private suspend fun disconnectUnlocked(stopFirst: Boolean): DisconnectOutcome {
        var outcome = DisconnectOutcome.REVOKED
        val connection = store.load()
        // A Hands that no longer knows our token (401) or cannot be reached cannot be told to stop anything; the first
        // is a finished job, the second is reported. Any other failure means control may still be on: keep everything.
        if (stopFirst && connection != null) {
            val reply = request(connection, "/v1/commands", JSONObject().put("action", "device.disarm")
                .put("arguments", JSONObject()).put("controller_id", "companion-local-ui"))
            if (reply.ok) {
                controlEpoch++; leases.clear(); snapshots.clear(); observationEpochs.clear()
            } else outcome = unreadableOutcome(reply) ?: return recordBlocked()
            if (outcome == DisconnectOutcome.REFUSED) return record(outcome)
        }
        if (outcome == DisconnectOutcome.REVOKED) {
            val refused = releaseAllDetailed()
            if (refused != null) outcome = unreadableOutcome(refused) ?: return recordBlocked()
            if (outcome == DisconnectOutcome.REFUSED) return record(outcome)
        }
        if (outcome == DisconnectOutcome.REVOKED && connection != null) {
            // Ask Hands to delete this client's credential so Disconnect leaves no valid token behind.
            val reply = request(connection, "/v1/commands", JSONObject().put("action", REVOKE_SELF)
                .put("arguments", JSONObject()).put("controller_id", "companion-local-ui"))
            outcome = when {
                reply.ok -> DisconnectOutcome.REVOKED
                reply.errorCode == HandsLinkError.UNAUTHORIZED.wire && reply.httpStatus == 401 -> DisconnectOutcome.ALREADY_REMOVED
                // Hands refused the request itself: the credential may well still be valid, so keep Companion's copy.
                reply.httpStatus == 403 -> return record(DisconnectOutcome.REFUSED)
                else -> DisconnectOutcome.NOT_REACHED
            }
        }
        leases.clear()
        store.clear()
        controlEpoch++
        snapshots.clear()
        observationEpochs.clear()
        mutable.value = HandsClientState()
        lastDisconnect = outcome
        return outcome
    }

    private fun recordBlocked(): DisconnectOutcome = record(DisconnectOutcome.BLOCKED)
    private fun record(outcome: DisconnectOutcome): DisconnectOutcome = outcome.also { lastDisconnect = it }

    /** Release only holders issued to this controller; lane cleanup is never a global stop. */
    suspend fun releaseController(controllerId: String): Boolean = lock.withLock {
        if (controllerId.isBlank()) return@withLock false
        controllerEpochs[controllerId] = (controllerEpochs[controllerId] ?: 0L) + 1L
        snapshots.remove(controllerId)
        observationEpochs.remove(controllerId)
        val owned = leases[controllerId]?.toList().orEmpty()
        if (owned.isEmpty()) return@withLock true
        val connection = store.load() ?: run {
            mutable.value = noted(HandsLinkError.CREDENTIALS_UNAVAILABLE.wire)
            return@withLock false
        }
        var released = true
        for (holder in owned) if (!releaseHolder(connection, controllerId, holder)) released = false
        if (leases[controllerId]?.isEmpty() == true) leases.remove(controllerId)
        released
    }

    /** Called only under [lock], with an exact holder learned from this controller's ARM. */
    private suspend fun releaseHolder(connection: HandsConnection, controllerId: String, holder: String): Boolean {
        val reply = request(connection, "/v1/commands", JSONObject().put("action", "device.disarm")
            .put("arguments", JSONObject()).put("controller_id", controllerId).put("lease_id", holder))
        if (reply.ok || reply.errorCode in setOf("disarmed", "lease_mismatch", "lease_expired")) {
            leases[controllerId]?.remove(holder)
            if (reply.ok) updateState(JSONObject(reply.resultJson))
            return true
        }
        mutable.value = noted(HandsLinkError.RELEASE_UNCERTAIN.wire)
        return false
    }

    private suspend fun releaseAll(): Boolean = releaseAllDetailed() == null

    /** Null when everything this phone held is released and Hands reports control off; otherwise why not. */
    private suspend fun releaseAllDetailed(): HandsReply? {
        val connection = store.load() ?: return if (store.isSelected()) HandsReply(false, errorCode = HandsLinkError.CREDENTIALS_UNAVAILABLE.wire) else null
        if (inFlight > 0) {
            mutable.value = noted(HandsLinkError.COMMAND_IN_PROGRESS.wire)
            return HandsReply(false, errorCode = HandsLinkError.COMMAND_IN_PROGRESS.wire)
        }
        for ((controller, holders) in leases.mapValues { it.value.toList() }) {
            for (holder in holders) {
                val result = request(connection, "/v1/commands", JSONObject().put("action", "device.disarm")
                    .put("arguments", JSONObject()).put("controller_id", controller).put("lease_id", holder))
                if (!result.ok && result.errorCode !in setOf("disarmed", "lease_mismatch", "lease_expired")) return result
                leases[controller]?.remove(holder)
            }
            leases.remove(controller)
        }
        val status = request(connection, "/v1/status")
        if (!status.ok) return status
        updateState(JSONObject(status.resultJson), statusMetadata = true)
        if (mutable.value.armed || mutable.value.privacyActive) {
            mutable.value = noted(HandsLinkError.OWNER_ACTIVE.wire)
            return HandsReply(false, errorCode = HandsLinkError.OWNER_ACTIVE.wire)
        }
        return null
    }

    private suspend fun refreshUnlocked() {
        val connection = store.load() ?: run {
            if (store.isSelected()) mutable.value = failed(HandsLinkError.CREDENTIALS_UNAVAILABLE)
            return
        }
        val reply = request(connection, "/v1/status")
        if (reply.ok) updateState(JSONObject(reply.resultJson), statusMetadata = true)
    }

    private fun updateState(result: JSONObject, statusMetadata: Boolean = false) {
        val old = mutable.value
        val protected = if (statusMetadata) result.optJSONArray("protected_packages")?.let { rows ->
            (0 until minOf(rows.length(), 100)).mapNotNull { index ->
                (rows.opt(index) as? String)?.takeIf { it.length in 3..255 && PROTECTED_RULE.matches(it) }
            }.toSet()
        }.orEmpty() else old.protectedPackages
        val keepAwake = if (statusMetadata) result.optJSONObject("keep_awake")
            ?.takeIf { it.opt("enabled") is Boolean }?.let { JSONObject(it.toString()).put("available", true).toString() }
            ?: """{"enabled":false,"available":false}""" else old.keepAwakeJson
        val screenControlAvailable = if (statusMetadata) (result.opt("screen_control_available") as? Boolean)
            ?: (result.opt("lanes") == "l0+l1") else old.screenControlAvailable
        val armedNow = if (result.has("armed")) result.optBoolean("armed") else old.armed
        // Hands answered, so control is known again. A reply that doesn't say keeps what we last read.
        // Only a reply that states `armed` can decide control. Any other success (an agent click, a notification
        // command) proves Hands is reachable but says nothing about control, so UNKNOWN stays UNKNOWN until a status reply.
        val control = if (result.has("armed")) (if (armedNow) HandsControl.ON else HandsControl.OFF) else old.control
        val details = if (statusMetadata) HandsStatusDetails.from(result) else old.details
        val compat = if (statusMetadata) HandsProtocol.evaluate(details.protocolVersion, details.minCompanion, companionVersion) else old.compat
        mutable.value = old.copy(configured = true, reachable = true, error = null, linkError = null,
            control = control, lastKnownControl = if (control != HandsControl.UNKNOWN) control else old.lastKnownControl, details = details, compat = compat,
            lastStatusAtMs = if (statusMetadata) clock() else old.lastStatusAtMs,
            armed = armedNow,
            backend = result.optString("backend", old.backend), target = result.optString("target", old.target),
            a11yBound = result.optBoolean("a11y_bound", old.a11yBound),
            screenControlAvailable = screenControlAvailable,
            privacyActive = result.optBoolean("privacy_active", old.privacyActive),
            agentScreen = result.optJSONObject("agent_screen")?.optBoolean("active")
                ?: (result.opt("agent_screen") as? Boolean) ?: old.agentScreen,
            protectedPackages = protected, keepAwakeJson = keepAwake,
            capabilities = result.optJSONArray("capabilities")?.let { rows ->
                (0 until rows.length()).mapNotNull { rows.optString(it).takeIf(String::isNotBlank) }.toSet()
            } ?: old.capabilities)
    }

    private suspend fun request(connection: HandsConnection, path: String, body: JSONObject? = null): HandsReply = withContext(Dispatchers.IO) {
        if (!endpointAllowed(connection.endpoint)) {
            mutable.value = failed(HandsLinkError.INVALID_ENDPOINT)
            return@withContext HandsReply(false, errorCode = HandsLinkError.INVALID_ENDPOINT.wire,
                message = HandsLinkCopy.message(HandsLinkError.INVALID_ENDPOINT).orEmpty())
        }
        val attempts = if (body == null) 2 else 1
        for (attempt in 1..attempts) {
            try {
                val builder = Request.Builder().url(connection.endpoint.trimEnd('/') + path)
                    .header("Authorization", "Bearer ${connection.token}")
                    .header("Accept", "application/json")
                if (body != null) builder.post(body.toString().toRequestBody("application/json".toMediaType()))
                http.newCall(builder.build()).execute().use { response ->
                    val raw = response.body?.string().orEmpty()
                    val parsed = runCatching { JSONObject(raw) }.getOrNull()
                    if (!response.isSuccessful || parsed == null || parsed.opt("ok") !is Boolean) {
                        val link = if (response.code == 401 || response.code == 403) HandsLinkError.UNAUTHORIZED else HandsLinkError.INVALID_RESPONSE
                        mutable.value = failed(link)
                        return@withContext HandsReply(false, errorCode = link.wire, message = HandsLinkCopy.message(link).orEmpty(), httpStatus = response.code)
                    }
                    if (parsed.getBoolean("ok")) {
                        val result = parsed.optJSONObject("result") ?: JSONObject()
                        return@withContext HandsReply(true, result.toString(), httpStatus = response.code)
                    } else {
                        val error = parsed.optJSONObject("error") ?: JSONObject()
                        val code = error.optString("code", "hands_command_failed")
                        mutable.value = noted(code)
                        return@withContext HandsReply(false, errorCode = code, message = error.optString("message"), httpStatus = response.code)
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                if (attempt < attempts) {
                    kotlinx.coroutines.delay(250L)
                    continue
                }
                mutable.value = failed(HandsLinkError.UNREACHABLE)
                return@withContext HandsReply(false, errorCode = HandsLinkError.UNREACHABLE.wire,
                    message = HandsLinkCopy.message(HandsLinkError.UNREACHABLE).orEmpty())
            }
        }
        HandsReply(false, errorCode = HandsLinkError.UNREACHABLE.wire, message = HandsLinkCopy.message(HandsLinkError.UNREACHABLE).orEmpty())
    }

    /**
     * Hands could not be read. We say so (control UNKNOWN, with the last state we did see) instead of
     * claiming it is off: a Hands that re-arms by itself may well be armed.
     *
     * [HandsClientState.armed] still goes false here on purpose. It is the value the host's gating reads,
     * and an unreadable Hands is never treated as armed (commands could not reach it anyway).
     */
    private fun failed(link: HandsLinkError): HandsClientState {
        val old = mutable.value
        val seen = if (old.control != HandsControl.UNKNOWN) old.control else old.lastKnownControl
        return old.copy(reachable = false, armed = false, screenControlAvailable = false,
            keepAwakeJson = KEEP_AWAKE_OFF, control = HandsControl.UNKNOWN, lastKnownControl = seen,
            error = link.wire, linkError = link)
    }

    /** A problem that does not change what we know about control (Hands answered, or this is local bookkeeping). */
    private fun noted(wire: String): HandsClientState =
        mutable.value.copy(error = wire, linkError = HandsLinkError.fromWire(wire) ?: HandsLinkError.COMMAND_FAILED)

    companion object {
        /** Hands command that ends the calling client's own credential. */
        const val REVOKE_SELF = "device.client.revoke_self"
        private const val KEEP_AWAKE_OFF = """{"enabled":false,"available":false}"""
        private val PROTECTED_RULE = Regex("^[a-z_][a-z0-9_]*(\\.[a-z0-9_]+)+(\\.\\*)?$")
        private val INVALIDATE_OBSERVATION = setOf("device.arm", "device.disarm", "device.click", "device.touch", "device.long_press", "device.double_tap", "device.pinch", "device.type", "device.swipe",
            "device.scroll", "device.press", "device.open_app", "device.screenshot", "device.agent_screen.start", "device.agent_screen.stop")
        fun controllerId(origin: String, profile: String): String = MessageDigest.getInstance("SHA-256")
            .digest((origin.trimEnd('/') + "\n" + profile).toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
        fun isHandsEndpoint(raw: String): Boolean = runCatching {
            val uri = URI(raw)
            uri.scheme == "http" && uri.host == "127.0.0.1" && uri.port == 8765 &&
                uri.rawUserInfo == null && uri.rawQuery == null && uri.rawFragment == null && uri.path in listOf("", "/")
        }.getOrDefault(false)
    }
}
