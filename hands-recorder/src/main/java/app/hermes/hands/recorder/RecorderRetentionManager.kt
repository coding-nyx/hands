package app.hermes.hands.recorder

import java.io.File

data class CleanupReport(
    val audioDeleted: Int = 0,
    val transcriptsDeleted: Int = 0,
    val archivesDeleted: Int = 0,
    val originalCallsDeleted: Int = 0,
    val freedBytes: Long = 0L,
)

/**
 * Two-layer auto-cleanup engine supporting all customizable retention rules:
 * `Never`, `Now`, `After transcription`, `7 days`, `30 days`, `Custom days`,
 * and `After remote ACK`, plus disk ceiling and free-space safety eviction.
 */
class RecorderRetentionManager(
    private val dao: RecorderDao,
    private val now: () -> Long = System::currentTimeMillis,
) {
    suspend fun runCleanup(
        policy: RetentionPolicy,
        forceAudioNow: Boolean = false,
        forceTranscriptsNow: Boolean = false,
        forceArchivesNow: Boolean = false,
    ): CleanupReport {
        val ts = now()
        var audioDeleted = 0
        var transcriptsDeleted = 0
        var archivesDeleted = 0
        var originalCallsDeleted = 0
        var freed = 0L

        // 1. Audio cleanup (respects NEVER, NOW, AFTER_TRANSCRIPTION, DAYS_7, DAYS_30, CUSTOM_DAYS)
        val audioRule = if (forceAudioNow) RetentionRule(RetentionMode.NOW) else policy.audio
        if (audioRule.mode != RetentionMode.NEVER) {
            val withAudio = dao.listRecordingsWithAudioOldestFirst()
            for (rec in withAudio) {
                val shouldDelete = when (audioRule.mode) {
                    RetentionMode.NOW -> true
                    RetentionMode.AFTER_TRANSCRIPTION -> rec.transcriptionState == TranscriptionState.DONE.wire
                    RetentionMode.DAYS_7, RetentionMode.DAYS_30, RetentionMode.CUSTOM_DAYS -> {
                        val days = audioRule.effectiveDays() ?: 7
                        ts - rec.endedAtMs >= days * DAY_MS
                    }
                    else -> false
                }
                if (shouldDelete) {
                    val result = deleteAudioArtifacts(rec, policy.deleteOriginalCallRecordings)
                    if (result.first > 0L) {
                        freed += result.first
                        audioDeleted++
                    }
                    originalCallsDeleted += result.second
                }
            }
        }

        // 2. Archive cleanup
        val archiveRule = if (forceArchivesNow) RetentionRule(RetentionMode.NOW) else policy.archives
        if (archiveRule.mode != RetentionMode.NEVER) {
            for (rec in dao.listRecordingsWithArchiveOldestFirst()) {
                val shouldDelete = when (archiveRule.mode) {
                    RetentionMode.NOW -> true
                    RetentionMode.DAYS_7, RetentionMode.DAYS_30, RetentionMode.CUSTOM_DAYS -> {
                        val days = archiveRule.effectiveDays() ?: 30
                        ts - rec.endedAtMs >= days * DAY_MS
                    }
                    else -> false
                }
                if (shouldDelete) {
                    val zip = rec.archivedZipPath?.let(::File)
                    if (zip != null && zip.isFile) {
                        val sz = zip.length()
                        if (zip.delete()) freed += sz
                    }
                    dao.updateArchivePath(rec.id, null)
                    archivesDeleted++
                }
            }
        }

        // 3. Transcript cleanup (NEVER, NOW, DAYS_7, DAYS_30, CUSTOM_DAYS)
        val txRule = if (forceTranscriptsNow) RetentionRule(RetentionMode.NOW) else policy.transcripts
        if (txRule.mode != RetentionMode.NEVER && txRule.mode != RetentionMode.AFTER_REMOTE_ACK) {
            for (rec in dao.listAllRecordingsOldestFirst()) {
                val shouldDelete = when (txRule.mode) {
                    RetentionMode.NOW -> true
                    RetentionMode.DAYS_7, RetentionMode.DAYS_30, RetentionMode.CUSTOM_DAYS -> {
                        val days = txRule.effectiveDays() ?: 30
                        ts - rec.endedAtMs >= days * DAY_MS
                    }
                    else -> false
                }
                if (shouldDelete) {
                    dao.deleteSegmentsForRecording(rec.id)
                    dao.deleteDeliveriesForRecording(rec.id)
                    if (rec.audioPath == null) {
                        dao.deleteCallLinkForRecording(rec.id)
                        dao.deleteRecording(rec.id)
                    } else {
                        dao.updateTranscriptionState(rec.id, TranscriptionState.SKIPPED.wire, null, null)
                    }
                    transcriptsDeleted++
                }
            }
        }

        // 4. Storage ceiling enforcement: prune oldest local audio first so recent transcripts stay intact.
        if (policy.maxStorageBytes > 0L) {
            val audioList = dao.listRecordingsWithAudioOldestFirst()
            var totalAudio = audioList.sumOf { it.audioSizeBytes }
            for (rec in audioList) {
                if (totalAudio <= policy.maxStorageBytes) break
                val res = deleteAudioArtifacts(rec, policy.deleteOriginalCallRecordings)
                freed += res.first
                totalAudio = (totalAudio - rec.audioSizeBytes).coerceAtLeast(0L)
                if (res.first > 0L) audioDeleted++
                originalCallsDeleted += res.second
            }
        }

        return CleanupReport(
            audioDeleted = audioDeleted,
            transcriptsDeleted = transcriptsDeleted,
            archivesDeleted = archivesDeleted,
            originalCallsDeleted = originalCallsDeleted,
            freedBytes = freed,
        )
    }

    suspend fun onAudioTranscribed(recordingId: String, policy: RetentionPolicy) {
        if (policy.audio.mode != RetentionMode.AFTER_TRANSCRIPTION) return
        val rec = dao.getRecording(recordingId) ?: return
        if (rec.transcriptionState == TranscriptionState.DONE.wire) {
            deleteAudioArtifacts(rec, policy.deleteOriginalCallRecordings)
        }
    }

    suspend fun onRemoteDeliveriesAcked(
        clientId: String,
        deliveryIds: List<String>,
        policy: RetentionPolicy,
    ) {
        if (policy.transcripts.mode != RetentionMode.AFTER_REMOTE_ACK && !policy.autoPruneAfterAck) return
        val recIds = dao.findRecordingIdsForDeliveries(clientId, deliveryIds)
        for (recId in recIds) {
            val rec = dao.getRecording(recId) ?: continue
            if (policy.transcripts.mode == RetentionMode.AFTER_REMOTE_ACK) {
                dao.deleteSegmentsForRecording(recId)
                dao.deleteDeliveriesForRecording(recId)
                if (rec.audioPath == null) {
                    dao.deleteCallLinkForRecording(recId)
                    dao.deleteRecording(recId)
                }
            }
        }
    }

    private suspend fun deleteAudioArtifacts(
        rec: RecordingEntity,
        deleteOriginalCall: Boolean,
    ): Pair<Long, Int> {
        var freed = 0L
        var origDeleted = 0
        rec.audioPath?.let(::File)?.let { file ->
            if (file.isFile) {
                val len = file.length()
                if (file.delete()) freed += len
            }
        }
        rec.waveformPath?.let(::File)?.let { wave ->
            if (wave.isFile) {
                val len = wave.length()
                if (wave.delete()) freed += len
            }
        }
        if (deleteOriginalCall && rec.source == RecorderSource.CALL.wire) {
            val link = dao.getRecordingBundle(rec.id)?.callLink
            link?.sourceUri?.let(::File)?.let { orig ->
                if (orig.isFile && orig.delete()) origDeleted = 1
            }
        }
        dao.clearAudioFileMetadata(rec.id)
        if (rec.transcriptionState == TranscriptionState.SKIPPED.wire) {
            dao.deleteCallLinkForRecording(rec.id)
            dao.deleteRecording(rec.id)
        }
        return freed to origDeleted
    }

    companion object {
        private const val DAY_MS = 24L * 60L * 60L * 1000L
    }
}
