package app.hermes.hands.recorder

import androidx.test.core.app.ApplicationProvider
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
class RecorderDatabaseTest {
    private lateinit var db: RecorderDatabase
    private lateinit var dao: RecorderDao

    @Before fun setUp() {
        db = RecorderDatabase.inMemory(ApplicationProvider.getApplicationContext())
        dao = db.dao()
    }

    @After fun tearDown() {
        db.close()
    }

    @Test fun ftsSearchMatchesOriginalAndTranslatedText() = runBlocking {
        val recId = UUID.randomUUID().toString()
        dao.upsertRecording(
            RecordingEntity(
                id = recId,
                dayKey = "2026-11-26",
                source = RecorderSource.CALL.wire,
                startedAtMs = 1_000_000L,
                endedAtMs = 1_060_000L,
                durationMs = 60_000L,
                audioPath = null,
                audioSha256 = "abc",
                audioSizeBytes = 0L,
                transcriptionState = TranscriptionState.DONE.wire,
                createdAtMs = 1_060_000L,
            ),
        )
        dao.upsertCallLink(
            CallLinkEntity(
                recordingId = recId,
                callLogId = 42L,
                callType = "incoming",
                phoneNumber = "+919003967713",
                contactName = "Akshitha",
                matchedConfidence = "exact",
                sourceUri = "/sdcard/Recordings/Call/sample.m4a",
                sourceSha256 = "abc",
            ),
        )
        dao.replaceTranscriptsAndMarkDone(
            recId,
            listOf(
                TranscriptSegmentEntity(
                    segmentId = UUID.randomUUID().toString(),
                    recordingId = recId,
                    seq = 0,
                    startOffsetMs = 0L,
                    endOffsetMs = 4_000L,
                    speakerLabel = "You",
                    text = "Kal subah deployment check karna hai",
                    translatedText = "Tomorrow morning we need to check the deployment",
                    language = "hi",
                    modelId = AsrModelPack.WHISPER_SMALL.id,
                    createdAtMs = 1_060_000L,
                ),
            ),
            finishedAtMs = 1_061_000L,
        )

        val byOriginal = dao.searchFts("deployment*", sinceMs = null, source = null, limit = 10)
        assertEquals(1, byOriginal.size)
        assertEquals("Akshitha", byOriginal.first().contactName)

        val byHindi = dao.searchFts("subah*", sinceMs = null, source = "call", limit = 10)
        assertEquals(1, byHindi.size)
        assertEquals("hi", byHindi.first().segment.language)

        val filteredOut = dao.searchFts("deployment*", sinceMs = null, source = "ambient", limit = 10)
        assertTrue(filteredOut.isEmpty())
    }

    @Test fun tamilWhisperTurboAndSanitizerWorkAsExpected() {
        assertTrue(AsrModelPack.WHISPER_TURBO.supportsTamil)
        assertTrue(AsrModelPack.WHISPER_SMALL.supportsTamil)
        assertTrue(!AsrModelPack.PARAKEET_V3.supportsTamil)
        assertTrue(RECORDER_LANGUAGE_OPTIONS.any { it.code == "ta" && it.label == "Tamil" })

        assertEquals("", SherpaOnnxSpeechEngine.sanitizeTranscriptOutput("ʕʕʔʔʔʔʔʔʔʔʔ"))
        assertEquals("", SherpaOnnxSpeechEngine.sanitizeTranscriptOutput("ʕʕʕʕʕʕ"))
        assertEquals("", SherpaOnnxSpeechEngine.sanitizeTranscriptOutput("..."))
        assertEquals("", SherpaOnnxSpeechEngine.sanitizeTranscriptOutput("aaaaaaa"))
        assertEquals("வணக்கம் எப்படி இருக்கீங்க", SherpaOnnxSpeechEngine.sanitizeTranscriptOutput("  வணக்கம் எப்படி இருக்கீங்க  "))
        assertEquals("Meeting started.", SherpaOnnxSpeechEngine.sanitizeTranscriptOutput("Meeting started."))
    }
}
