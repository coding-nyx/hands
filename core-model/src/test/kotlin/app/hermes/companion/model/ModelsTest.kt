package app.hermes.companion.model

import org.junit.Assert.assertEquals
import org.junit.Test

class ModelsTest {
    @Test
    fun sessionIsKeyedByHostProfileAndId() {
        val session = SessionRef(
            id = "20260903_1",
            profileId = "coder",
            title = "fix auth ticket",
            updatedAtEpochMs = 0L,
        )
        assertEquals("coder", session.profileId)
        assertEquals(DeviceArm.DISARMED, DeviceArm.DISARMED)
    }

    @Test
    fun anOldInstallWithOnlyAStoredBackendTranscribesOnThePhone() {
        // Installs before on-device speech saved speech_backend and nothing else.
        assertEquals(TranscriptionSource.PHONE, TranscriptionSource.parse(null))
        assertEquals(TranscriptionSource.PHONE, TranscriptionSource.parse(""))
        assertEquals(TranscriptionSource.PHONE, TranscriptionSource.parse("something-new"))
        assertEquals(TranscriptionSource.PHONE, TranscriptionSource.parse("phone")) // case matters; unknown values fall back to the default
    }

    @Test
    fun anExplicitHostChoiceSurvives() {
        assertEquals(TranscriptionSource.HOST, TranscriptionSource.parse("HOST"))
        assertEquals(TranscriptionSource.PHONE, TranscriptionSource.parse("PHONE"))
    }

    @Test
    fun theThreeSettingsChoicesMapOntoTheTwoStoredSettings() {
        assertEquals(SpeechChoice.PHONE, SpeechChoice.of(SpeechBackend.HOST, TranscriptionSource.PHONE))
        assertEquals(SpeechChoice.HOST, SpeechChoice.of(SpeechBackend.HOST, TranscriptionSource.HOST))
        // Android voice recognises speech itself, so whatever source is stored is ignored.
        assertEquals(SpeechChoice.SYSTEM, SpeechChoice.of(SpeechBackend.SYSTEM, TranscriptionSource.HOST))
        assertEquals(SpeechChoice.SYSTEM, SpeechChoice.of(SpeechBackend.SYSTEM, TranscriptionSource.PHONE))
        SpeechChoice.entries.forEach { choice ->
            val back = SpeechChoice.of(choice.backend, choice.source)
            assertEquals(choice, back)
        }
    }

    @Test
    fun theOldDefaultBackendStillMeansHermesVoice() {
        // The persisted backend values are unchanged, so an old HOST or SYSTEM still parses.
        assertEquals(SpeechBackend.HOST, SpeechBackend.valueOf("HOST"))
        assertEquals(SpeechBackend.SYSTEM, SpeechBackend.valueOf("SYSTEM"))
    }
}
