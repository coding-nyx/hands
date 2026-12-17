package app.hermes.hands.recorder

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import java.io.File
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
class RecorderRetentionAndSharingTest {
    private lateinit var ctx: Context
    private lateinit var db: RecorderDatabase
    private lateinit var dao: RecorderDao
    private lateinit var tempDir: File

    @Before fun setUp() {
        ctx = ApplicationProvider.getApplicationContext()
        ctx.getSharedPreferences("hands.recorder.sharing", Context.MODE_PRIVATE).edit().clear().commit()
        db = RecorderDatabase.inMemory(ctx)
        dao = db.dao()
        tempDir = File(ctx.cacheDir, "recorder-test-${UUID.randomUUID()}").apply { mkdirs() }
    }

    @After fun tearDown() {
        db.close()
        tempDir.deleteRecursively()
    }

    @Test fun audioRetentionSupportsAfterTranscriptionAndCustomDaysAndPreservesCallSource() = runBlocking {
        var clock = 100L * 86_400_000L
        val mgr = RecorderRetentionManager(dao) { clock }
        val origCall = File(tempDir, "orig-call.m4a").apply { writeBytes(ByteArray(256)) }
        val stagedCall = File(tempDir, "staged-call.m4a").apply { writeBytes(ByteArray(512)) }
        val oldAmbient = File(tempDir, "old-ambient.m4a").apply { writeBytes(ByteArray(512)) }

        dao.upsertRecording(
            RecordingEntity(
                id = "call-1",
                dayKey = "2026-11-26",
                source = RecorderSource.CALL.wire,
                startedAtMs = clock - 1_000L,
                endedAtMs = clock,
                durationMs = 1_000L,
                audioPath = stagedCall.absolutePath,
                audioSha256 = "sha-call",
                audioSizeBytes = stagedCall.length(),
                transcriptionState = TranscriptionState.DONE.wire,
                createdAtMs = clock,
            ),
        )
        dao.upsertCallLink(
            CallLinkEntity("call-1", 10L, "incoming", "999", "Alice", "exact", origCall.absolutePath, "sha-call"),
        )
        dao.upsertRecording(
            RecordingEntity(
                id = "amb-old",
                dayKey = "2026-11-10",
                source = RecorderSource.AMBIENT.wire,
                startedAtMs = clock - 12L * 86_400_000L,
                endedAtMs = clock - 12L * 86_400_000L,
                durationMs = 5_000L,
                audioPath = oldAmbient.absolutePath,
                audioSha256 = "sha-old",
                audioSizeBytes = oldAmbient.length(),
                transcriptionState = TranscriptionState.PENDING.wire,
                createdAtMs = clock - 12L * 86_400_000L,
            ),
        )

        mgr.onAudioTranscribed(
            "call-1",
            RetentionPolicy(audio = RetentionRule(RetentionMode.AFTER_TRANSCRIPTION), deleteOriginalCallRecordings = false),
        )
        assertFalse(stagedCall.exists())
        assertTrue("Original OEM call file must stay intact by default", origCall.exists())

        val report = mgr.runCleanup(
            RetentionPolicy(
                audio = RetentionRule(RetentionMode.CUSTOM_DAYS, customDays = 10),
                transcripts = RetentionRule(RetentionMode.NEVER),
            ),
        )
        assertEquals(1, report.audioDeleted)
        assertFalse(oldAmbient.exists())
        assertEquals(TranscriptionState.DONE.wire, dao.getRecording("call-1")?.transcriptionState)
    }

    @Test fun singlePinnedClientSharingDeliversAckedTranscriptsAndRespectsPrivacyPause() = runBlocking {
        var isPaused = false
        val nowMs = 2_000_000_000L
        val mgr = RecorderRetentionManager(dao) { nowMs }
        val policy = RetentionPolicy(transcripts = RetentionRule(RetentionMode.AFTER_REMOTE_ACK), autoPruneAfterAck = true)
        val sharing = HandsRecorderSharing(ctx, dao, mgr, { policy }, { isPaused }, { nowMs })

        dao.upsertRecording(
            RecordingEntity(
                id = "rec-1",
                dayKey = "2026-11-26",
                source = RecorderSource.AMBIENT.wire,
                startedAtMs = nowMs - 60_000L,
                endedAtMs = nowMs - 10_000L,
                durationMs = 50_000L,
                audioPath = null,
                audioSha256 = null,
                audioSizeBytes = 0L,
                transcriptionState = TranscriptionState.DONE.wire,
                createdAtMs = nowMs - 10_000L,
            ),
        )
        dao.replaceTranscriptsAndMarkDone(
            "rec-1",
            listOf(
                TranscriptSegmentEntity(
                    segmentId = "seg-1",
                    recordingId = "rec-1",
                    seq = 0,
                    startOffsetMs = 0L,
                    endOffsetMs = 5_000L,
                    speakerLabel = "You",
                    text = "Hello team",
                    translatedText = null,
                    language = "en",
                    modelId = AsrModelPack.PARAKEET_V3.id,
                    createdAtMs = nowMs - 10_000L,
                ),
            ),
            nowMs - 10_000L,
        )

        // Disabled by default
        assertFalse(sharing.isPassiveAllowed("client-a", "device.recorder.transcripts.list"))

        // Pin single client-a
        sharing.configureLocal(
            enabled = true,
            clientId = "client-a",
            detail = SharingDetailLevel.FULL_TRANSCRIPT,
            includeCallTranscripts = true,
            allowAudioPull = false,
            retentionHours = 24,
        )
        assertTrue(sharing.isPassiveAllowed("client-a", "device.recorder.transcripts.list"))
        assertFalse(sharing.isPassiveAllowed("client-b", "device.recorder.transcripts.list"))

        val listReply = sharing.executePassive(
            "client-a",
            "device.recorder.transcripts.list",
            JSONObject().put("after_cursor", 0).put("limit", 10),
            RecorderRuntimeStatus(activeModelReady = true),
        ) {}
        assertTrue(listReply.getBoolean("ok"))
        val events = listReply.getJSONObject("result").getJSONArray("events")
        assertEquals(1, events.length())
        val deliveryId = events.getJSONObject(0).getString("delivery_id")
        assertEquals("You: Hello team", events.getJSONObject(0).getJSONObject("transcript").getString("text"))

        // Privacy pause blocks passive reads immediately
        isPaused = true
        assertFalse(sharing.isPassiveAllowed("client-a", "device.recorder.transcripts.list"))
        isPaused = false

        // ACK triggers AFTER_REMOTE_ACK auto-cleanup when enabled
        val ackReply = sharing.executePassive(
            "client-a",
            "device.recorder.transcripts.ack",
            JSONObject().put("delivery_ids", JSONArray().put(deliveryId)),
            RecorderRuntimeStatus(),
        ) {}
        assertEquals(1, ackReply.getJSONObject("result").getInt("acknowledged"))
        assertEquals(null, dao.getRecording("rec-1"))
    }
}
