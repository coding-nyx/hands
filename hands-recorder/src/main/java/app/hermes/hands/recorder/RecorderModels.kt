package app.hermes.hands.recorder

import kotlinx.serialization.Serializable

enum class RecorderSource(val wire: String) {
    AMBIENT("ambient"),
    SCHEDULED("scheduled"),
    CALL("call");

    companion object {
        fun fromWire(value: String?): RecorderSource =
            entries.firstOrNull { it.wire == value?.lowercase() } ?: AMBIENT
    }
}

enum class TranscriptionState(val wire: String) {
    PENDING("pending"),
    PROCESSING("processing"),
    DONE("done"),
    FAILED("failed"),
    SKIPPED("skipped");

    companion object {
        fun fromWire(value: String?): TranscriptionState =
            entries.firstOrNull { it.wire == value?.lowercase() } ?: PENDING
    }
}

enum class RetentionMode(val wire: String, val label: String) {
    NEVER("never", "Never"),
    NOW("now", "Clean up now"),
    AFTER_TRANSCRIPTION("after_transcription", "After transcription"),
    DAYS_7("days_7", "7 days"),
    DAYS_30("days_30", "30 days"),
    CUSTOM_DAYS("custom_days", "Custom days"),
    AFTER_REMOTE_ACK("after_remote_ack", "After remote ACK");

    companion object {
        fun fromWire(value: String?): RetentionMode =
            entries.firstOrNull { it.wire == value?.lowercase() } ?: DAYS_7
    }
}

@Serializable
data class RetentionRule(
    val mode: RetentionMode = RetentionMode.DAYS_7,
    val customDays: Int = 7,
) {
    fun effectiveDays(): Int? = when (mode) {
        RetentionMode.DAYS_7 -> 7
        RetentionMode.DAYS_30 -> 30
        RetentionMode.CUSTOM_DAYS -> customDays.coerceIn(1, 3650)
        else -> null
    }
}

@Serializable
data class RetentionPolicy(
    val audio: RetentionRule = RetentionRule(RetentionMode.DAYS_7, 7),
    val transcripts: RetentionRule = RetentionRule(RetentionMode.DAYS_30, 30),
    val archives: RetentionRule = RetentionRule(RetentionMode.DAYS_30, 30),
    val remoteHours: Int = 24,
    val autoPruneAfterAck: Boolean = false,
    val deleteOriginalCallRecordings: Boolean = false,
    val maxStorageBytes: Long = 4L * 1024L * 1024L * 1024L,
    val minFreeSpaceBytes: Long = 512L * 1024L * 1024L,
)

data class ModelFileSpec(
    val relativeName: String,
    val url: String,
    val approxBytes: Long,
)

data class LanguageHintOption(
    val code: String,
    val label: String,
    val shortBadge: String,
)

val RECORDER_LANGUAGE_OPTIONS: List<LanguageHintOption> = listOf(
    LanguageHintOption("", "Auto", "AUTO"),
    LanguageHintOption("ta", "Tamil", "TA"),
    LanguageHintOption("en", "English", "EN"),
    LanguageHintOption("hi", "Hindi", "HI"),
    LanguageHintOption("ml", "Malayalam", "ML"),
    LanguageHintOption("te", "Telugu", "TE"),
    LanguageHintOption("kn", "Kannada", "KN"),
)

