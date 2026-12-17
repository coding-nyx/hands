package app.hermes.hands.recorder

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.BatteryManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.StatFs
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Foreground microphone recorder capturing segmented 16 kHz `.m4a` audio with
 * automatic call-state yielding, free-space protection, and live RMS amplitude.
 */
class RecorderForegroundService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var captureJob: Job? = null
    private var modeListener: AudioManager.OnModeChangedListener? = null
    private val running = AtomicBoolean(false)
    private val pausedForCall = AtomicBoolean(false)

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        ensureChannel()
        registerCallYieldListener()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopCapture()
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_PAUSE -> {
                pausedForCall.set(true)
                stopCapture()
                updateNotification("Recording paused")
                return START_STICKY
            }
            ACTION_RESUME, ACTION_START, null -> {
                if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                    RecorderServiceBus.updateState(recording = false, pausedForCall = false, message = "Microphone permission required")
                    stopSelf()
                    return START_NOT_STICKY
                }
                val notification = buildNotification("Recording audio locally…")
                if (Build.VERSION.SDK_INT >= 34) {
                    startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
                } else {
                    startForeground(NOTIFICATION_ID, notification)
                }
                pausedForCall.set(false)
                startCapture()
                return START_STICKY
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        unregisterCallYieldListener()
        stopCapture()
        scope.cancel()
        super.onDestroy()
    }

    private fun registerCallYieldListener() {
        val am = getSystemService(AudioManager::class.java) ?: return
        val listener = AudioManager.OnModeChangedListener { mode ->
            val inCall = mode == AudioManager.MODE_IN_CALL || mode == AudioManager.MODE_IN_COMMUNICATION || mode == AudioManager.MODE_RINGTONE
            if (inCall && running.get()) {
                pausedForCall.set(true)
                stopCapture()
                RecorderServiceBus.updateState(recording = false, pausedForCall = true, message = "Yielded microphone for active call")
                updateNotification("Paused during call")
            } else if (!inCall && pausedForCall.compareAndSet(true, false)) {
                val controller = RecorderControllerRegistry.get(this)
                if (controller?.currentSettings()?.continuousRecordingArmed == true) {
                    startCapture()
                    updateNotification("Recording audio locally…")
                    scope.launch {
                        delay(2_500L)
                        controller.syncCallRecordings()
                    }
                }
            }
        }
        modeListener = listener
        runCatching { am.addOnModeChangedListener(mainExecutor, listener) }
    }

    private fun unregisterCallYieldListener() {
        val am = getSystemService(AudioManager::class.java) ?: return
        modeListener?.let { runCatching { am.removeOnModeChangedListener(it) } }
        modeListener = null
    }

    @SuppressLint("MissingPermission")
    private fun startCapture() {
        if (!running.compareAndSet(false, true)) return
        val controller = RecorderControllerRegistry.get(this)
        val audioDir = File(filesDir, "recorder/audio").apply { mkdirs() }

        captureJob = scope.launch {
            val sampleRate = AudioPcmDecoder.TARGET_SAMPLE_RATE
            val minBuf = AudioRecord.getMinBufferSize(
                sampleRate,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
            ).coerceAtLeast(sampleRate)
            val record = AudioRecord(
                MediaRecorder.AudioSource.MIC,
                sampleRate,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                minBuf * 2,
            )
            if (record.state != AudioRecord.STATE_INITIALIZED) {
                record.release()
                running.set(false)
                RecorderServiceBus.updateState(recording = false, pausedForCall = false, message = "Microphone busy or unavailable")
                stopSelf()
                return@launch
            }

            data class LiveSlice(val segmentStartedAtMs: Long, val offsetMs: Long, val samples: FloatArray)

            val liveChannel = Channel<LiveSlice>(capacity = 8, onBufferOverflow = BufferOverflow.DROP_OLDEST)
            val liveWorker = scope.launch(Dispatchers.Default) {
                var activeSession: LiveTranscriptionSession? = null
                var activeModelKey = ""
                try {
                    for (slice in liveChannel) {
                        val ctrl = controller ?: continue
                        val st = ctrl.currentSettings()
                        val key = "${st.selectedModel.id}|${st.languageHint}|${st.translateToEnglish}"
                        if (activeSession == null || activeModelKey != key) {
                            activeSession?.close()
                            activeSession = runCatching { ctrl.openLiveSession(st) }.getOrNull()
                            activeModelKey = key
                        }
                        val session = activeSession ?: continue
                        RecorderServiceBus.setLiveTranscribing(true)
                        try {
                            val turn = runCatching {
                                session.transcribeChunk(slice.samples, slice.offsetMs, st, ctrl.operatorEmbeddingSnapshot())
                            }.getOrNull()
                            if (turn != null && turn.text.isNotBlank()) {
                                RecorderServiceBus.appendLiveLine(
                                    LiveTranscriptLine(
                                        id = UUID.randomUUID().toString(),
                                        segmentStartedAtMs = slice.segmentStartedAtMs,
                                        startOffsetMs = turn.startOffsetMs,
                                        endOffsetMs = turn.endOffsetMs,
                                        speakerLabel = turn.speakerLabel,
                                        text = turn.text,
                                        translatedText = turn.translatedText,
                                        language = turn.language,
                                        createdAtMs = System.currentTimeMillis(),
                                    ),
                                )
                            }
                        } finally {
                            RecorderServiceBus.setLiveTranscribing(false)
                        }
                    }
                } finally {
                    RecorderServiceBus.setLiveTranscribing(false)
                    runCatching { activeSession?.close() }
                }
            }

            val readBuf = ShortArray(1600) // 100 ms chunks at 16 kHz
            try {
                record.startRecording()
                while (isActive && running.get()) {
                    val settings = controller?.currentSettings() ?: RecorderSettings()
                    val freeBytes = runCatching { StatFs(filesDir.absolutePath).availableBytes }.getOrDefault(Long.MAX_VALUE)
                    if (freeBytes < settings.retention.minFreeSpaceBytes) {
                        RecorderServiceBus.updateState(
                            recording = false,
                            pausedForCall = false,
                            lowStorageBlocked = true,
                            message = "Recording paused: free storage below safety threshold",
                        )
                        break
                    }

                    val recId = UUID.randomUUID().toString()
                    val startedAt = System.currentTimeMillis()
                    val segmentFile = File(audioDir, "$recId.m4a")
                    val writer = M4aSegmentWriter(segmentFile, sampleRate = sampleRate)
                    val segmentDurationMs = settings.segmentDurationSeconds.coerceIn(30, 3600) * 1000L
                    val peaksCollector = ArrayList<Float>(128)
                    var samplesInSegment = 0L

                    // Live speech utterance accumulator (200ms pre-roll + adaptive noise floor + bounded max flush)
                    val preRoll = ArrayList<Float>(3_200)
                    val utteranceSamples = ArrayList<Float>(sampleRate * 7)
                    var inSpeech = false
                    var speechStartOffsetMs = 0L
                    var trailingSilenceChunks = 0
                    var noiseFloorRms = 0.012f

                    fun flushLiveUtterance() {
                        if (utteranceSamples.size >= sampleRate / 2) { // >= 0.5s
                            liveChannel.trySend(
                                LiveSlice(startedAt, speechStartOffsetMs, utteranceSamples.toFloatArray()),
                            )
                        }
                        utteranceSamples.clear()
                        inSpeech = false
                        trailingSilenceChunks = 0
                    }

                    RecorderServiceBus.updateState(
                        recording = true,
                        pausedForCall = false,
                        startedAtMs = startedAt,
                        lowStorageBlocked = false,
                        message = "Recording locally",
                    )

                    try {
                        while (isActive && running.get() && System.currentTimeMillis() - startedAt < segmentDurationMs) {
                            val read = record.read(readBuf, 0, readBuf.size)
                            if (read > 0) {
                                writer.writePcm16(readBuf, read)
                                val offsetBeforeChunkMs = (samplesInSegment * 1000L) / sampleRate
                                samplesInSegment += read
                                val amp = WaveformGenerator.rms(readBuf, read)
                                RecorderServiceBus.updateAmplitude(amp)
                                if (peaksCollector.size < 2048 || samplesInSegment % 16000L < read) {
                                    peaksCollector.add(amp)
                                }

                                val speechGate = maxOf(0.024f, noiseFloorRms * 2.2f)
                                val isVoice = amp >= speechGate
                                if (!isVoice) {
                                    noiseFloorRms = ((noiseFloorRms * 0.92f) + (amp * 0.08f)).coerceIn(0.006f, 0.045f)
                                }
                                if (!inSpeech) {
                                    for (i in 0 until read) preRoll.add(readBuf[i] / 32768f)
                                    if (preRoll.size > 3_200) preRoll.subList(0, preRoll.size - 3_200).clear()
                                    if (isVoice) {
                                        inSpeech = true
                                        trailingSilenceChunks = 0
                                        speechStartOffsetMs = (offsetBeforeChunkMs - 200L).coerceAtLeast(0L)
                                        utteranceSamples.addAll(preRoll)
                                        preRoll.clear()
                                    }
                                } else {
                                    for (i in 0 until read) utteranceSamples.add(readBuf[i] / 32768f)
                                    if (isVoice) {
                                        trailingSilenceChunks = 0
                                    } else {
                                        trailingSilenceChunks++
                                    }
                                    if (trailingSilenceChunks >= 6 || utteranceSamples.size >= sampleRate * 6) {
                                        flushLiveUtterance()
                                    }
                                }
                            } else if (read < 0) {
                                break
                            }
                        }
                        flushLiveUtterance()
                        writer.finish()
                    } catch (_: Exception) {
                        utteranceSamples.clear()
                        writer.abort()
                        continue
                    }

                    val endedAt = System.currentTimeMillis()
                    val actualDurationMs = (samplesInSegment * 1000L) / sampleRate
                    if (segmentFile.isFile && segmentFile.length() > 512L && actualDurationMs >= 1000L) {
                        val dayKey = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date(startedAt))
                        val waveFile = File(audioDir, "$recId.wave")
                        val waveBytes = WaveformGenerator.computePeaks(peaksCollector.toFloatArray())
                        waveFile.writeBytes(waveBytes)
                        val sha = WaveformGenerator.sha256Hex(segmentFile)
                        val source = if (settings.schedule.enabled) RecorderSource.SCHEDULED else RecorderSource.AMBIENT
                        controller?.onSegmentFinalized(
                            RecordingEntity(
                                id = recId,
                                dayKey = dayKey,
                                source = source.wire,
                                startedAtMs = startedAt,
                                endedAtMs = endedAt,
                                durationMs = actualDurationMs,
                                audioPath = segmentFile.absolutePath,
                                audioSha256 = sha,
                                audioSizeBytes = segmentFile.length(),
                                waveformPath = waveFile.absolutePath,
                                transcriptionState = TranscriptionState.PENDING.wire,
                                createdAtMs = endedAt,
                            ),
                        )
                    } else {
                        segmentFile.delete()
                    }
                }
            } finally {
                running.set(false)
                liveChannel.close()
                liveWorker.cancel()
                RecorderServiceBus.updateAmplitude(0f)
                RecorderServiceBus.setLiveTranscribing(false)
                RecorderServiceBus.updateState(
                    recording = false,
                    pausedForCall = pausedForCall.get(),
                    message = if (pausedForCall.get()) "Paused for active call" else "Recorder idle",
                )
                runCatching { record.stop() }
                runCatching { record.release() }
            }
        }
    }

    private fun stopCapture() {
        running.set(false)
        captureJob?.cancel()
        captureJob = null
    }

    private fun ensureChannel() {
        val nm = getSystemService(NotificationManager::class.java) ?: return
        if (nm.getNotificationChannel(CHANNEL_ID) == null) {
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "Hands Recorder", NotificationManager.IMPORTANCE_LOW).apply {
                    description = "On-device audio recording status and stop control."
                    setShowBadge(false)
                },
            )
        }
    }

    private fun updateNotification(text: String) {
        val nm = getSystemService(NotificationManager::class.java) ?: return
        nm.notify(NOTIFICATION_ID, buildNotification(text))
    }

    private fun buildNotification(text: String): Notification {
        val stopIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, RecorderForegroundService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val openIntent = packageManager.getLaunchIntentForPackage(packageName)?.apply {
            putExtra("hands_page", "recorder")
        }
        val contentPending = openIntent?.let {
            PendingIntent.getActivity(this, 2, it, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        }
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle("Hands Recorder")
            .setContentText(text)
            .setOngoing(true)
            .setContentIntent(contentPending)
            .addAction(android.R.drawable.ic_media_pause, "Stop", stopIntent)
            .build()
    }

    companion object {
        const val ACTION_START = "app.hermes.hands.recorder.START"
        const val ACTION_STOP = "app.hermes.hands.recorder.STOP"
        const val ACTION_PAUSE = "app.hermes.hands.recorder.PAUSE"
        const val ACTION_RESUME = "app.hermes.hands.recorder.RESUME"
        private const val CHANNEL_ID = "hands_recorder_channel"
        private const val NOTIFICATION_ID = 4401

        fun start(context: Context) {
            ContextCompat.startForegroundService(
                context,
                Intent(context, RecorderForegroundService::class.java).setAction(ACTION_START),
            )
        }

        fun stop(context: Context) {
            context.startService(Intent(context, RecorderForegroundService::class.java).setAction(ACTION_STOP))
        }
    }
}

