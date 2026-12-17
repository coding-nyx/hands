package app.hermes.hands.recorder

import android.content.Context
import androidx.room.ColumnInfo
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Embedded
import androidx.room.Entity
import androidx.room.Fts4
import androidx.room.Index
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Relation
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.Transaction
import kotlinx.coroutines.flow.Flow

@Entity(
    tableName = "recording_segments",
    indices = [
        Index(value = ["day_key"]),
        Index(value = ["started_at_ms"]),
        Index(value = ["transcription_state"]),
        Index(value = ["audio_sha256"]),
    ],
)
data class RecordingEntity(
    @PrimaryKey val id: String,
    @ColumnInfo(name = "day_key") val dayKey: String,
    @ColumnInfo(name = "source") val source: String,
    @ColumnInfo(name = "started_at_ms") val startedAtMs: Long,
    @ColumnInfo(name = "ended_at_ms") val endedAtMs: Long,
    @ColumnInfo(name = "duration_ms") val durationMs: Long,
    @ColumnInfo(name = "audio_path") val audioPath: String?,
    @ColumnInfo(name = "audio_sha256") val audioSha256: String?,
    @ColumnInfo(name = "audio_size_bytes") val audioSizeBytes: Long,
    @ColumnInfo(name = "audio_encrypted") val audioEncrypted: Boolean = false,
    @ColumnInfo(name = "waveform_path") val waveformPath: String? = null,
    @ColumnInfo(name = "transcription_state") val transcriptionState: String = TranscriptionState.PENDING.wire,
    @ColumnInfo(name = "error_code") val errorCode: String? = null,
    @ColumnInfo(name = "archived_zip_path") val archivedZipPath: String? = null,
    @ColumnInfo(name = "created_at_ms") val createdAtMs: Long,
    @ColumnInfo(name = "transcribed_at_ms") val transcribedAtMs: Long? = null,
)

@Entity(
    tableName = "transcript_segments",
    indices = [
        Index(value = ["recording_id"]),
        Index(value = ["created_at_ms"]),
    ],
)
data class TranscriptSegmentEntity(
    @PrimaryKey(autoGenerate = true) @ColumnInfo(name = "rowid") val rowId: Long = 0L,
    @ColumnInfo(name = "segment_id") val segmentId: String,
    @ColumnInfo(name = "recording_id") val recordingId: String,
    @ColumnInfo(name = "seq") val seq: Int,
    @ColumnInfo(name = "start_offset_ms") val startOffsetMs: Long,
    @ColumnInfo(name = "end_offset_ms") val endOffsetMs: Long,
    @ColumnInfo(name = "speaker_label") val speakerLabel: String,
    @ColumnInfo(name = "text") val text: String,
    @ColumnInfo(name = "translated_text") val translatedText: String? = null,
    @ColumnInfo(name = "language") val language: String = "",
    @ColumnInfo(name = "model_id") val modelId: String = "",
    @ColumnInfo(name = "confidence") val confidence: Float = 1f,
    @ColumnInfo(name = "created_at_ms") val createdAtMs: Long,
)

@Fts4(contentEntity = TranscriptSegmentEntity::class)
@Entity(tableName = "transcript_fts")
data class TranscriptFtsEntity(
    @ColumnInfo(name = "speaker_label") val speakerLabel: String,
    @ColumnInfo(name = "text") val text: String,
    @ColumnInfo(name = "translated_text") val translatedText: String?,
)

@Entity(
    tableName = "call_links",
    indices = [
        Index(value = ["source_sha256"], unique = true),
        Index(value = ["call_log_id"]),
    ],
)
data class CallLinkEntity(
    @PrimaryKey @ColumnInfo(name = "recording_id") val recordingId: String,
    @ColumnInfo(name = "call_log_id") val callLogId: Long?,
    @ColumnInfo(name = "call_type") val callType: String,
    @ColumnInfo(name = "phone_number") val phoneNumber: String,
    @ColumnInfo(name = "contact_name") val contactName: String,
    @ColumnInfo(name = "matched_confidence") val matchedConfidence: String,
    @ColumnInfo(name = "source_uri") val sourceUri: String,
    @ColumnInfo(name = "source_sha256") val sourceSha256: String,
)

@Entity(
    tableName = "remote_deliveries",
    indices = [
        Index(value = ["client_id", "cursor"]),
        Index(value = ["client_id", "recording_id"], unique = true),
        Index(value = ["delivery_id"], unique = true),
    ],
)
data class RemoteDeliveryEntity(
    @PrimaryKey(autoGenerate = true) val cursor: Long = 0L,
    @ColumnInfo(name = "delivery_id") val deliveryId: String,
    @ColumnInfo(name = "client_id") val clientId: String,
    @ColumnInfo(name = "recording_id") val recordingId: String,
    @ColumnInfo(name = "consent_version") val consentVersion: Long,
    @ColumnInfo(name = "captured_at_ms") val capturedAtMs: Long,
    @ColumnInfo(name = "acked_at_ms") val ackedAtMs: Long? = null,
)