enum class AsrModelPack(
    val id: String,
    val displayName: String,
    val languageSummary: String,
    val approxSizeLabel: String,
    val supportsEnglishTranslation: Boolean,
    val supportsTamil: Boolean = false,
    val files: List<ModelFileSpec>,
) {
    WHISPER_TURBO(
        id = "whisper-turbo-int8",
        displayName = "Whisper Large-v3-Turbo (int8)",
        languageSummary = "Best Tamil & 99 languages accuracy + English translation (fast 4-layer decoder).",
        approxSizeLabel = "~989 MB",
        supportsEnglishTranslation = true,
        supportsTamil = true,
        files = listOf(
            ModelFileSpec(
                "turbo-encoder.int8.onnx",
                "https://huggingface.co/csukuangfj/sherpa-onnx-whisper-turbo/resolve/main/turbo-encoder.int8.onnx",
                674_800_000L,
            ),
            ModelFileSpec(
                "turbo-decoder.int8.onnx",
                "https://huggingface.co/csukuangfj/sherpa-onnx-whisper-turbo/resolve/main/turbo-decoder.int8.onnx",
                361_100_000L,
            ),
            ModelFileSpec(
                "turbo-tokens.txt",
                "https://huggingface.co/csukuangfj/sherpa-onnx-whisper-turbo/resolve/main/turbo-tokens.txt",
                850_000L,
            ),
        ),
    ),
    WHISPER_SMALL(
        id = "whisper-small-int8",
        displayName = "Whisper Small Multilingual (int8)",
        languageSummary = "Compact 99 languages incl. Tamil, Hindi, Telugu, Malayalam, Kannada + English translation.",
        approxSizeLabel = "~330 MB",
        supportsEnglishTranslation = true,
        supportsTamil = true,
        files = listOf(
            ModelFileSpec(
                "small-encoder.int8.onnx",
                "https://huggingface.co/csukuangfj/sherpa-onnx-whisper-small/resolve/main/small-encoder.int8.onnx",
                116_000_000L,
            ),
            ModelFileSpec(
                "small-decoder.int8.onnx",
                "https://huggingface.co/csukuangfj/sherpa-onnx-whisper-small/resolve/main/small-decoder.int8.onnx",
                210_000_000L,
            ),
            ModelFileSpec(
                "small-tokens.txt",
                "https://huggingface.co/csukuangfj/sherpa-onnx-whisper-small/resolve/main/small-tokens.txt",
                850_000L,
            ),
        ),
    ),
    PARAKEET_V3(
        id = "parakeet-tdt-0.6b-v3-int8",
        displayName = "Parakeet TDT 0.6B v3 (int8)",
        languageSummary = "Fast English & 25 European languages only (no Tamil or Indic scripts).",
        approxSizeLabel = "~670 MB",
        supportsEnglishTranslation = false,
        supportsTamil = false,
        files = listOf(
            ModelFileSpec(
                "encoder.int8.onnx",
                "https://huggingface.co/csukuangfj/sherpa-onnx-nemo-parakeet-tdt-0.6b-v3-int8/resolve/main/encoder.int8.onnx",
                652_000_000L,
            ),
            ModelFileSpec(
                "decoder.int8.onnx",
                "https://huggingface.co/csukuangfj/sherpa-onnx-nemo-parakeet-tdt-0.6b-v3-int8/resolve/main/decoder.int8.onnx",
                12_000_000L,
            ),
            ModelFileSpec(
                "joiner.int8.onnx",
                "https://huggingface.co/csukuangfj/sherpa-onnx-nemo-parakeet-tdt-0.6b-v3-int8/resolve/main/joiner.int8.onnx",
                6_000_000L,
            ),
            ModelFileSpec(
                "tokens.txt",
                "https://huggingface.co/csukuangfj/sherpa-onnx-nemo-parakeet-tdt-0.6b-v3-int8/resolve/main/tokens.txt",
                95_000L,
            ),
        ),
    ),
    SENSE_VOICE(
        id = "sense-voice-int8",
        displayName = "SenseVoice (int8)",
        languageSummary = "Mandarin, Cantonese, English, Japanese, Korean only.",
        approxSizeLabel = "~230 MB",
        supportsEnglishTranslation = false,
        supportsTamil = false,
        files = listOf(
            ModelFileSpec(
                "model.int8.onnx",
                "https://huggingface.co/csukuangfj/sherpa-onnx-sense-voice-zh-en-ja-ko-yue-2024-07-17/resolve/main/model.int8.onnx",
                228_000_000L,
            ),
            ModelFileSpec(
                "tokens.txt",
                "https://huggingface.co/csukuangfj/sherpa-onnx-sense-voice-zh-en-ja-ko-yue-2024-07-17/resolve/main/tokens.txt",
                320_000L,
            ),
        ),
    ),
    MOONSHINE_BASE(
        id = "moonshine-base-en-int8",
        displayName = "Moonshine Base EN (int8)",
        languageSummary = "Compact, low-RAM English-only model.",
        approxSizeLabel = "~110 MB",
        supportsEnglishTranslation = false,
        files = listOf(
            ModelFileSpec(
                "preprocess.onnx",
                "https://huggingface.co/csukuangfj/sherpa-onnx-moonshine-base-en-int8/resolve/main/preprocess.onnx",
                21_000_000L,
            ),
            ModelFileSpec(
                "encode.int8.onnx",
                "https://huggingface.co/csukuangfj/sherpa-onnx-moonshine-base-en-int8/resolve/main/encode.int8.onnx",
                36_000_000L,
            ),
            ModelFileSpec(
                "uncached_decode.int8.onnx",
                "https://huggingface.co/csukuangfj/sherpa-onnx-moonshine-base-en-int8/resolve/main/uncached_decode.int8.onnx",
                26_000_000L,
            ),
            ModelFileSpec(
                "cached_decode.int8.onnx",
                "https://huggingface.co/csukuangfj/sherpa-onnx-moonshine-base-en-int8/resolve/main/cached_decode.int8.onnx",
                26_000_000L,
            ),
            ModelFileSpec(
                "tokens.txt",
                "https://huggingface.co/csukuangfj/sherpa-onnx-moonshine-base-en-int8/resolve/main/tokens.txt",
                450_000L,
            ),
        ),
    );

    companion object {
        fun fromId(id: String?): AsrModelPack =
            entries.firstOrNull { it.id == id } ?: PARAKEET_V3
    }
}