class TranscriptForegroundService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val nm = getSystemService(NotificationManager::class.java)
        if (nm != null && nm.getNotificationChannel(CHANNEL_ID) == null) {
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "Hands Transcription", NotificationManager.IMPORTANCE_LOW).apply {
                    setShowBadge(false)
                },
            )
        }
        val notif = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle("Hands Transcription")
            .setContentText("Transcribing audio locally on-device…")
            .setOngoing(true)
            .build()
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(NOTIFICATION_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROCESSING)
        } else {
            startForeground(NOTIFICATION_ID, notif)
        }
        scope.launch {
            runCatching { RecorderControllerRegistry.get(this@TranscriptForegroundService)?.transcribePending() }
            stopSelf()
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    companion object {
        private const val CHANNEL_ID = "hands_transcript_channel"
        private const val NOTIFICATION_ID = 4402

        fun enqueue(context: Context) {
            runCatching {
                ContextCompat.startForegroundService(context, Intent(context, TranscriptForegroundService::class.java))
            }
        }
    }
}

class RecorderRecoveryReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val controller = RecorderControllerRegistry.get(context) ?: return
        val settings = controller.currentSettings()
        if (settings.continuousRecordingArmed &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        ) {
            RecorderForegroundService.start(context)
        }
        RecorderWorkScheduler.schedulePeriodic(context)
    }
}