data class RecordingBundle(
    @Embedded val recording: RecordingEntity,
    @Relation(parentColumn = "id", entityColumn = "recording_id")
    val segments: List<TranscriptSegmentEntity>,
    @Relation(parentColumn = "id", entityColumn = "recording_id")
    val callLink: CallLinkEntity?,
)

data class SearchMatchRow(
    @Embedded val segment: TranscriptSegmentEntity,
    @ColumnInfo(name = "day_key") val dayKey: String,
    @ColumnInfo(name = "source") val source: String,
    @ColumnInfo(name = "started_at_ms") val startedAtMs: Long,
    @ColumnInfo(name = "ended_at_ms") val endedAtMs: Long,
    @ColumnInfo(name = "contact_name") val contactName: String?,
    @ColumnInfo(name = "phone_number") val phoneNumber: String?,
    @ColumnInfo(name = "call_type") val callType: String?,
)

@Dao
interface RecorderDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertRecording(entity: RecordingEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertSegments(segments: List<TranscriptSegmentEntity>)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertCallLink(link: CallLinkEntity)

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertRemoteDelivery(delivery: RemoteDeliveryEntity): Long

    @Query("SELECT * FROM recording_segments WHERE id = :id")
    suspend fun getRecording(id: String): RecordingEntity?

    @Transaction
    @Query("SELECT * FROM recording_segments WHERE id = :id")
    suspend fun getRecordingBundle(id: String): RecordingBundle?

    @Transaction
    @Query("SELECT * FROM recording_segments ORDER BY started_at_ms DESC LIMIT :limit")
    fun observeRecentBundles(limit: Int = 200): Flow<List<RecordingBundle>>

    @Transaction
    @Query("SELECT * FROM recording_segments WHERE day_key = :dayKey ORDER BY started_at_ms ASC")
    fun observeDayBundles(dayKey: String): Flow<List<RecordingBundle>>

    @Transaction
    @Query("SELECT * FROM recording_segments WHERE day_key = :dayKey ORDER BY started_at_ms ASC")
    suspend fun getDayBundles(dayKey: String): List<RecordingBundle>

    @Query("SELECT DISTINCT day_key FROM recording_segments ORDER BY day_key DESC")
    fun observeDays(): Flow<List<String>>

    @Query("SELECT DISTINCT day_key FROM recording_segments ORDER BY day_key DESC")
    suspend fun listDays(): List<String>

    @Query("SELECT * FROM recording_segments WHERE transcription_state = :state ORDER BY started_at_ms ASC LIMIT :limit")
    suspend fun getRecordingsByState(state: String, limit: Int = 50): List<RecordingEntity>

    @Query("SELECT COUNT(*) FROM recording_segments WHERE transcription_state IN ('pending', 'processing')")
    fun observePendingCount(): Flow<Int>

    @Query("SELECT COUNT(*) FROM call_links WHERE source_sha256 = :sha256")
    suspend fun countCallLinkBySha256(sha256: String): Int

    @Query(
        "UPDATE recording_segments SET transcription_state = :state, error_code = :errorCode, transcribed_at_ms = :transcribedAtMs WHERE id = :id"
    )
    suspend fun updateTranscriptionState(id: String, state: String, errorCode: String?, transcribedAtMs: Long?)

    @Query("UPDATE recording_segments SET audio_path = NULL, audio_size_bytes = 0, waveform_path = NULL WHERE id = :id")
    suspend fun clearAudioFileMetadata(id: String)

    @Query("UPDATE recording_segments SET archived_zip_path = :zipPath WHERE id = :id")
    suspend fun updateArchivePath(id: String, zipPath: String?)

    @Query("DELETE FROM transcript_segments WHERE recording_id = :recordingId")
    suspend fun deleteSegmentsForRecording(recordingId: String)

    @Query("DELETE FROM recording_segments WHERE id = :recordingId")
    suspend fun deleteRecording(recordingId: String)

    @Query("DELETE FROM call_links WHERE recording_id = :recordingId")
    suspend fun deleteCallLinkForRecording(recordingId: String)

    @Query("DELETE FROM remote_deliveries WHERE recording_id = :recordingId")
    suspend fun deleteDeliveriesForRecording(recordingId: String)

    @Transaction
    suspend fun replaceTranscriptsAndMarkDone(
        recordingId: String,
        segments: List<TranscriptSegmentEntity>,
        finishedAtMs: Long,
    ) {
        deleteSegmentsForRecording(recordingId)
        if (segments.isNotEmpty()) insertSegments(segments)
        updateTranscriptionState(
            id = recordingId,
            state = TranscriptionState.DONE.wire,
            errorCode = null,
            transcribedAtMs = finishedAtMs,
        )
    }

    @Query(
        """
        SELECT ts.*, rs.day_key, rs.source, rs.started_at_ms, rs.ended_at_ms,
               cl.contact_name, cl.phone_number, cl.call_type
        FROM transcript_segments ts
        JOIN transcript_fts fts ON ts.rowid = fts.docid
        JOIN recording_segments rs ON ts.recording_id = rs.id
        LEFT JOIN call_links cl ON rs.id = cl.recording_id
        WHERE transcript_fts MATCH :ftsQuery
          AND (:sinceMs IS NULL OR rs.started_at_ms >= :sinceMs)
          AND (:source IS NULL OR rs.source = :source)
        ORDER BY rs.started_at_ms DESC, ts.seq ASC
        LIMIT :limit
        """
    )
    suspend fun searchFts(ftsQuery: String, sinceMs: Long?, source: String?, limit: Int): List<SearchMatchRow>

    @Query("SELECT * FROM recording_segments WHERE audio_path IS NOT NULL ORDER BY started_at_ms ASC")
    suspend fun listRecordingsWithAudioOldestFirst(): List<RecordingEntity>

    @Query("SELECT * FROM recording_segments WHERE archived_zip_path IS NOT NULL ORDER BY started_at_ms ASC")
    suspend fun listRecordingsWithArchiveOldestFirst(): List<RecordingEntity>

    @Query("SELECT * FROM recording_segments ORDER BY started_at_ms ASC")
    suspend fun listAllRecordingsOldestFirst(): List<RecordingEntity>

    // Remote delivery queries (single pinned client)
    @Transaction
    @Query(
        """
        SELECT * FROM recording_segments
        WHERE transcription_state = 'done'
          AND ended_at_ms >= :minEndedAtMs
          AND (:includeCalls = 1 OR source != 'call')
        ORDER BY ended_at_ms ASC
        """
    )
    suspend fun listEligibleForRemote(minEndedAtMs: Long, includeCalls: Boolean): List<RecordingBundle>

    @Query("SELECT * FROM remote_deliveries WHERE client_id = :clientId AND recording_id = :recordingId LIMIT 1")
    suspend fun findDelivery(clientId: String, recordingId: String): RemoteDeliveryEntity?

    @Query(
        """
        SELECT * FROM remote_deliveries
        WHERE client_id = :clientId
          AND consent_version = :consentVersion
          AND acked_at_ms IS NULL
          AND cursor > :afterCursor
          AND captured_at_ms >= :minCapturedAtMs
        ORDER BY cursor ASC
        LIMIT :limit
        """
    )
    suspend fun listPendingDeliveries(
        clientId: String,
        consentVersion: Long,
        afterCursor: Long,
        minCapturedAtMs: Long,
        limit: Int,
    ): List<RemoteDeliveryEntity>

    @Query("SELECT COUNT(*) FROM remote_deliveries WHERE client_id = :clientId AND consent_version = :consentVersion AND acked_at_ms IS NULL AND captured_at_ms >= :minCapturedAtMs")
    suspend fun countPendingDeliveries(clientId: String, consentVersion: Long, minCapturedAtMs: Long): Int

    @Query("UPDATE remote_deliveries SET acked_at_ms = :ackedAtMs WHERE client_id = :clientId AND delivery_id IN (:deliveryIds) AND acked_at_ms IS NULL")
    suspend fun markDeliveriesAcked(clientId: String, deliveryIds: List<String>, ackedAtMs: Long): Int

    @Query("SELECT DISTINCT recording_id FROM remote_deliveries WHERE client_id = :clientId AND delivery_id IN (:deliveryIds)")
    suspend fun findRecordingIdsForDeliveries(clientId: String, deliveryIds: List<String>): List<String>

    @Query("DELETE FROM remote_deliveries WHERE client_id = :clientId AND (consent_version != :consentVersion OR captured_at_ms < :minCapturedAtMs)")
    suspend fun pruneRemoteDeliveries(clientId: String, consentVersion: Long, minCapturedAtMs: Long): Int

    @Query("DELETE FROM remote_deliveries WHERE client_id != :clientId")
    suspend fun deleteOtherClientDeliveries(clientId: String)

    @Query("DELETE FROM remote_deliveries")
    suspend fun clearAllRemoteDeliveries()
}

@Database(
    entities = [
        RecordingEntity::class,
        TranscriptSegmentEntity::class,
        TranscriptFtsEntity::class,
        CallLinkEntity::class,
        RemoteDeliveryEntity::class,
    ],
    version = 1,
    exportSchema = false,
)
abstract class RecorderDatabase : RoomDatabase() {
    abstract fun dao(): RecorderDao

    companion object {
        @Volatile private var instance: RecorderDatabase? = null

        fun get(context: Context): RecorderDatabase = instance ?: synchronized(this) {
            instance ?: Room.databaseBuilder(
                context.applicationContext,
                RecorderDatabase::class.java,
                "hands_recorder.db",
            ).build().also { instance = it }
        }

        fun inMemory(context: Context): RecorderDatabase =
            Room.inMemoryDatabaseBuilder(context.applicationContext, RecorderDatabase::class.java)
                .allowMainThreadQueries()
                .build()
    }
}
