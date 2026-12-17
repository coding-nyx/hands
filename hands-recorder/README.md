# `:hands-recorder` (Standalone On-Device Recorder Module)

`:hands-recorder` is a self-contained Android library module providing pure on-device ambient/scheduled audio capture, OEM call-recording ingestion and correlation, Sherpa-ONNX 2.0.3 offline speech recognition + diarization, local FTS5 transcript search, retention policies, and single-pinned-client sharing.

> **Current status:** `:hands-recorder` is kept as a separate module in `settings.gradle.kts` and is **not compiled with `:hands-app` or `:app`**. Recorder commands on the Hands host (`device.recorder.*`) currently fail closed with `recorder_disabled`, and Companion transcript forwarding UI is gated off.

## Key Components

| Component | Purpose |
| --- | --- |
| [`RecorderController.kt`](src/main/java/app/hermes/hands/recorder/RecorderController.kt) | Orchestrates capture settings, transcription queue, call-log sync, Markdown/ZIP exports, retention cleanup, and sharing state |
| [`SherpaSpeechEngine.kt`](src/main/java/app/hermes/hands/recorder/SherpaSpeechEngine.kt) | Sherpa-ONNX 2.0.3 offline ASR, Silero VAD segmentation, Pyannote 3 + TitaNet speaker diarization, live chunk sessions, recognizer caching, and hallucination filtering |
| [`RecorderModels.kt`](src/main/java/app/hermes/hands/recorder/RecorderModels.kt) | Catalog of on-device ASR packs (`WHISPER_TURBO`, `WHISPER_SMALL`, `PARAKEET_V3`, `SENSE_VOICE`, `MOONSHINE_BASE`), language hints (`RECORDER_LANGUAGE_OPTIONS`), auxiliary VAD/diarization packs, and retention rules (`NEVER`, `IMMEDIATE_NOW`, `AFTER_TRANSCRIPTION`, `DAYS_7`, `DAYS_30`, `CUSTOM_DAYS`) |
| [`AudioCodecAndWaveform.kt`](src/main/java/app/hermes/hands/recorder/AudioCodecAndWaveform.kt) | Hardware-backed AAC-LC `.m4a` encoding, MediaCodec 16 kHz mono decoding + resampling, waveform peak generation, and SHA-256 digests |
| [`CallRecordingLinker.kt`](src/main/java/app/hermes/hands/recorder/CallRecordingLinker.kt) | Correlates OEM call recordings (`/sdcard/Recordings/Call`) with Android call log timestamps and contacts |
| [`RecorderDatabase.kt`](src/main/java/app/hermes/hands/recorder/RecorderDatabase.kt) | Room database + FTS5 full-text transcript search across speaker turns and optional English translations |
| [`HandsRecorderSharing.kt`](src/main/java/app/hermes/hands/recorder/HandsRecorderSharing.kt) | Single-pinned-client authorization, detail scoping, cursor acks, and chunked audio pull |
| [`RecorderRetentionManager.kt`](src/main/java/app/hermes/hands/recorder/RecorderRetentionManager.kt) | Automated audio/transcript/archive expiration, post-transcription cleanup, post-ack pruning, and storage caps |

## Standalone Prerequisite & Verification

The binary AAR `hands-recorder/libs/sherpa-onnx-2.0.3.aar` is intentionally ignored in git (`.gitignore`) and must be placed at `hands-recorder/libs/sherpa-onnx-2.0.3.aar` locally before compiling `:hands-recorder`.

When present locally, run `:hands-recorder` tests standalone without attaching it to `:hands-app`:

```sh
./gradlew :hands-recorder:testDebugUnitTest
```