class TranscriptWorker(appContext: Context, params: WorkerParameters) : CoroutineWorker(appContext, params) {
    override suspend fun doWork(): Result {
        val controller = RecorderControllerRegistry.get(applicationContext) ?: return Result.success()
        if (isThermalThrottled(applicationContext)) return Result.retry()
        val settings = controller.currentSettings()
        if (settings.requireChargingForTranscription && !isCharging(applicationContext)) {
            return Result.retry()
        }
        controller.transcribePending()
        return Result.success()
    }

    private fun isThermalThrottled(context: Context): Boolean {
        val pm = context.getSystemService(PowerManager::class.java) ?: return false
        return pm.currentThermalStatus >= PowerManager.THERMAL_STATUS_SEVERE
    }

    private fun isCharging(context: Context): Boolean {
        val status = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            ?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
        return status == BatteryManager.BATTERY_STATUS_CHARGING || status == BatteryManager.BATTERY_STATUS_FULL
    }
}

class RecordingRetentionWorker(appContext: Context, params: WorkerParameters) : CoroutineWorker(appContext, params) {
    override suspend fun doWork(): Result {
        RecorderControllerRegistry.get(applicationContext)?.runCleanup()
        return Result.success()
    }
}

class CallSyncWorker(appContext: Context, params: WorkerParameters) : CoroutineWorker(appContext, params) {
    override suspend fun doWork(): Result {
        RecorderControllerRegistry.get(applicationContext)?.syncCallRecordings()
        return Result.success()
    }
}

