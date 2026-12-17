package app.hermes.hands.recorder

import android.content.Context
import android.media.MediaMetadataRetriever
import app.hermes.companion.device.TelephonyToolbox
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import kotlin.math.abs

data class ParsedCallFilename(
    val label: String,
    val startedAtMs: Long?,
)

data class CallLogCandidate(
    val id: Long,
    val number: String,
    val name: String,
    val type: String,
    val dateMs: Long,
    val durationSec: Long,
)

data class CallMatchResult(
    val candidate: CallLogCandidate?,
    val confidence: String,
    val fallbackLabel: String,
)

/**
 * Correlates OEM call recording files (e.g. Samsung's
 * `/sdcard/Recordings/Call/Call recording <NameOrNumber>_<YYMMDD>_<HHMMSS>.m4a`)
 * with Android's `CallLog.Calls` metadata.
 */
object CallLogCorrelator {
    private val samsungRegex = Regex("""^Call recording\s+(.+?)_(\d{6})_(\d{6})$""")
    private val genericTsRegex = Regex("""^(.*?)_(\d{8})[-_]?(\d{6})$""")

    fun parseFilename(baseNameWithoutExt: String): ParsedCallFilename {
        samsungRegex.matchEntire(baseNameWithoutExt.trim())?.let { match ->
            val label = match.groupValues[1].trim()
            val ts = parseDateTime("yyMMddHHmmss", match.groupValues[2] + match.groupValues[3])
            return ParsedCallFilename(label, ts)
        }
        genericTsRegex.matchEntire(baseNameWithoutExt.trim())?.let { match ->
            val label = match.groupValues[1].trim('_', '-', ' ')
            val ts = parseDateTime("yyyyMMddHHmmss", match.groupValues[2] + match.groupValues[3])
            return ParsedCallFilename(label, ts)
        }
        return ParsedCallFilename(baseNameWithoutExt.trim(), null)
    }

    fun correlate(
        parsed: ParsedCallFilename,
        fileModifiedMs: Long,
        audioDurationMs: Long,
        calls: List<CallLogCandidate>,
    ): CallMatchResult {
        if (calls.isEmpty()) {
            return CallMatchResult(null, "unlinked", parsed.label)
        }
        val audioDurationSec = (audioDurationMs / 1000L).coerceAtLeast(0L)
        val parsedDigits = normalizeDigits(parsed.label)

        var best: CallLogCandidate? = null
        var bestScore = Int.MIN_VALUE
        var bestConfidence = "unlinked"

        for (call in calls) {
            if (call.durationSec <= 0 && audioDurationSec > 2) continue
            val callEndMs = call.dateMs + call.durationSec * 1000L
            val startDeltaMs = parsed.startedAtMs?.let { abs(it - call.dateMs) }
            val endDeltaMs = abs(fileModifiedMs - callEndMs)
            val timeClose = (startDeltaMs != null && startDeltaMs <= 45_000L) || endDeltaMs <= 90_000L
            if (!timeClose) continue

            val callDigits = normalizeDigits(call.number)
            val labelLower = parsed.label.lowercase(Locale.ROOT)
            val nameLower = call.name.trim().lowercase(Locale.ROOT)
            val numberMatch = parsedDigits.length >= 6 && callDigits.endsWith(parsedDigits.takeLast(minOf(10, parsedDigits.length)))
            val nameMatch = labelLower.isNotBlank() && nameLower.isNotBlank() &&
                (nameLower == labelLower || nameLower.contains(labelLower) || labelLower.contains(nameLower))

            val durationDeltaSec = if (audioDurationSec > 0 && call.durationSec > 0) {
                abs(audioDurationSec - call.durationSec)
            } else 0L

            var score = 0
            if (numberMatch) score += 100
            if (nameMatch) score += 80
            if (startDeltaMs != null && startDeltaMs <= 15_000L) score += 40
            if (endDeltaMs <= 30_000L) score += 25
            if (durationDeltaSec <= 10L) score += 30 else if (durationDeltaSec > 45L) score -= 40

            val confidence = when {
                (numberMatch || nameMatch) && durationDeltaSec <= 20L -> "exact"
                numberMatch || nameMatch || durationDeltaSec <= 15L -> "timestamp"
                else -> "weak"
            }
            if (score > bestScore) {
                bestScore = score
                best = call
                bestConfidence = confidence
            }
        }
        return CallMatchResult(best, if (best != null) bestConfidence else "unlinked", parsed.label)
    }

    internal fun normalizeDigits(raw: String): String = raw.filter { it.isDigit() }

    private fun parseDateTime(pattern: String, value: String): Long? = runCatching {
        SimpleDateFormat(pattern, Locale.US).apply { isLenient = false }.parse(value)?.time
    }.getOrNull()
}

data class CallSyncSummary(
    val scanned: Int = 0,
    val ingested: Int = 0,
    val skippedExisting: Int = 0,
    val permissionError: String? = null,
)

/**
 * Watches/scans OEM call recording folders (default `/sdcard/Recordings/Call`),
 * copies newly discovered audio safely into app-private storage, correlates with `CallLog`,
 * and queues on-device transcription without altering original OEM files.
 */