enum class AuxiliaryModelPack(
    val id: String,
    val displayName: String,
    val files: List<ModelFileSpec>,
) {
    SILERO_VAD(
        id = "silero-vad",
        displayName = "Silero VAD",
        files = listOf(
            ModelFileSpec(
                "silero_vad.onnx",
                "https://github.com/snakers4/silero-vad/raw/master/src/silero_vad/data/silero_vad.onnx",
                2_300_000L,
            ),
        ),
    ),
    DIARIZATION(
        id = "pyannote3-titanet-small",
        displayName = "Speaker Diarization (Pyannote + TitaNet)",
        files = listOf(
            ModelFileSpec(
                "pyannote_segmentation.onnx",
                "https://huggingface.co/csukuangfj/sherpa-onnx-pyannote-segmentation-3-0/resolve/main/model.onnx",
                5_900_000L,
            ),
            ModelFileSpec(
                "nemo_en_titanet_small.onnx",
                "https://huggingface.co/csukuangfj/speaker-embedding-models/resolve/main/nemo_en_titanet_small.onnx",
                38_000_000L,
            ),
        ),
    ),
}

enum class SharingDetailLevel(val wire: String, val label: String) {
    OFF("off", "Off"),
    METADATA_ONLY("metadata_only", "Metadata only"),
    FULL_TRANSCRIPT("full_transcript", "Full transcript");

    companion object {
        fun fromWire(value: String?): SharingDetailLevel =
            entries.firstOrNull { it.wire == value?.lowercase() } ?: OFF
    }
}

@Serializable
data class ScheduleWindow(
    val enabled: Boolean = false,
    val startMinuteOfDay: Int = 9 * 60,
    val endMinuteOfDay: Int = 21 * 60,
    val daysOfWeekMask: Int = 0b1111111,
)

@Serializable
data class RecorderSettings(
    val selectedModel: AsrModelPack = AsrModelPack.PARAKEET_V3,
    val languageHint: String = "",
    val translateToEnglish: Boolean = false,
    val speakerLabelsEnabled: Boolean = true,
    val vadSegmentationEnabled: Boolean = true,
    val continuousRecordingArmed: Boolean = false,
    val schedule: ScheduleWindow = ScheduleWindow(),
    val segmentDurationSeconds: Int = 600,
    val requireChargingForTranscription: Boolean = false,
    val biometricLockEnabled: Boolean = false,
    val encryptStoredAudio: Boolean = false,
    val callLinkingEnabled: Boolean = true,
    val callFolderPaths: List<String> = listOf("/sdcard/Recordings/Call"),
    val retention: RetentionPolicy = RetentionPolicy(),
    val transcriptExportTreeUri: String? = null,
)

data class LiveTranscriptLine(
    val id: String,
    val segmentStartedAtMs: Long,
    val startOffsetMs: Long,
    val endOffsetMs: Long,
    val speakerLabel: String,
    val text: String,
    val translatedText: String? = null,
    val language: String = "",
    val createdAtMs: Long,
)

data class RecorderRuntimeStatus(
    val recording: Boolean = false,
    val pausedForCall: Boolean = false,
    val currentSegmentStartedAtMs: Long = 0L,
    val liveAmplitude: Float = 0f,
    val recentAmplitudes: List<Float> = emptyList(),
    val liveTranscribingChunk: Boolean = false,
    val freeStorageBytes: Long = 0L,
    val usedRecorderBytes: Long = 0L,
    val lowStorageBlocked: Boolean = false,
    val pendingTranscriptions: Int = 0,
    val processingTranscription: Boolean = false,
    val activeModelReady: Boolean = false,
    val vadReady: Boolean = false,
    val diarizationReady: Boolean = false,
    val statusMessage: String = "Recorder idle",
)
