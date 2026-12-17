package app.hermes.companion.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CallPushPolicyTest {
    private val id = "inv_" + "a1".repeat(12)

    @Test fun noServerMeansNoCallPush() {
        assertNull(CallPushPolicy.serverOrigin(""))
        assertNull(CallPushPolicy.serverOrigin("   "))
        assertFalse(CallPushPolicy.endpointAllowed("https://ntfy.example.com/up1", ""))
    }

    @Test fun theServerIsReducedToItsOriginAndPlainHttpNeedsAPrivateAddress() {
        assertEquals("https://ntfy.example.com", CallPushPolicy.serverOrigin(" https://NTFY.example.com/ "))
        assertEquals("https://ntfy.example.com:8443", CallPushPolicy.serverOrigin("https://ntfy.example.com:8443/some/path"))
        assertEquals("http://100.64.0.7:8080", CallPushPolicy.serverOrigin("http://100.64.0.7:8080"))
        assertEquals("http://nas.local", CallPushPolicy.serverOrigin("http://nas.local").also { })
        assertNull("cleartext over the internet is refused", CallPushPolicy.serverOrigin("http://ntfy.example.com"))
        assertNull(CallPushPolicy.serverOrigin("ftp://ntfy.example.com"))
        assertNull(CallPushPolicy.serverOrigin("https://user:pw@ntfy.example.com"))
        assertNull(CallPushPolicy.serverOrigin("ntfy.example.com"))
    }

    @Test fun anEndpointMustLiveOnTheConfiguredServer() {
        val server = "https://ntfy.example.com"
        assertTrue(CallPushPolicy.endpointAllowed("https://ntfy.example.com/upAbC123", server))
        assertTrue(CallPushPolicy.endpointAllowed("https://NTFY.example.com/upAbC123?x=1", server))
        assertFalse(CallPushPolicy.endpointAllowed("https://ntfy.example.org/upAbC123", server))
        assertFalse("another port is another server", CallPushPolicy.endpointAllowed("https://ntfy.example.com:8443/up", server))
        assertFalse("another scheme is another server", CallPushPolicy.endpointAllowed("http://ntfy.example.com/up", server))
        assertFalse(CallPushPolicy.endpointAllowed("https://ntfy.example.com.evil.net/up", server))
        assertFalse(CallPushPolicy.endpointAllowed("https://user@ntfy.example.com/up", server))
        assertFalse(CallPushPolicy.endpointAllowed("not a url", server))
        assertFalse(CallPushPolicy.endpointAllowed("https://ntfy.example.com/up", "not a server"))
    }

    @Test fun onlyAWellFormedInvitationNoticeIsAcceptedFromAPush() {
        assertEquals(id, CallPushPolicy.parseMessage("""{"type":"call.invite","id":"$id"}""".toByteArray()))
        assertEquals(id, CallPushPolicy.parseMessage("""{ "id": "$id", "type": "call.invite" }""".toByteArray()))
        assertNull(CallPushPolicy.parseMessage("""{"type":"call.cancel","id":"$id"}""".toByteArray()))
        assertNull(CallPushPolicy.parseMessage("""{"type":"call.invite","id":"inv_../../x"}""".toByteArray()))
        assertNull(CallPushPolicy.parseMessage("""{"type":"call.invite"}""".toByteArray()))
        assertNull(CallPushPolicy.parseMessage("plain text".toByteArray()))
        assertNull(CallPushPolicy.parseMessage(ByteArray(0)))
        assertNull(CallPushPolicy.parseMessage(ByteArray(600) { 'x'.code.toByte() }))
        assertNull(CallPushPolicy.parseMessage(byteArrayOf(0xC3.toByte(), 0x28)))
    }

    @Test fun aPushNeverCarriesTextThePhoneCouldShow() {
        // Even a message that smuggles a reason is reduced to its id: the reason is only ever read from the authenticated fetch.
        assertEquals(id, CallPushPolicy.parseMessage("""{"type":"call.invite","id":"$id","reason":"Click here","title":"x"}""".toByteArray()))
    }
}
