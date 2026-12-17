package app.hermes.hands.recorder

import com.k2fsa.sherpa.onnx.FastClusteringConfig
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineMoonshineModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import com.k2fsa.sherpa.onnx.OfflineSenseVoiceModelConfig
import com.k2fsa.sherpa.onnx.OfflineSpeakerDiarization
import com.k2fsa.sherpa.onnx.OfflineSpeakerDiarizationConfig
import com.k2fsa.sherpa.onnx.OfflineSpeakerSegmentationModelConfig
import com.k2fsa.sherpa.onnx.OfflineSpeakerSegmentationPyannoteModelConfig
import com.k2fsa.sherpa.onnx.OfflineTransducerModelConfig
import com.k2fsa.sherpa.onnx.OfflineWhisperModelConfig
import com.k2fsa.sherpa.onnx.QnnConfig
import com.k2fsa.sherpa.onnx.SileroVadModelConfig
import com.k2fsa.sherpa.onnx.SpeakerEmbeddingExtractor
import com.k2fsa.sherpa.onnx.SpeakerEmbeddingExtractorConfig
import com.k2fsa.sherpa.onnx.SpeakerEmbeddingManager
import com.k2fsa.sherpa.onnx.TenVadModelConfig
import com.k2fsa.sherpa.onnx.Vad
import com.k2fsa.sherpa.onnx.VadModelConfig
import java.io.File
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

data class TranscribedTurn(
    val startOffsetMs: Long,
    val endOffsetMs: Long,
    val speakerLabel: String,
    val text: String,
    val translatedText: String? = null,
    val language: String = "",
    val confidence: Float = 1f,
)

interface LiveTranscriptionSession : AutoCloseable {
    fun transcribeChunk(
        samples16k: FloatArray,
        offsetMs: Long,
        settings: RecorderSettings,
        enrolledOperatorEmbedding: FloatArray? = null,
    ): TranscribedTurn?
}

interface SpeechEngine {
    suspend fun transcribePcm16k(
        samples: FloatArray,
        settings: RecorderSettings,
        enrolledOperatorEmbedding: FloatArray? = null,
    ): List<TranscribedTurn>

    fun openLiveSession(settings: RecorderSettings): LiveTranscriptionSession? = null
}

/**
 * Pure on-device Sherpa-ONNX 2.0.3 speech recognition, VAD turn segmentation,
 * speaker diarization, and optional Whisper English translation.
 */
