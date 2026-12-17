package app.hermes.companion.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ConnectErrorsTest {
    @Test fun internalSentinelsBecomeInstructionsWithoutDetail() {
        assertEquals(ConnectError("Enter your Hermes address first.", null), ConnectErrors.describe("origin required"))
        assertNull(ConnectErrors.describe("username and password required").detail)
    }

    @Test fun networkFailuresSayWhatToCheckAndKeepTheRawText() {
        val dns = ConnectErrors.describe("Unable to resolve host \"hermes.local\": No address associated with hostname")
        assertEquals("Couldn't find that address. Check it for typos and make sure this phone can reach your Hermes.", dns.summary)
        assertEquals("Unable to resolve host \"hermes.local\": No address associated with hostname", dns.detail)
        assertEquals("Hermes didn't answer in time. Check that it's running and that this phone can reach it.",
            ConnectErrors.describe("SocketTimeoutException: timeout").summary)
        assertEquals("Couldn't reach Hermes at that address. Check that it's running and the address is right.",
            ConnectErrors.describe("Failed to connect to /10.0.0.2:9119").summary)
    }

    @Test fun httpStatusesMapToPlainWords() {
        assertEquals("Hermes didn't accept that username or password.", ConnectErrors.describe("401 · unauthorized").summary)
        assertEquals("That address doesn't look like a Hermes dashboard.", ConnectErrors.describe("404 · not found").summary)
        assertEquals("Hermes had a problem on its side. Try again in a moment.", ConnectErrors.describe("502 · bad gateway").summary)
        assertEquals("Couldn't connect to Hermes. Check the address and try again.", ConnectErrors.describe("IllegalStateException").summary)
    }
}
