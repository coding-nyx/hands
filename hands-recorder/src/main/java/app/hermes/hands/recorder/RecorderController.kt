package app.hermes.hands.recorder

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.StatFs
import android.util.Base64
import androidx.core.content.ContextCompat
import java.io.File
import java.io.RandomAccessFile
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.json.JSONArray
import org.json.JSONObject

/**
 * Unified facade for Hands' on-device recorder sub-app:
 * capture, Sherpa-ONNX model management & transcription, call-recording linking,
 * customizable auto-cleanup, FTS5 search, daily archives, and single-pinned-client sharing.
 */
class RecorderController internal constructor(
    private val context: Context,
    private val db: RecorderDatabase,
    val models: OnDeviceModelManager,
    private val engine: SpeechEngine,
    private val paused: () -> Boolean,
) {
    constructor(context: Context, paused: () -> Boolean) : this(
        context = context.applicationContext,
        db = RecorderDatabase.get(context.applicationContext),
        models = OnDeviceModelManager(context.applicationContext),
        engine = SherpaOnnxSpeechEngine(OnDeviceModelManager(context.applicationContext)),
        paused = paused,
    )

    private val appContext = context.applicationContext
    private val dao = db.dao()
    private val recorderDir = File(appContext.filesDir, "recorder").apply { mkdirs() }
    private val archivesDir = File(recorderDir, "archives").apply { mkdirs() }
    private val prefs = appContext.getSharedPreferences("hands.recorder.settings", Context.MODE_PRIVATE)
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val transcribeLock = Mutex()

    private val _settings = MutableStateFlow(loadSettings())
    val settings: StateFlow<RecorderSettings> = _settings

    private val _processingTranscription = MutableStateFlow(false)
    private val _status = MutableStateFlow(RecorderRuntimeStatus())
    val status: StateFlow<RecorderRuntimeStatus> = _status

    val retention = RecorderRetentionManager(dao)
    val callLinker = CallRecordingLinker(appContext, dao, recorderDir)
    val sharing = HandsRecorderSharing(
        context = appContext,
        dao = dao,
        retentionManager = retention,
        retentionPolicyProvider = { _settings.value.retention },
        paused = paused,
    )

    val days: Flow<List<String>> = dao.observeDays()
    val recentBundles: Flow<List<RecordingBundle>> = dao.observeRecentBundles(400)
    val liveLines: StateFlow<List<LiveTranscriptLine>> = RecorderServiceBus.liveLines

    init {
        RecorderControllerRegistry.register(this)
        RecorderWorkScheduler.schedulePeriodic(appContext)
        scope.launch {
            val baseStatus = combine(
                RecorderServiceBus.capture,
                RecorderServiceBus.liveAmplitude,
                RecorderServiceBus.recentAmplitudes,
                RecorderServiceBus.liveTranscribing,
                dao.observePendingCount(),
            ) { cap, amp, waves, liveTx, pending ->
                arrayOf<Any?>(cap, amp, waves, liveTx, pending)
            }
            combine(
                baseStatus,
                _processingTranscription,
                _settings,
            ) { arr, processing, st ->
                val cap = arr[0] as RecorderServiceBus.CaptureState
                val amp = arr[1] as Float
                @Suppress("UNCHECKED_CAST")
                val waves = arr[2] as List<Float>
                val liveTx = arr[3] as Boolean
                val pending = arr[4] as Int
                val freeBytes = runCatching { StatFs(appContext.filesDir.absolutePath).availableBytes }.getOrDefault(0L)
                val usedBytes = recorderDir.walkTopDown().filter { it.isFile }.sumOf { it.length() }
                RecorderRuntimeStatus(
                    recording = cap.recording,
                    pausedForCall = cap.pausedForCall,
                    currentSegmentStartedAtMs = cap.startedAtMs,
                    liveAmplitude = amp,
                    recentAmplitudes = waves,
                    liveTranscribingChunk = liveTx,
                    freeStorageBytes = freeBytes,
                    usedRecorderBytes = usedBytes,
                    lowStorageBlocked = cap.lowStorageBlocked,
                    pendingTranscriptions = pending,
                    processingTranscription = processing,
                    activeModelReady = models.isAsrReady(st.selectedModel),
                    vadReady = models.isAuxReady(AuxiliaryModelPack.SILERO_VAD),
                    diarizationReady = models.isAuxReady(AuxiliaryModelPack.DIARIZATION),
                    statusMessage = cap.message,
                )
            }.collect { _status.value = it }
        }
    }

    fun currentSettings(): RecorderSettings = _settings.value

    fun updateSettings(transform: (RecorderSettings) -> RecorderSettings) {
        val next = transform(_settings.value)
        _settings.value = next
        prefs.edit().putString("settings_json", json.encodeToString(next)).apply()
        refreshStatusSnapshot()
        sharing.refresh()
    }

    fun startCapture() {
        check(ContextCompat.checkSelfPermission(appContext, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            "permission_denied"
        }
        RecorderServiceBus.clearLiveLines()
        updateSettings { it.copy(continuousRecordingArmed = true) }
        RecorderForegroundService.start(appContext)
    }

    fun clearLiveTranscriptView() {
        RecorderServiceBus.clearLiveLines()
    }

    internal fun openLiveSession(settings: RecorderSettings): LiveTranscriptionSession? =
        engine.openLiveSession(settings)

    internal fun operatorEmbeddingSnapshot(): FloatArray? = loadOperatorEmbedding()

    fun stopCapture() {
        updateSettings { it.copy(continuousRecordingArmed = false) }
        RecorderForegroundService.stop(appContext)
    }

    fun pauseCapture() {
        appContext.startService(
            android.content.Intent(appContext, RecorderForegroundService::class.java)
                .setAction(RecorderForegroundService.ACTION_PAUSE),
        )
    }

    fun resumeCapture() {
        check(ContextCompat.checkSelfPermission(appContext, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            "permission_denied"
        }
        appContext.startService(
            android.content.Intent(appContext, RecorderForegroundService::class.java)
                .setAction(RecorderForegroundService.ACTION_RESUME),
        )
    }

    suspend fun onSegmentFinalized(entity: RecordingEntity) {
        dao.upsertRecording(entity)
        RecorderWorkScheduler.enqueueTranscription(appContext)
        refreshStatusSnapshot()
    }

    suspend fun syncCallRecordings(sinceMs: Long? = null): CallSyncSummary {
        val summary = callLinker.sync(_settings.value, sinceMs)
        if (summary.ingested > 0) {
            RecorderWorkScheduler.enqueueTranscription(appContext)
        }
        refreshStatusSnapshot()
        return summary
    }

    suspend fun transcribePending(): Int = transcribeLock.withLock {
        val st = _settings.value
        if (!models.isAsrReady(st.selectedModel)) return 0
        val pending = dao.getRecordingsByState(TranscriptionState.PENDING.wire, limit = 25)
        if (pending.isEmpty()) return 0

        _processingTranscription.value = true
        var count = 0
        try {
            val enrolled = loadOperatorEmbedding()
            for (rec in pending) {
                if (transcribeSingleLocked(rec, st, enrolled)) count++
            }
        } finally {
            _processingTranscription.value = false
            sharing.refresh()
            refreshStatusSnapshot()
        }
        count
    }

    suspend fun transcribeRecording(recordingId: String): Boolean = transcribeLock.withLock {
        val st = _settings.value
        if (!models.isAsrReady(st.selectedModel)) return false
        val rec = dao.getRecording(recordingId) ?: return false
        _processingTranscription.value = true
        return try {
            transcribeSingleLocked(rec, st, loadOperatorEmbedding())
        } finally {
            _processingTranscription.value = false
            sharing.refresh()
            refreshStatusSnapshot()
        }
    }

    private suspend fun transcribeSingleLocked(
        rec: RecordingEntity,
        st: RecorderSettings,
        enrolled: FloatArray?,
    ): Boolean {
        val audioFile = rec.audioPath?.let(::File)?.takeIf { it.isFile } ?: run {
            dao.updateTranscriptionState(rec.id, TranscriptionState.FAILED.wire, "missing_audio", null)
            return false
        }
        dao.updateTranscriptionState(rec.id, TranscriptionState.PROCESSING.wire, null, null)
        return try {
            val samples = AudioPcmDecoder.decodeToMono16k(audioFile)
            val turns = engine.transcribePcm16k(samples, st, enrolled)
            val nowMs = System.currentTimeMillis()
            val entities = turns.mapIndexed { idx, turn ->
                TranscriptSegmentEntity(
                    segmentId = UUID.randomUUID().toString(),
                    recordingId = rec.id,
                    seq = idx,
                    startOffsetMs = turn.startOffsetMs,
                    endOffsetMs = turn.endOffsetMs,
                    speakerLabel = turn.speakerLabel,
                    text = turn.text,
                    translatedText = turn.translatedText,
                    language = turn.language,
                    modelId = st.selectedModel.id,
                    confidence = turn.confidence,
                    createdAtMs = nowMs,
                )
            }
            dao.replaceTranscriptsAndMarkDone(rec.id, entities, nowMs)
            retention.onAudioTranscribed(rec.id, st.retention)
            true
        } catch (t: Throwable) {
            dao.updateTranscriptionState(
                rec.id,
                TranscriptionState.FAILED.wire,
                t.message?.take(120) ?: "transcription_failed",
                null,
            )
            false
        }
    }

    suspend fun searchLocal(query: String, limit: Int = 50, source: String? = null): List<SearchMatchRow> {
        val fts = HandsRecorderSharing.buildSafeFtsQuery(query)
        if (fts.isEmpty()) return emptyList()
        return dao.searchFts(fts, sinceMs = null, source = source, limit = limit.coerceIn(1, 200))
    }

    suspend fun runCleanup(
        forceAudioNow: Boolean = false,
        forceTranscriptsNow: Boolean = false,
        forceArchivesNow: Boolean = false,
    ): CleanupReport {
        val report = retention.runCleanup(
            policy = _settings.value.retention,
            forceAudioNow = forceAudioNow,
            forceTranscriptsNow = forceTranscriptsNow,
            forceArchivesNow = forceArchivesNow,
        )
        sharing.refresh()
        refreshStatusSnapshot()
        return report
    }

    suspend fun exportDayMarkdown(dayKey: String): String {
        val bundles = dao.getDayBundles(dayKey)
        val timeFmt = SimpleDateFormat("HH:mm:ss", Locale.getDefault())
        return buildString {
            appendLine("# Hands Transcripts — $dayKey")
            appendLine()
            for (b in bundles) {
                val r = b.recording
                val header = buildString {
                    append("## ${timeFmt.format(Date(r.startedAtMs))} (${r.source})")
                    b.callLink?.let { c ->
                        append(" — ${c.contactName.ifBlank { c.phoneNumber }} [${c.callType}]")
                    }
                }
                appendLine(header)
                for (seg in b.segments.sortedBy { it.seq }) {
                    val lang = seg.language.takeIf { it.isNotBlank() }?.let { " [$it]" } ?: ""
                    appendLine("- **${seg.speakerLabel}**$lang: ${seg.text}")
                    seg.translatedText?.takeIf { it.isNotBlank() }?.let { tr ->
                        appendLine("  - *EN*: $tr")
                    }
                }
                appendLine()
            }
        }
    }

    suspend fun archiveDayToZip(dayKey: String): File? {
        val bundles = dao.getDayBundles(dayKey)
        if (bundles.isEmpty()) return null
        val zipFile = File(archivesDir, "$dayKey.zip")
        val tmp = File(archivesDir, "$dayKey.zip.tmp")
        val markdown = exportDayMarkdown(dayKey)
        ZipOutputStream(tmp.outputStream().buffered()).use { zip ->
            zip.putNextEntry(ZipEntry("$dayKey-transcript.md"))
            zip.write(markdown.toByteArray(Charsets.UTF_8))
            zip.closeEntry()
            for (b in bundles) {
                val audio = b.recording.audioPath?.let(::File)?.takeIf { it.isFile } ?: continue
                zip.putNextEntry(ZipEntry("${b.recording.id}.${audio.extension}"))
                audio.inputStream().use { it.copyTo(zip) }
                zip.closeEntry()
            }
        }
        if (zipFile.exists()) zipFile.delete()
        if (!tmp.renameTo(zipFile)) {
            tmp.copyTo(zipFile, overwrite = true)
            tmp.delete()
        }
        for (b in bundles) dao.updateArchivePath(b.recording.id, zipFile.absolutePath)
        return zipFile
    }

    fun saveOperatorEnrollment(samples: FloatArray): Boolean {
        val spe = engine as? SherpaOnnxSpeechEngine ?: return false
        val emb = spe.extractSpeakerEmbedding(samples) ?: return false
        val bytes = java.nio.ByteBuffer.allocate(emb.size * 4).apply {
            emb.forEach(::putFloat)
        }.array()
        File(recorderDir, "operator_embedding.bin").writeBytes(bytes)
        return true
    }

    fun hasOperatorEnrollment(): Boolean = File(recorderDir, "operator_embedding.bin").isFile

    private fun loadOperatorEmbedding(): FloatArray? {
        val f = File(recorderDir, "operator_embedding.bin")
        if (!f.isFile || f.length() < 4) return null
        val bb = java.nio.ByteBuffer.wrap(f.readBytes())
        return FloatArray(bb.remaining() / 4) { bb.getFloat() }
    }

    fun executeArmedCommand(
        clientId: String,
        action: String,
        args: JSONObject,
        requirePermit: () -> Unit,
    ): JSONObject {
        requirePermit()
        return when (action) {
            "device.recorder.control" -> {
                when (val op = args.optString("action").trim().lowercase(Locale.ROOT)) {
                    "start" -> startCapture()
                    "stop" -> stopCapture()
                    "pause" -> pauseCapture()
                    "resume" -> resumeCapture()
                    "transcribe_now" -> scope.launch { transcribePending() }
                    else -> throw IllegalArgumentException("bad_args")
                }
                requirePermit()
                JSONObject().put("ok", true).put("result", JSONObject().put("status", _status.value.statusMessage).put("recording", _status.value.recording))
            }
            "device.recorder.call_sync" -> {
                val sinceMs = if (args.has("since_ms") && !args.isNull("since_ms")) args.optLong("since_ms") else null
                val summary = runBlocking { syncCallRecordings(sinceMs) }
                requirePermit()
                JSONObject().put(
                    "ok",
                    true,
                ).put(
                    "result",
                    JSONObject()
                        .put("scanned", summary.scanned)
                        .put("ingested", summary.ingested)
                        .put("skipped_existing", summary.skippedExisting)
                        .put("permission_error", summary.permissionError ?: JSONObject.NULL),
                )
            }
            "device.recorder.audio.pull" -> {
                val st = sharing.state.value
                check(st.enabled && st.clientId == clientId && st.allowAudioPull) { "permission_denied" }
                val recordingId = args.optString("recording_id")
                require(recordingId.isNotBlank()) { "bad_args" }
                val rec = runBlocking { dao.getRecording(recordingId) } ?: throw IllegalArgumentException("not_found")
                val file = rec.audioPath?.let(::File)?.takeIf { it.isFile } ?: throw IllegalStateException("unavailable")
                val offset = args.optLong("offset", 0L).coerceAtLeast(0L)
                val length = args.optInt("length", 65_536).coerceIn(1, 196_608)
                val total = file.length()
                require(offset <= total) { "bad_args" }
                val toRead = minOf(length.toLong(), total - offset).toInt()
                val buf = ByteArray(toRead)
                RandomAccessFile(file, "r").use { raf ->
                    raf.seek(offset)
                    raf.readFully(buf)
                }
                requirePermit()
                JSONObject().put(
                    "ok",
                    true,
                ).put(
                    "result",
                    JSONObject()
                        .put("recording_id", recordingId)
                        .put("offset", offset)
                        .put("bytes_read", toRead)
                        .put("total_bytes", total)
                        .put("eof", offset + toRead >= total)
                        .put("sha256", rec.audioSha256 ?: "")
                        .put("data_b64", Base64.encodeToString(buf, Base64.NO_WRAP)),
                )
            }
            else -> JSONObject().put("ok", false).put("error", JSONObject().put("code", "unsupported_action").put("message", action))
        }
    }

    private fun refreshStatusSnapshot() {
        val freeBytes = runCatching { StatFs(appContext.filesDir.absolutePath).availableBytes }.getOrDefault(0L)
        val usedBytes = recorderDir.walkTopDown().filter { it.isFile }.sumOf { it.length() }
        val st = _settings.value
        _status.value = _status.value.copy(
            freeStorageBytes = freeBytes,
            usedRecorderBytes = usedBytes,
            activeModelReady = models.isAsrReady(st.selectedModel),
            vadReady = models.isAuxReady(AuxiliaryModelPack.SILERO_VAD),
            diarizationReady = models.isAuxReady(AuxiliaryModelPack.DIARIZATION),
        )
    }

    private fun loadSettings(): RecorderSettings {
        val raw = prefs.getString("settings_json", null) ?: return RecorderSettings()
        return runCatching { json.decodeFromString<RecorderSettings>(raw) }.getOrDefault(RecorderSettings())
    }
}
