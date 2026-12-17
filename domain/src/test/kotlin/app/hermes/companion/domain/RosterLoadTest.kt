package app.hermes.companion.domain

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class RosterLoadTest {
    private val a = RosterKey("host", "a", false)
    private val b = a.copy(profileId = "b")

    @Test fun concurrentCallersShareOneFetch() = runBlocking<Unit> {
        val coalescer = RosterCoalescer<String>(this)
        val gate = CompletableDeferred<String>()
        var calls = 0
        val first = coalescer.request(a) { calls++; gate.await() }
        val second = coalescer.request(a) { calls++; "duplicate" }
        assertSame(first.result, second.result)
        gate.complete("rows")
        assertEquals("rows", first.result.await().getOrThrow())
        assertEquals("rows", second.result.await().getOrThrow())
        assertEquals(1, calls)
    }

    @Test fun lateConnectCannotOverwriteNewProfile() = runBlocking<Unit> {
        val coalescer = RosterCoalescer<String>(this)
        val gate = CompletableDeferred<String>()
        val connect = coalescer.request(a) { gate.await() }
        val switch = coalescer.request(b) { "b rows" }
        var load = LoadState(b, switch.revision, LoadPhase.LOADING, true)
        var rows = switch.result.await().getOrThrow()
        load = load.copy(phase = LoadPhase.FRESH)
        gate.complete("late a rows")
        val late = connect.result.await().getOrThrow()
        if (load.accepts(a, connect.revision, "host", "b")) rows = late
        assertEquals("b rows", rows)
        assertFalse(load.accepts(a, connect.revision, "host", "b"))
    }

    @Test fun newerIntentWinsEvenWhenReturningToSharedFetch() = runBlocking<Unit> {
        val coalescer = RosterCoalescer<String>(this)
        val gate = CompletableDeferred<String>()
        val first = coalescer.request(a) { gate.await() }
        val archived = coalescer.request(a.copy(archived = true)) { "archived" }
        val latest = coalescer.request(a) { "duplicate" }
        assertSame(first.result, latest.result)
        assertTrue(latest.revision > archived.revision)
        val state = LoadState(a, latest.revision, LoadPhase.LOADING)
        assertFalse(state.accepts(a, first.revision, "host", "a"))
        assertFalse(state.accepts(a, latest.revision, "other-host", "a"))
        assertTrue(state.accepts(a, latest.revision, "host", "a"))
        gate.complete("rows")
        latest.result.await()
        archived.result.await()
    }

    @Test fun failureIsStaleAndRetryStartsNewFetch() = runBlocking<Unit> {
        val coalescer = RosterCoalescer<String>(this)
        val failed = coalescer.request(a) { error("offline") }
        assertTrue(failed.result.await().isFailure)
        val retry = coalescer.request(a) { "fresh" }
        assertNotSame(failed.result, retry.result)
        assertEquals("fresh", retry.result.await().getOrThrow())
        assertTrue(LoadState(a, failed.revision, LoadPhase.FAILED).stale)
        assertFalse(LoadState(a, retry.revision, LoadPhase.FRESH).stale)
    }
    @Test fun reversedCacheReadsAndDisconnectRejectObsoleteSelection() {
        val selection = SelectionRevision()
        val b = selection.advance()
        val c = selection.advance()
        assertTrue(selection.owns(c))
        assertFalse(selection.owns(b)) // B cache read completes after C.
        selection.advance() // Disconnect.
        assertFalse(selection.owns(c))
    }

    @Test fun connectHelloAndCacheSuspensionsCannotReclaimSelection() {
        val selection = SelectionRevision()
        val connect = selection.advance()
        selection.advance() // Switch during wsHello.
        assertFalse(selection.owns(connect))
        val reconnect = selection.advance()
        selection.advance() // Switch during cached roster read.
        assertFalse(selection.owns(reconnect))
    }

    @Test fun olderArchivedQueryCannotOverwriteOfflineCache() = runBlocking<Unit> {
        val publication = RosterCachePublication()
        val inclusive = a.copy(archived = true)
        var cache = "old"
        publication.reserve(a, 1)
        publication.reserve(inclusive, 2)
        publication.publish(inclusive, 2) { cache = "all rows" }
        publication.publish(a, 1) { cache = "non-archived only" }
        assertEquals("all rows", cache) // Subsequent offline read sees latest query.
    }

    @Test fun cacheWritesSerializeWhenNewIntentArrivesDuringWrite() = runBlocking<Unit> {
        val publication = RosterCachePublication()
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        var cache = "old"
        publication.reserve(a, 1)
        val oldWrite = launch {
            publication.publish(a, 1) { entered.complete(Unit); release.await(); cache = "old query" }
        }
        entered.await()
        publication.reserve(a.copy(archived = true), 2)
        val newWrite = launch {
            publication.publish(a.copy(archived = true), 2) { cache = "inclusive query" }
        }
        release.complete(Unit)
        oldWrite.join()
        newWrite.join()
        assertEquals("inclusive query", cache)
    }

    @Test fun inFlightAAfterABAHasNoNavigationOrCacheOwnership() = runBlocking<Unit> {
        val selection = SelectionRevision()
        val ticket = selection.advance()
        val gate = CompletableDeferred<String>()
        val coalescer = RosterCoalescer<String>(this)
        val request = coalescer.request(a) { gate.await() }
        selection.advance() // B.
        selection.advance() // A again.
        var navigation = "new A draft"
        var cache = "new A cache"
        gate.complete("old A response")
        request.result.await().getOrThrow()
        selection.runIfOwned(ticket) { navigation = "reset" }
        val publication = RosterCachePublication()
        publication.reserve(a, request.revision)
        publication.publish(a, request.revision, { selection.owns(ticket) }) { cache = "old A response" }
        assertEquals("new A draft", navigation)
        assertEquals("new A cache", cache)
    }

}
