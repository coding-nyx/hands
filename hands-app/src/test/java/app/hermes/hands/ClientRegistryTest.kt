package app.hermes.hands

import android.app.Application
import android.content.Context
import app.hermes.hands.engine.ShizukuController
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements

/** Credential table: one client per calling package, and a client can end its own access. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, instrumentedPackages = ["app.hermes.hands"],
    shadows = [ClientRegistryTest.RecordingTokens::class])
class ClientRegistryTest {
    @Implements(ClientTokens::class, isInAndroidSdk = false)
    class RecordingTokens {
        @Implementation fun __constructor__(context: Context) = Unit
        @Implementation fun clients(): List<ClientTokens.Client> = live.map { ClientTokens.Client(it, "Companion") }
        @Implementation fun revoke(clientId: String) { onRevoke?.invoke(clientId); live.remove(clientId); revoked += clientId }
        @Implementation fun revokeAll(clientIds: Collection<String>) {
            if (failOldRevoke) throw IllegalStateException("could not revoke")
            clientIds.forEach { live.remove(it); revoked += it }
        }
        @Implementation fun issueFor(label: String, callerPackage: String?, replaceExisting: Boolean): ClientTokens.Issued {
            val old = live.filter { it.startsWith("old-") }.map { ClientTokens.Client(it, label) }
            val client = ClientTokens.Client("new-${live.size}", label)
            live += client.id
            onIssue?.invoke()
            return ClientTokens.Issued(client, "token-${client.id}", if (callerPackage == null) emptyList() else old)
        }
        companion object {
            val live = mutableListOf<String>()
            val revoked = mutableListOf<String>()
            var onIssue: (() -> Unit)? = null
            var onRevoke: ((String) -> Unit)? = null
            var failOldRevoke = false
            fun reset() { live.clear(); revoked.clear(); onIssue = null; onRevoke = null; failOldRevoke = false }
        }
    }

    private fun registry() = ClientRegistry(
        RuntimeEnvironment.getApplication().getSharedPreferences("registry-${System.nanoTime()}", Context.MODE_PRIVATE))

    @Test fun reapprovingTheSamePackageReplacesTheOldCredential() {
        val registry = registry()
        val first = registry.issueFor("Companion", "app.hermes.companion")
        val second = registry.issueFor("Companion", "app.hermes.companion")
        assertEquals(listOf(first.client), second.replaced)
        assertNull("the old token must stop working", registry.authenticate(first.token))
        assertEquals(second.client, registry.authenticate(second.token))
        assertEquals(1, registry.clients().size)
    }

    @Test fun differentPackagesAndUnknownCallersKeepTheirOwnCredentials() {
        val registry = registry()
        val a = registry.issueFor("Companion", "app.hermes.companion")
        val b = registry.issueFor("Other app", "com.example.other")
        val remote = registry.issueFor("Desk laptop", null)
        val remoteAgain = registry.issueFor("Desk laptop", null)
        assertTrue(b.replaced.isEmpty() && remote.replaced.isEmpty() && remoteAgain.replaced.isEmpty())
        assertEquals(4, registry.clients().size)
        assertNotNull(registry.authenticate(a.token))
    }

    @Test fun replacingStillWorksAtTheClientLimit() {
        val registry = registry()
        repeat(31) { registry.issueFor("Remote $it", null) }
        registry.issueFor("Companion", "app.hermes.companion")
        assertEquals(32, registry.clients().size)
        registry.issueFor("Companion", "app.hermes.companion") // replaces, so it fits
        assertEquals(32, registry.clients().size)
        assertThrows(IllegalStateException::class.java) { registry.issueFor("One more", null) }
    }

    @Test fun revokeRemovesEveryRowOfAClient() {
        val registry = registry()
        val issued = registry.issueFor("Companion", "app.hermes.companion")
        registry.revoke(issued.client.id)
        assertNull(registry.authenticate(issued.token))
        assertTrue(registry.clients().isEmpty())
    }

    @Test fun revokeSelfCommandRemovesOnlyTheCallersCredentialEvenDuringPrivateEntry() {
        RecordingTokens.reset()
        RecordingTokens.live += listOf("companion", "laptop")
        val ctx = RuntimeEnvironment.getApplication()
        val runtime = HandsRuntime(ctx, ShizukuController(ctx))
        val reply = runtime.command(ClientTokens.Client("companion", "Companion"),
            JSONObject().put("action", HandsRuntime.REVOKE_SELF).put("controller_id", "companion-local-ui"))
        assertTrue(reply.toString(), reply.getBoolean("ok"))
        assertTrue(reply.getJSONObject("result").getBoolean("revoked"))
        assertEquals(listOf("companion"), RecordingTokens.revoked)
        assertEquals(listOf("laptop"), RecordingTokens.live)
        // The credential is gone, so a second attempt is refused like any revoked client.
        val again = runtime.command(ClientTokens.Client("companion", "Companion"),
            JSONObject().put("action", HandsRuntime.REVOKE_SELF).put("controller_id", "companion-local-ui"))
        assertEquals("unauthorized", again.getJSONObject("error").getString("code"))
    }

    @Test fun keepingTheOldClientsUntilTheCallerConfirmsLeavesThemValid() {
        val registry = registry()
        val first = registry.issueFor("Companion", "app.hermes.companion")
        val second = registry.issueFor("Companion", "app.hermes.companion", replaceExisting = false)
        assertEquals(listOf(first.client), second.replaced)
        assertNotNull("the old token still works until it is removed", registry.authenticate(first.token))
        assertEquals(2, registry.clients().size)
        registry.revoke(second.replaced.map { it.id })
        assertNull(registry.authenticate(first.token))
        assertNotNull(registry.authenticate(second.token))
    }

    /** An approval and the credential for it, with the runtime's own checks (a worker thread, unlocked phone). */
    private fun approve(runtime: HandsRuntime): String {
        val ctx = RuntimeEnvironment.getApplication()
        org.robolectric.Shadows.shadowOf(ctx.getSystemService(android.os.PowerManager::class.java)).turnScreenOn(true)
        org.robolectric.Shadows.shadowOf(ctx.getSystemService(android.app.KeyguardManager::class.java)).setKeyguardLocked(false)
        app.hermes.companion.device.DevicePrivacy.initialize(ctx)
        app.hermes.companion.device.DevicePrivacy.releaseLocally(ctx)
        var id: String? = null
        var failure: Throwable? = null
        Thread { try { id = runtime.beginLocalAuthorization() } catch (t: Throwable) { failure = t } }.also { it.start(); it.join() }
        return id ?: throw AssertionError("begin failed", failure)
    }

    @Test fun aCancelledReapprovalLeavesTheOldCredentialAndRemovesOnlyTheNewOne() {
        RecordingTokens.reset(); RecordingTokens.live += "old-1"
        val ctx = RuntimeEnvironment.getApplication()
        val runtime = HandsRuntime(ctx, ShizukuController(ctx))
        val id = approve(runtime)
        RecordingTokens.onIssue = { runtime.endLocalAuthorization(id) } // the person backs out while the credential is being made
        val failure = runCatching { runtime.issueLocalClient("Companion", id, callerPackage = "app.hermes.companion") }.exceptionOrNull()
        assertEquals("approval_cancelled", failure?.message)
        assertEquals("the old credential survives", listOf("old-1"), RecordingTokens.live)
        assertEquals(listOf("new-1"), RecordingTokens.revoked)
    }

    @Test fun aConfirmedReapprovalReplacesTheOldCredential() {
        RecordingTokens.reset(); RecordingTokens.live += "old-1"
        val ctx = RuntimeEnvironment.getApplication()
        val runtime = HandsRuntime(ctx, ShizukuController(ctx))
        val id = approve(runtime)
        val (client, token) = runtime.issueLocalClient("Companion", id, callerPackage = "app.hermes.companion")
        assertEquals(listOf(client.id), RecordingTokens.live)
        assertEquals("token-${client.id}", token)
        assertEquals(listOf("old-1"), RecordingTokens.revoked)
    }

    @Test fun ifTheOldCredentialCannotBeRemovedTheNewOneIsWithdrawnToo() {
        RecordingTokens.reset(); RecordingTokens.live += "old-1"; RecordingTokens.failOldRevoke = true
        val ctx = RuntimeEnvironment.getApplication()
        val runtime = HandsRuntime(ctx, ShizukuController(ctx))
        val id = approve(runtime)
        assertTrue(runCatching { runtime.issueLocalClient("Companion", id, callerPackage = "app.hermes.companion") }.isFailure)
        assertEquals(listOf("old-1"), RecordingTokens.live)
    }

    @Test fun revokingAClientRemovesItsTokenBeforeStoppingWhatItHeldAndEvenIfThatFails() {
        RecordingTokens.reset(); RecordingTokens.live += listOf("c1")
        val ctx = RuntimeEnvironment.getApplication()
        val runtime = HandsRuntime(ctx, ShizukuController(ctx))
        runtime.eventEngine.execute("device.events.subscribe", "c1", JSONObject()) {}
        fun subscribed() = runtime.eventEngine.execute("device.events.list", "c1", JSONObject()) {}!!.getJSONArray("subscribed").length()
        assertEquals(1, subscribed())
        var subscribedWhenTokenWasRemoved = -1
        RecordingTokens.onRevoke = { subscribedWhenTokenWasRemoved = subscribed() }
        runtime.revokeClient("c1")
        assertEquals("the token is removed first, while the subscription still exists", 1, subscribedWhenTokenWasRemoved)
        assertEquals("then what it held is stopped", 0, subscribed())
        assertTrue(RecordingTokens.live.isEmpty())
    }

    @Test fun ifRemovingTheTokenFailsWhatTheClientHeldIsStillStopped() {
        RecordingTokens.reset(); RecordingTokens.live += "c1"
        val ctx = RuntimeEnvironment.getApplication()
        val runtime = HandsRuntime(ctx, ShizukuController(ctx))
        runtime.eventEngine.execute("device.events.subscribe", "c1", JSONObject()) {}
        RecordingTokens.onRevoke = { throw IllegalStateException("could not revoke") }
        assertTrue(runCatching { runtime.revokeClient("c1") }.isFailure)
        assertEquals(0, runtime.eventEngine.execute("device.events.list", "c1", JSONObject()) {}!!.getJSONArray("subscribed").length())
    }

    @Test fun aReapprovalEndsTheOldClientsLeaseWithItsToken() {
        RecordingTokens.reset(); RecordingTokens.live += "old-1"
        val ctx = RuntimeEnvironment.getApplication()
        val runtime = HandsRuntime(ctx, ShizukuController(ctx))
        runtime.lease.approve(); runtime.lease.acquire("old-1:controller", 600)
        assertTrue(runtime.lease.active())
        val id = approve(runtime)
        runtime.issueLocalClient("Companion", id, callerPackage = "app.hermes.companion")
        assertEquals(listOf("old-1"), RecordingTokens.revoked)
        assertFalse("the old client's lease must not outlive its token", runtime.lease.active())
    }

    @Test fun revokingAClientEndsItsLeaseButNotAnotherClientsLease() {
        RecordingTokens.reset(); RecordingTokens.live += listOf("c1", "c2")
        val ctx = RuntimeEnvironment.getApplication()
        val runtime = HandsRuntime(ctx, ShizukuController(ctx))
        runtime.lease.approve(); runtime.lease.acquire("c2:controller", 600)
        runtime.revokeClient("c1")
        assertTrue("c2 keeps its lease", runtime.lease.active())
        runtime.revokeClient("c2")
        assertFalse(runtime.lease.active())
    }

    @Test fun aFailureWhileForgettingAnOldClientWithdrawsTheNewCredentialSoNoSlotLeaks() {
        RecordingTokens.reset(); RecordingTokens.live += "old-1"
        val ctx = RuntimeEnvironment.getApplication()
        val runtime = HandsRuntime(ctx, ShizukuController(ctx))
        runtime.forgetClientImpl = { throw IllegalStateException("could not stop what the old client held") }
        val id = approve(runtime)
        val failure = runCatching { runtime.issueLocalClient("Companion", id, callerPackage = "app.hermes.companion") }.exceptionOrNull()
        assertEquals("could not stop what the old client held", failure?.message)
        assertTrue("the new token must not survive a call that returned no token", RecordingTokens.live.none { it.startsWith("new-") })
        assertTrue("new-1" in RecordingTokens.revoked)
    }

    @Test fun ifStoppingControlFailsTheEmergencyStopEndsTheLeaseTheAgentScreenAndThePrivilegedSession() {
        RecordingTokens.reset(); RecordingTokens.live += "c1"
        val ctx = RuntimeEnvironment.getApplication()
        val runtime = HandsRuntime(ctx, ShizukuController(ctx))
        var screenClosed = 0
        runtime.screenHost = object : AgentScreenHost {
            override fun start(width: Int, height: Int, density: Int) = 5
            override fun closeScreen() { screenClosed++ }
        }
        runtime.screenOpened(5)
        runtime.lease.approve(); runtime.lease.acquire("c1:controller", 600)
        runtime.stopControlForRemovedClient = { throw IllegalStateException("disarm failed") }
        runtime.revokeClient("c1")
        assertFalse("the lease is gone", runtime.lease.active())
        assertEquals("the agent screen was closed", 1, screenClosed)
        assertEquals(-1, runtime.state.value.displayId)
        assertFalse(runtime.state.value.armed)
        assertTrue(RecordingTokens.live.isEmpty())
    }
}