object RecorderWorkScheduler {
    fun enqueueTranscription(context: Context) {
        val wm = runCatching { WorkManager.getInstance(context) }.getOrNull() ?: return
        wm.enqueueUniqueWork(
            "hands_transcript_once",
            ExistingWorkPolicy.KEEP,
            OneTimeWorkRequestBuilder<TranscriptWorker>().build(),
        )
    }

    fun schedulePeriodic(context: Context) {
        val wm = runCatching { WorkManager.getInstance(context) }.getOrNull() ?: return
        wm.enqueueUniquePeriodicWork(
            "hands_recorder_retention",
            ExistingPeriodicWorkPolicy.KEEP,
            PeriodicWorkRequestBuilder<RecordingRetentionWorker>(6, TimeUnit.HOURS).build(),
        )
        wm.enqueueUniquePeriodicWork(
            "hands_recorder_call_sync",
            ExistingPeriodicWorkPolicy.KEEP,
            PeriodicWorkRequestBuilder<CallSyncWorker>(15, TimeUnit.MINUTES).build(),
        )
    }
}

object RecorderServiceBus {
    private const val WAVEFORM_WINDOW = 36
    private const val MAX_LIVE_LINES = 120

    private val _liveAmplitude = MutableStateFlow(0f)
    val liveAmplitude: StateFlow<Float> = _liveAmplitude

