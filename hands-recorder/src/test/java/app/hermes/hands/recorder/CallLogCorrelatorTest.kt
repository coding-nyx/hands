package app.hermes.hands.recorder

import java.text.SimpleDateFormat
import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class CallLogCorrelatorTest {
    @Test fun parsesSamsungCallRecordingFilenameAndCorrelatesWithCallLog() {
        val parsed = CallLogCorrelator.parseFilename("Call recording +918045688950_261121_195311")
        assertEquals("+918045688950", parsed.label)
        assertNotNull(parsed.startedAtMs)

        val callStart = SimpleDateFormat("yyMMddHHmmss", Locale.US).parse("261121195310")!!.time
        val candidates = listOf(
            CallLogCandidate(
                id = 101L,
                number = "+919999999999",
                name = "Other",
                type = "outgoing",
                dateMs = callStart - 600_000L,
                durationSec = 30L,
            ),
            CallLogCandidate(
                id = 202L,
                number = "08045688950",
                name = "Support Desk",
                type = "incoming",
                dateMs = callStart,
                durationSec = 180L,
            ),
        )
        val match = CallLogCorrelator.correlate(
            parsed = parsed,
            fileModifiedMs = callStart + 181_000L,
            audioDurationMs = 179_000L,
            calls = candidates,
        )
        assertEquals(202L, match.candidate?.id)
        assertEquals("exact", match.confidence)
    }

    @Test fun returnsUnlinkedWhenNoCandidateInTimeWindow() {
        val parsed = CallLogCorrelator.parseFilename("Call recording Zomato Order Support_261121_203327")
        val match = CallLogCorrelator.correlate(
            parsed = parsed,
            fileModifiedMs = 10_000_000L,
            audioDurationMs = 30_000L,
            calls = listOf(
                CallLogCandidate(1L, "123456", "Zomato", "incoming", 1_000_000L, 30L),
            ),
        )
        assertNull(match.candidate)
        assertEquals("unlinked", match.confidence)
    }
}
