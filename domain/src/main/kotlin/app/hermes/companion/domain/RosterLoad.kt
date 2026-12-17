package app.hermes.companion.domain

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async

/** Local request revisions, not server revisions; archived queries are distinct resources. */
data class RosterKey(val origin: String, val profileId: String, val archived: Boolean)
enum class LoadPhase { IDLE, LOADING, FRESH, STALE, FAILED }
data class LoadState(
    val key: RosterKey? = null,
    val revision: Long = 0,
    val phase: LoadPhase = LoadPhase.IDLE,
    val switchingProfile: Boolean = false,
) {
    val loading: Boolean get() = phase == LoadPhase.LOADING
    val stale: Boolean get() = key != null && phase != LoadPhase.FRESH
    fun accepts(key: RosterKey, revision: Long, origin: String?, profileId: String?): Boolean =
        this.key == key && this.revision == revision && origin == key.origin && profileId == key.profileId
}

data class RosterRequest<T>(val key: RosterKey, val revision: Long, val result: Deferred<Result<T>>)

/** Shared work belongs to the owner scope; cancelling a waiter does not cancel it. */
class RosterCoalescer<T>(private val scope: CoroutineScope) {
    private var revision = 0L
    private val requests = mutableMapOf<RosterKey, RosterRequest<T>>()
    @Synchronized
    fun request(key: RosterKey, fetch: suspend () -> T): RosterRequest<T> {
        requests[key]?.takeIf { !it.result.isCompleted }?.let { return it.copy(revision = ++revision) }
        val result = scope.async(start = CoroutineStart.LAZY) { runCatching { fetch() } }
        val request = RosterRequest(key, ++revision, result)
        requests[key] = request
        result.invokeOnCompletion { synchronized(this) { if (requests[key] === request) requests.remove(key) } }
        result.start()
        return request
    }
}

/** Synchronous user intent ownership, independent of suspend completion order. */
class SelectionRevision {
    private var revision = 0L
    fun current(): Long = revision
    fun advance(): Long = ++revision
    fun owns(ticket: Long): Boolean = ticket == revision
    fun runIfOwned(ticket: Long, continuation: () -> Unit): Boolean {
        if (!owns(ticket)) return false
        continuation()
        return true
    }
}

/** Archived queries share a cache partition. Serialize writes and reject obsolete results. */
class RosterCachePublication {
    private val mutex = kotlinx.coroutines.sync.Mutex()
    private val latest = mutableMapOf<Pair<String, String>, Long>()
    @Synchronized fun reserve(key: RosterKey, revision: Long) {
        val partition = key.origin to key.profileId
        latest[partition] = maxOf(latest[partition] ?: 0L, revision)
    }
    private fun current(key: RosterKey, revision: Long): Boolean = synchronized(this) {
        latest[key.origin to key.profileId] == revision
    }
    suspend fun publish(key: RosterKey, revision: Long, ownsTicket: () -> Boolean = { true }, write: suspend () -> Unit) {
        mutex.lock()
        try { if (current(key, revision) && ownsTicket()) write() } finally { mutex.unlock() }
    }
}