    private val _recentAmplitudes = MutableStateFlow<List<Float>>(emptyList())
    val recentAmplitudes: StateFlow<List<Float>> = _recentAmplitudes

    private val _liveLines = MutableStateFlow<List<LiveTranscriptLine>>(emptyList())
    val liveLines: StateFlow<List<LiveTranscriptLine>> = _liveLines

    private val _liveTranscribing = MutableStateFlow(false)
    val liveTranscribing: StateFlow<Boolean> = _liveTranscribing

    data class CaptureState(
        val recording: Boolean = false,
        val pausedForCall: Boolean = false,
        val startedAtMs: Long = 0L,
        val lowStorageBlocked: Boolean = false,
        val message: String = "Recorder idle",
    )

    private val _capture = MutableStateFlow(CaptureState())
    val capture: StateFlow<CaptureState> = _capture

    fun updateAmplitude(value: Float) {
        val clamped = value.coerceIn(0f, 1f)
        _liveAmplitude.value = clamped
        val next = (_recentAmplitudes.value + clamped).takeLast(WAVEFORM_WINDOW)
        _recentAmplitudes.value = next
    }

    fun appendLiveLine(line: LiveTranscriptLine) {
        _liveLines.value = (_liveLines.value + line).takeLast(MAX_LIVE_LINES)
    }

    fun clearLiveLines() {
        _liveLines.value = emptyList()
    }

    fun setLiveTranscribing(active: Boolean) {
        _liveTranscribing.value = active
    }

    fun updateState(
        recording: Boolean,
        pausedForCall: Boolean,
        startedAtMs: Long = 0L,
        lowStorageBlocked: Boolean = false,
        message: String,
    ) {
        if (!recording && !pausedForCall) {
            _recentAmplitudes.value = emptyList()
        }
        _capture.value = CaptureState(
            recording = recording,
            pausedForCall = pausedForCall,
            startedAtMs = startedAtMs,
            lowStorageBlocked = lowStorageBlocked,
            message = message,
        )
    }
}

object RecorderControllerRegistry {
    @Volatile private var controller: RecorderController? = null

    fun register(instance: RecorderController) {
        controller = instance
    }

    fun get(context: Context): RecorderController? = controller
}