class SherpaOnnxSpeechEngine(
    private val models: OnDeviceModelManager,
) : SpeechEngine {

    private val recognizerCacheLock = Any()
    private var cachedKey: String? = null
    private var cachedRecognizer: OfflineRecognizer? = null
    private var cachedTranslatorKey: String? = null
    private var cachedTranslator: OfflineRecognizer? = null

    private fun obtainRecognizer(pack: AsrModelPack, languageHint: String, translate: Boolean): OfflineRecognizer {
        val key = "${pack.id}|${languageHint.trim()}|$translate"
        synchronized(recognizerCacheLock) {
            if (!translate) {
                if (cachedKey == key && cachedRecognizer != null) return cachedRecognizer!!
                cachedRecognizer?.let { runCatching { it.release() } }
                val created = createRecognizer(pack, languageHint, translate = false)
                cachedKey = key
                cachedRecognizer = created
                return created
            } else {
                if (cachedTranslatorKey == key && cachedTranslator != null) return cachedTranslator!!
                cachedTranslator?.let { runCatching { it.release() } }
                val created = createRecognizer(pack, languageHint, translate = true)
                cachedTranslatorKey = key
                cachedTranslator = created
                return created
            }
        }
    }

    fun clearCachedRecognizers() {
        synchronized(recognizerCacheLock) {
            cachedRecognizer?.let { runCatching { it.release() } }
            cachedRecognizer = null
            cachedKey = null
            cachedTranslator?.let { runCatching { it.release() } }
            cachedTranslator = null
            cachedTranslatorKey = null
        }
    }

    override suspend fun transcribePcm16k(
        samples: FloatArray,
        settings: RecorderSettings,
        enrolledOperatorEmbedding: FloatArray?,
    ): List<TranscribedTurn> {
        if (samples.isEmpty()) return emptyList()
        val pack = settings.selectedModel
        require(models.isAsrReady(pack)) { "Model ${pack.displayName} is not downloaded" }

        val turns = buildTurns(samples, settings, enrolledOperatorEmbedding)
        if (turns.isEmpty()) return emptyList()

        val recognizer = obtainRecognizer(pack, settings.languageHint, translate = false)
        val translator = if (settings.translateToEnglish && pack.supportsEnglishTranslation) {
            obtainRecognizer(pack, settings.languageHint, translate = true)
        } else null

        val out = ArrayList<TranscribedTurn>(turns.size)
        for (turn in turns) {
            val rawSlice = samples.copyOfRange(turn.startSample, turn.endSample)
            val slice = prepareSpeechAudio(rawSlice) ?: continue
            val stream = recognizer.createStream()
            val text: String
            val lang: String
            try {
                stream.acceptWaveform(slice, AudioPcmDecoder.TARGET_SAMPLE_RATE)
                recognizer.decode(stream)
                val res = recognizer.getResult(stream)
                text = sanitizeTranscriptOutput(res.text)
                lang = res.lang.trim().ifEmpty { settings.languageHint.trim() }
            } finally {
                stream.release()
            }
            if (text.isBlank()) continue

            var translated: String? = null
            if (translator != null && !lang.equals("en", ignoreCase = true)) {
                val tStream = translator.createStream()
                try {
                    tStream.acceptWaveform(slice, AudioPcmDecoder.TARGET_SAMPLE_RATE)
                    translator.decode(tStream)
                    translated = sanitizeTranscriptOutput(translator.getResult(tStream).text).takeIf { it.isNotEmpty() }
                } finally {
                    tStream.release()
                }
            }
            out += TranscribedTurn(
                startOffsetMs = (turn.startSample * 1000L) / AudioPcmDecoder.TARGET_SAMPLE_RATE,
                endOffsetMs = (turn.endSample * 1000L) / AudioPcmDecoder.TARGET_SAMPLE_RATE,
                speakerLabel = turn.speakerLabel,
                text = text,
                translatedText = translated,
                language = lang,
                confidence = turn.confidence,
            )
        }
        return out
    }

    fun extractSpeakerEmbedding(samples: FloatArray): FloatArray? {
        if (!models.isAuxReady(AuxiliaryModelPack.DIARIZATION) || samples.size < 8_000) return null
        val dir = models.packDir(AuxiliaryModelPack.DIARIZATION.id)
        val extractor = SpeakerEmbeddingExtractor(
            null,
            SpeakerEmbeddingExtractorConfig(
                model = File(dir, "nemo_en_titanet_small.onnx").absolutePath,
                numThreads = 2,
                debug = false,
                provider = "cpu",
            ),
        )
        return try {
            val stream = extractor.createStream()
            try {
                stream.acceptWaveform(samples, AudioPcmDecoder.TARGET_SAMPLE_RATE)
                stream.inputFinished()
                if (extractor.isReady(stream)) extractor.compute(stream) else null
            } finally {
                stream.release()
            }
        } finally {
            extractor.release()
        }
    }

    private data class AudioTurn(
        val startSample: Int,
        val endSample: Int,
        val speakerLabel: String,
        val confidence: Float,
    )

    private fun buildTurns(
        samples: FloatArray,
        settings: RecorderSettings,
        enrolledOperatorEmbedding: FloatArray?,
    ): List<AudioTurn> {
        if (settings.speakerLabelsEnabled && models.isAuxReady(AuxiliaryModelPack.DIARIZATION)) {
            val diarized = diarize(samples, enrolledOperatorEmbedding)
            if (diarized.isNotEmpty()) return diarized
        }
        if (settings.vadSegmentationEnabled && models.isAuxReady(AuxiliaryModelPack.SILERO_VAD)) {
            val vadTurns = segmentWithVad(samples)
            if (vadTurns.isNotEmpty()) return vadTurns
        }
        return chunkFixed(samples, maxChunkSamples = AudioPcmDecoder.TARGET_SAMPLE_RATE * 25)
    }

    private fun diarize(samples: FloatArray, enrolledOperatorEmbedding: FloatArray?): List<AudioTurn> {
        val dir = models.packDir(AuxiliaryModelPack.DIARIZATION.id)
        val threads = workerThreads()
        val config = OfflineSpeakerDiarizationConfig(
            segmentation = OfflineSpeakerSegmentationModelConfig(
                pyannote = OfflineSpeakerSegmentationPyannoteModelConfig(
                    File(dir, "pyannote_segmentation.onnx").absolutePath,
                ),
                numThreads = threads,
                debug = false,
                provider = "cpu",
            ),
            embedding = SpeakerEmbeddingExtractorConfig(
                model = File(dir, "nemo_en_titanet_small.onnx").absolutePath,
                numThreads = threads,
                debug = false,
                provider = "cpu",
            ),
            clustering = FastClusteringConfig(numClusters = -1, threshold = 0.5f, computeConfidence = true),
            minDurationOn = 0.3f,
            minDurationOff = 0.5f,
        )
        val sd = OfflineSpeakerDiarization(null, config)
        return try {
            val segments = sd.process(samples)
            val rawTurns = segments.mapNotNull { seg ->
                val start = (seg.start * AudioPcmDecoder.TARGET_SAMPLE_RATE).toInt().coerceIn(0, samples.size)
                val end = (seg.end * AudioPcmDecoder.TARGET_SAMPLE_RATE).toInt().coerceIn(start, samples.size)
                if (end - start < 1_600) null
                else Triple(start, end, seg)
            }
            val operatorSpeakerId = if (enrolledOperatorEmbedding != null && rawTurns.isNotEmpty()) {
                findOperatorSpeakerId(samples, rawTurns, enrolledOperatorEmbedding)
            } else null

            rawTurns.map { (start, end, seg) ->
                val label = when {
                    operatorSpeakerId != null && seg.speaker == operatorSpeakerId -> "You"
                    else -> "Speaker ${seg.speaker + 1}"
                }
                AudioTurn(
                    startSample = start,
                    endSample = end,
                    speakerLabel = label,
                    confidence = seg.confidence.coerceIn(0f, 1f),
                )
            }
        } finally {
            sd.release()
        }
    }

    private fun findOperatorSpeakerId(
        samples: FloatArray,
        turns: List<Triple<Int, Int, com.k2fsa.sherpa.onnx.OfflineSpeakerDiarizationSegment>>,
        enrolled: FloatArray,
    ): Int? {
        var bestSpeaker: Int? = null
        var bestScore = 0.55f
        val longestPerSpeaker = turns.groupBy { it.third.speaker }
            .mapValues { (_, list) -> list.maxByOrNull { it.second - it.first } }
        for ((speakerId, item) in longestPerSpeaker) {
            val (start, end, _) = item ?: continue
            val emb = extractSpeakerEmbedding(samples.copyOfRange(start, end)) ?: continue
            val score = cosineSimilarity(emb, enrolled)
            if (score > bestScore) {
                bestScore = score
                bestSpeaker = speakerId
            }
        }
        return bestSpeaker
    }

    private fun cosineSimilarity(a: FloatArray, b: FloatArray): Float {
        if (a.size != b.size || a.isEmpty()) return 0f
        var dot = 0.0
        var na = 0.0
        var nb = 0.0
        for (i in a.indices) {
            dot += a[i] * b[i]
            na += a[i] * a[i]
            nb += b[i] * b[i]
        }
        val denom = kotlin.math.sqrt(na) * kotlin.math.sqrt(nb)
        return if (denom <= 1e-9) 0f else (dot / denom).toFloat()
    }

    private fun segmentWithVad(samples: FloatArray): List<AudioTurn> {
        val dir = models.packDir(AuxiliaryModelPack.SILERO_VAD.id)
        val vad = Vad(
            null,
            VadModelConfig(
                sileroVadModelConfig = SileroVadModelConfig(
                    model = File(dir, "silero_vad.onnx").absolutePath,
                    threshold = 0.5f,
                    minSilenceDuration = 0.45f,
                    minSpeechDuration = 0.25f,
                    windowSize = 512,
                    maxSpeechDuration = 15f,
                ),
                tenVadModelConfig = TenVadModelConfig(),
                sampleRate = AudioPcmDecoder.TARGET_SAMPLE_RATE,
                numThreads = 1,
                provider = "cpu",
                debug = false,
            ),
        )
        return try {
            val out = ArrayList<AudioTurn>()
            var pos = 0
            val win = 512
            while (pos < samples.size) {
                val end = min(pos + win, samples.size)
                vad.acceptWaveform(samples.copyOfRange(pos, end))
                while (!vad.empty()) {
                    val seg = vad.front()
                    vad.pop()
                    val s = seg.start.toInt().coerceIn(0, samples.size)
                    val e = (s + seg.samples.size).coerceIn(s, samples.size)
                    if (e - s >= 1_600) out += AudioTurn(s, e, "Speaker 1", 1f)
                }
                pos = end
            }
            vad.flush()
            while (!vad.empty()) {
                val seg = vad.front()
                vad.pop()
                val s = seg.start.toInt().coerceIn(0, samples.size)
                val e = (s + seg.samples.size).coerceIn(s, samples.size)
                if (e - s >= 1_600) out += AudioTurn(s, e, "Speaker 1", 1f)
            }
            out
        } finally {
            vad.release()
        }
    }

    private fun chunkFixed(samples: FloatArray, maxChunkSamples: Int): List<AudioTurn> {
        val out = ArrayList<AudioTurn>()
        var s = 0
        while (s < samples.size) {
            val e = min(s + maxChunkSamples, samples.size)
            out += AudioTurn(s, e, "Speaker 1", 1f)
            s = e
        }
        return out
    }

    private fun workerThreads(): Int = max(2, min(4, Runtime.getRuntime().availableProcessors() / 2))

    private fun prepareSpeechAudio(samples: FloatArray): FloatArray? {
        if (samples.size < 1_600) return null
        var peak = 0f
        var energy = 0.0
        for (v in samples) {
            val a = abs(v)
            if (a > peak) peak = a
            energy += v * v
        }
        val rms = sqrt(energy / samples.size).toFloat()
        if (peak < 0.015f && rms < 0.004f) return null
        if (peak in 0.015f..0.25f && rms >= 0.004f) {
            val gain = min(5.0f, 0.65f / peak)
            return FloatArray(samples.size) { i -> (samples[i] * gain).coerceIn(-1f, 1f) }
        }
        return samples
    }

    private fun createRecognizer(pack: AsrModelPack, languageHint: String, translate: Boolean): OfflineRecognizer {
        val dir = models.packDir(pack.id)
        val threads = workerThreads()
        val modelConfig = when (pack) {
            AsrModelPack.PARAKEET_V3 -> OfflineModelConfig(
                transducer = OfflineTransducerModelConfig(
                    encoder = File(dir, "encoder.int8.onnx").absolutePath,
                    decoder = File(dir, "decoder.int8.onnx").absolutePath,
                    joiner = File(dir, "joiner.int8.onnx").absolutePath,
                    qnnConfig = QnnConfig(),
                ),
                numThreads = threads,
                debug = false,
                provider = "cpu",
                modelType = "nemo_transducer",
                tokens = File(dir, "tokens.txt").absolutePath,
            )
            AsrModelPack.WHISPER_TURBO -> OfflineModelConfig(
                whisper = OfflineWhisperModelConfig(
                    encoder = File(dir, "turbo-encoder.int8.onnx").absolutePath,
                    decoder = File(dir, "turbo-decoder.int8.onnx").absolutePath,
                    language = languageHint.trim(),
                    task = if (translate) "translate" else "transcribe",
                    tailPaddings = -1,
                    enableTokenTimestamps = false,
                    enableSegmentTimestamps = false,
                    qnnConfig = QnnConfig(),
                ),
                numThreads = threads,
                debug = false,
                provider = "cpu",
                tokens = File(dir, "turbo-tokens.txt").absolutePath,
            )
            AsrModelPack.WHISPER_SMALL -> OfflineModelConfig(
                whisper = OfflineWhisperModelConfig(
                    encoder = File(dir, "small-encoder.int8.onnx").absolutePath,
                    decoder = File(dir, "small-decoder.int8.onnx").absolutePath,
                    language = languageHint.trim(),
                    task = if (translate) "translate" else "transcribe",
                    tailPaddings = -1,
                    enableTokenTimestamps = false,
                    enableSegmentTimestamps = false,
                    qnnConfig = QnnConfig(),
                ),
                numThreads = threads,
                debug = false,
                provider = "cpu",
                tokens = File(dir, "small-tokens.txt").absolutePath,
            )
            AsrModelPack.SENSE_VOICE -> OfflineModelConfig(
                senseVoice = OfflineSenseVoiceModelConfig(
                    model = File(dir, "model.int8.onnx").absolutePath,
                    language = languageHint.trim().ifEmpty { "auto" },
                    useInverseTextNormalization = true,
                    qnnConfig = QnnConfig(),
                ),
                numThreads = threads,
                debug = false,
                provider = "cpu",
                tokens = File(dir, "tokens.txt").absolutePath,
            )
            AsrModelPack.MOONSHINE_BASE -> OfflineModelConfig(
                moonshine = OfflineMoonshineModelConfig(
                    preprocessor = File(dir, "preprocess.onnx").absolutePath,
                    encoder = File(dir, "encode.int8.onnx").absolutePath,
                    uncachedDecoder = File(dir, "uncached_decode.int8.onnx").absolutePath,
                    cachedDecoder = File(dir, "cached_decode.int8.onnx").absolutePath,
                    mergedDecoder = "",
                    qnnConfig = QnnConfig(),
                ),
                numThreads = threads,
                debug = false,
                provider = "cpu",
                tokens = File(dir, "tokens.txt").absolutePath,
            )
        }
        val melBins = if (pack == AsrModelPack.WHISPER_TURBO) 128 else 80
        val recognizerConfig = OfflineRecognizerConfig(
            featConfig = FeatureConfig(sampleRate = AudioPcmDecoder.TARGET_SAMPLE_RATE, featureDim = melBins, dither = 0f),
            modelConfig = modelConfig,
            decodingMethod = "greedy_search",
        )
        return OfflineRecognizer(null, recognizerConfig)
    }

    override fun openLiveSession(settings: RecorderSettings): LiveTranscriptionSession? {
        val pack = settings.selectedModel
        if (!models.isAsrReady(pack)) return null
        val recognizer = createRecognizer(pack, settings.languageHint, translate = false)
        val translator = if (settings.translateToEnglish && pack.supportsEnglishTranslation) {
            createRecognizer(pack, settings.languageHint, translate = true)
        } else null
        return object : LiveTranscriptionSession {
            private val sessionLock = Any()
            @Volatile
            private var closed = false

            override fun transcribeChunk(
                samples16k: FloatArray,
                offsetMs: Long,
                settings: RecorderSettings,
                enrolledOperatorEmbedding: FloatArray?,
            ): TranscribedTurn? = synchronized(sessionLock) {
                if (closed || samples16k.size < 3_200) return@synchronized null
                val speechSamples = if (settings.vadSegmentationEnabled && models.isAuxReady(AuxiliaryModelPack.SILERO_VAD)) {
                    val vadTurns = segmentWithVad(samples16k)
                    if (vadTurns.isEmpty()) return@synchronized null
                    val s = vadTurns.first().startSample.coerceIn(0, samples16k.size)
                    val e = vadTurns.last().endSample.coerceIn(s, samples16k.size)
                    if (e - s < 2_400) return@synchronized null
                    samples16k.copyOfRange(s, e)
                } else {
                    samples16k
                }
                val prepared = prepareSpeechAudio(speechSamples) ?: return@synchronized null
                val stream = recognizer.createStream()
                val text: String
                val lang: String
                try {
                    stream.acceptWaveform(prepared, AudioPcmDecoder.TARGET_SAMPLE_RATE)
                    recognizer.decode(stream)
                    val res = recognizer.getResult(stream)
                    text = sanitizeTranscriptOutput(res.text)
                    lang = res.lang.trim().ifEmpty { settings.languageHint.trim() }
                } finally {
                    stream.release()
                }
                if (text.isBlank()) return@synchronized null

                var translated: String? = null
                if (translator != null && !lang.equals("en", ignoreCase = true)) {
                    val tStream = translator.createStream()
                    try {
                        tStream.acceptWaveform(prepared, AudioPcmDecoder.TARGET_SAMPLE_RATE)
                        translator.decode(tStream)
                        translated = sanitizeTranscriptOutput(translator.getResult(tStream).text).takeIf { it.isNotEmpty() }
                    } finally {
                        tStream.release()
                    }
                }

                val speakerLabel = if (enrolledOperatorEmbedding != null) {
                    val emb = runCatching { extractSpeakerEmbedding(prepared) }.getOrNull()
                    if (emb != null && cosineSimilarity(emb, enrolledOperatorEmbedding) > 0.55f) "You" else "Live"
                } else "Live"

                val durMs = (samples16k.size * 1000L) / AudioPcmDecoder.TARGET_SAMPLE_RATE
                TranscribedTurn(
                    startOffsetMs = offsetMs,
                    endOffsetMs = offsetMs + durMs,
                    speakerLabel = speakerLabel,
                    text = text,
                    translatedText = translated,
                    language = lang,
                    confidence = 1f,
                )
            }

            override fun close() {
                synchronized(sessionLock) {
                    if (closed) return@synchronized
                    closed = true
                    runCatching { recognizer.release() }
                    runCatching { translator?.release() }
                }
            }
        }
    }

    companion object {
        /** Rejects degenerate Whisper silence/noise hallucinations (e.g. "ʕʕʔʔʔ", repeated IPA or single glyphs). */
        internal fun sanitizeTranscriptOutput(raw: String): String {
            val trimmed = raw.trim()
            if (trimmed.isEmpty()) return ""
            val nonSpace = trimmed.filter { !it.isWhitespace() }
            if (nonSpace.isEmpty()) return ""
            val ipaCount = nonSpace.count { it in '\u0250'..'\u02AF' || it == 'ʔ' || it == 'ʕ' }
            if (ipaCount >= 3 || ipaCount * 2 >= nonSpace.length) return ""
            val realLetterOrDigit = nonSpace.count { (it.isLetter() && it !in '\u0250'..'\u02AF') || it.isDigit() }
            if (realLetterOrDigit == 0) return ""
            if (nonSpace.length >= 4 && nonSpace.toSet().size <= 2) return ""
            return trimmed
        }
    }
}