class CallRecordingLinker(
    private val context: Context,
    private val dao: RecorderDao,
    private val storageDir: File,
    private val callLogProvider: (Long?) -> List<CallLogCandidate> = { sinceMs -> queryCallLog(context, sinceMs) },
    private val durationReader: (File) -> Long = ::readDurationMs,
) {
    private val callsStagingDir = File(storageDir, "calls").apply { mkdirs() }

    suspend fun sync(settings: RecorderSettings, sinceMs: Long? = null): CallSyncSummary {
        if (!settings.callLinkingEnabled) return CallSyncSummary()
        val files = settings.callFolderPaths
            .map(::File)
            .filter { it.isDirectory && it.canRead() }
            .flatMap { dir -> dir.listFiles().orEmpty().toList() }
            .filter { it.isFile && it.extension.lowercase(Locale.ROOT) in AUDIO_EXTENSIONS }
            .filter { sinceMs == null || it.lastModified() >= sinceMs }
            .sortedBy { it.lastModified() }

        if (files.isEmpty()) return CallSyncSummary()

        var permError: String? = null
        val calls = runCatching {
            val minCallTime = (files.first().lastModified() - 3_600_000L).coerceAtLeast(0L)
            callLogProvider(minCallTime)
        }.onFailure { permError = it.message }.getOrDefault(emptyList())

        var ingested = 0
        var skipped = 0
        val dayFmt = SimpleDateFormat("yyyy-MM-dd", Locale.US)

        for (src in files) {
            if (src.length() <= 1024L) continue
            val sha = runCatching { WaveformGenerator.sha256Hex(src) }.getOrNull() ?: continue
            if (dao.countCallLinkBySha256(sha) > 0) {
                skipped++
                continue
            }
            val recId = UUID.randomUUID().toString()
            val staged = File(callsStagingDir, "$recId.${src.extension.lowercase(Locale.ROOT)}")
            val copied = runCatching { src.copyTo(staged, overwrite = true) }.isSuccess
            if (!copied) continue

            val durationMs = durationReader(staged).coerceAtLeast(0L)
            val parsed = CallLogCorrelator.parseFilename(src.nameWithoutExtension)
            val match = CallLogCorrelator.correlate(parsed, src.lastModified(), durationMs, calls)
            val startedMs = match.candidate?.dateMs ?: parsed.startedAtMs ?: (src.lastModified() - durationMs).coerceAtLeast(0L)
            val endedMs = if (durationMs > 0L) startedMs + durationMs else src.lastModified()
            val dayKey = dayFmt.format(Date(startedMs))

            val pcmPreview = runCatching { AudioPcmDecoder.decodeToMono16k(staged) }.getOrNull()
            val waveFile = File(callsStagingDir, "$recId.wave")
            val wavePath = if (pcmPreview != null && pcmPreview.isNotEmpty()) {
                waveFile.writeBytes(WaveformGenerator.computePeaks(pcmPreview))
                waveFile.absolutePath
            } else null

            dao.upsertRecording(
                RecordingEntity(
                    id = recId,
                    dayKey = dayKey,
                    source = RecorderSource.CALL.wire,
                    startedAtMs = startedMs,
                    endedAtMs = endedMs,
                    durationMs = durationMs,
                    audioPath = staged.absolutePath,
                    audioSha256 = sha,
                    audioSizeBytes = staged.length(),
                    waveformPath = wavePath,
                    transcriptionState = TranscriptionState.PENDING.wire,
                    createdAtMs = System.currentTimeMillis(),
                ),
            )
            dao.upsertCallLink(
                CallLinkEntity(
                    recordingId = recId,
                    callLogId = match.candidate?.id,
                    callType = match.candidate?.type ?: "unknown",
                    phoneNumber = match.candidate?.number.orEmpty(),
                    contactName = match.candidate?.name?.ifBlank { match.fallbackLabel } ?: match.fallbackLabel,
                    matchedConfidence = match.confidence,
                    sourceUri = src.absolutePath,
                    sourceSha256 = sha,
                ),
            )
            ingested++
        }
        return CallSyncSummary(
            scanned = files.size,
            ingested = ingested,
            skippedExisting = skipped,
            permissionError = permError,
        )
    }

    companion object {
        private val AUDIO_EXTENSIONS = setOf("m4a", "aac", "amr", "ogg", "opus", "wav", "mp3", "3gp")

        fun queryCallLog(context: Context, sinceMs: Long?): List<CallLogCandidate> =
            TelephonyToolbox.callLog(context, limit = 200, sinceMs = sinceMs).map { row ->
                CallLogCandidate(
                    id = (row["id"] as? Number)?.toLong() ?: 0L,
                    number = (row["number"] as? String).orEmpty(),
                    name = (row["name"] as? String).orEmpty(),
                    type = (row["type"] as? String) ?: "unknown",
                    dateMs = (row["date_ms"] as? Number)?.toLong() ?: 0L,
                    durationSec = (row["duration_s"] as? Number)?.toLong() ?: 0L,
                )
            }

        fun readDurationMs(file: File): Long {
            val mmr = MediaMetadataRetriever()
            return try {
                mmr.setDataSource(file.absolutePath)
                mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
            } catch (_: Exception) {
                0L
            } finally {
                runCatching { mmr.release() }
            }
        }
    }
}
