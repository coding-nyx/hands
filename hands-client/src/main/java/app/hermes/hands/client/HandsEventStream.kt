package app.hermes.hands.client

import java.io.EOFException
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.ProducerScope
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request

enum class StreamHealth {
    /** Not collecting, or no usable connection. */
    OFF,
    CONNECTING,
    /** Hands said `ready`: events arrive as they happen. */
    LIVE,
    /** The stream dropped; trying again. Callers should poll meanwhile. */
    RECONNECTING,
    /** This Hands has no event stream. Poll instead; check again after Hands changes. */
    NOT_OFFERED,
    /** Hands refused our token. Reconnecting won't help. */
    AUTH_FAILED,
}

/**
 * A Hands event. The payload is deliberately not kept: events can carry notification content, and every
 * consumer here only needs to know that something happened (then asks Hands through the normal, consented commands).
 */
data class HandsEvent(val seq: Long, val type: String)

/**
 * Consumer of Hands' `GET /v1/events` (server-sent events) over the approved loopback connection.
 *
 * - Cold flow: the connection exists only while something collects, and is cancelled with the collector.
 *   No wake lock, no service; it is one loopback socket.
 * - Reconnects with backoff after a drop. [health] says whether events are flowing so callers can slow their
 *   polling only when the stream is genuinely live.
 * - An authorization failure or a Hands without the route (an older build) ends the flow. It never loops.
 * - Hands does not replay missed events on reconnect, so callers should do one ordinary poll after each LIVE.
 * - Payloads are never logged or retained.
 */
class HandsEventStream(
    private val store: HandsConnectionStore,
    private val http: OkHttpClient = defaultHttp(),
    private val endpointAllowed: (String) -> Boolean = HandsClient::isHandsEndpoint,
    private val backoffMs: List<Long> = listOf(1_000L, 2_000L, 5_000L, 10_000L, 30_000L),
    private val sleep: suspend (Long) -> Unit = { delay(it) },
    private val now: () -> Long = System::currentTimeMillis,
    /** The backoff restarts only after a stream stayed live this long, so a server that drops right after `ready` is not retried every second. */
    private val stableAfterMs: Long = 30_000L,
) {
    private val mutableHealth = MutableStateFlow(StreamHealth.OFF)
    val health: StateFlow<StreamHealth> = mutableHealth

    /** Events of the given [types] (all when empty), as Hands emits them. `ready` and heartbeats are not events. */
    fun events(types: Set<String> = emptySet()): Flow<HandsEvent> = channelFlow {
        val current = java.util.concurrent.atomic.AtomicReference<Call?>()
        // The flow ends when the pump gives up (refused token, no such route, connection removed), not only when cancelled.
        launch(Dispatchers.IO) {
            try { pump(types) { current.set(it) } } finally {
                // A refusal stays visible after the flow ends so callers know why they are polling.
                mutableHealth.update { if (it == StreamHealth.AUTH_FAILED || it == StreamHealth.NOT_OFFERED) it else StreamHealth.OFF }
            }
            close()
        }
        awaitClose { current.get()?.cancel() }
    }

    private sealed interface Outcome {
        data class Ended(val liveForMs: Long) : Outcome
        data object Failed : Outcome
        data object AuthFailed : Outcome
        data object NotOffered : Outcome
    }

    private suspend fun ProducerScope<HandsEvent>.pump(types: Set<String>, setCall: (Call?) -> Unit) {
        var attempt = 0
        while (currentCoroutineContext().isActive) {
            val connection = store.load()
            if (connection == null || !endpointAllowed(connection.endpoint)) {
                mutableHealth.value = StreamHealth.OFF
                return
            }
            mutableHealth.value = if (attempt == 0) StreamHealth.CONNECTING else StreamHealth.RECONNECTING
            val outcome = readOnce(connection, types, setCall)
            if (!currentCoroutineContext().isActive) return
            when (outcome) {
                is Outcome.AuthFailed -> { mutableHealth.value = StreamHealth.AUTH_FAILED; return }
                is Outcome.NotOffered -> { mutableHealth.value = StreamHealth.NOT_OFFERED; return }
                is Outcome.Ended -> attempt = if (outcome.liveForMs >= stableAfterMs) 0 else attempt + 1
                is Outcome.Failed -> attempt++
            }
            mutableHealth.value = StreamHealth.RECONNECTING
            // First retry after a clean drop or a first failure waits the shortest time; repeated failures wait longer.
            sleep(backoffMs[(attempt - 1).coerceIn(0, backoffMs.lastIndex)])
        }
    }

    private suspend fun ProducerScope<HandsEvent>.readOnce(connection: HandsConnection, types: Set<String>, setCall: (Call?) -> Unit): Outcome {
        val query = if (types.isEmpty()) "" else "?types=" + types.joinToString(",")
        val request = Request.Builder().url(connection.endpoint.trimEnd('/') + "/v1/events" + query)
            .header("Authorization", "Bearer ${connection.token}")
            .header("Accept", "text/event-stream")
            .build()
        val call = http.newCall(request)
        setCall(call)
        var liveAt = -1L
        try {
            call.execute().use { response ->
                when {
                    response.code == 401 || response.code == 403 -> return Outcome.AuthFailed
                    response.code >= 500 -> return Outcome.Failed
                    !response.isSuccessful -> return Outcome.NotOffered
                    // An older Hands answers unknown routes with JSON, not a stream.
                    response.header("Content-Type").orEmpty().lowercase().startsWith("text/event-stream").not() -> return Outcome.NotOffered
                }
                val source = response.body?.source() ?: return Outcome.Failed
                var type = ""
                var seq = 0L
                while (currentCoroutineContext().isActive) {
                    val line = try { source.readUtf8LineStrict(MAX_LINE) } catch (_: EOFException) { break }
                    when {
                        line.isEmpty() -> {
                            if (type == "ready") { liveAt = now(); mutableHealth.value = StreamHealth.LIVE }
                            else if (type.isNotEmpty()) send(HandsEvent(seq, type))
                            type = ""; seq = 0L
                        }
                        line.startsWith(":") -> Unit // heartbeat or comment
                        line.startsWith("event:") -> type = line.removePrefix("event:").trim()
                        line.startsWith("id:") -> seq = line.removePrefix("id:").trim().toLongOrNull() ?: 0L
                        // `data:` is read and dropped on purpose.
                    }
                }
            }
            return Outcome.Ended(if (liveAt >= 0) now() - liveAt else -1L)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: IOException) {
            return if (liveAt >= 0) Outcome.Ended(now() - liveAt) else Outcome.Failed
        } finally {
            setCall(null)
        }
    }

    companion object {
        private const val MAX_LINE = 65_536L
        /** Longer than Hands' 20 s heartbeat, so a silent server is noticed within a minute. */
        private const val READ_TIMEOUT_SECONDS = 45L

        fun defaultHttp(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(5, TimeUnit.SECONDS).readTimeout(READ_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false).build()
    }
}
