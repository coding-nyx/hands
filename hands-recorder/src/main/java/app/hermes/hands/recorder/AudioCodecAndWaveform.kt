package app.hermes.hands.recorder

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Encodes 16 kHz mono 16-bit PCM frames into an AAC-LC `.m4a` file atomically
 * via a `.tmp` staging file renamed on [finish].
 */
class M4aSegmentWriter(
    private val targetFile: File,
    private val sampleRate: Int = 16_000,
    private val bitRate: Int = 64_000,
) {
    private val tempFile = File(targetFile.parentFile, "${targetFile.name}.tmp")
    private val codec: MediaCodec
    private val muxer: MediaMuxer
    private var trackIndex = -1
    private var muxerStarted = false
    private var totalSamplesWritten = 0L
    private var closed = false

    init {
        targetFile.parentFile?.mkdirs()
        if (tempFile.exists()) tempFile.delete()
        val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, sampleRate, 1).apply {
            setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            setInteger(MediaFormat.KEY_BIT_RATE, bitRate)
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16_384)
        }
        codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
        codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        codec.start()
        muxer = MediaMuxer(tempFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
    }

    fun writePcm16(samples: ShortArray, count: Int) {
        if (closed || count <= 0) return
        var offset = 0
        while (offset < count) {
            val inputIndex = codec.dequeueInputBuffer(10_000)
            if (inputIndex >= 0) {
                val inputBuffer = codec.getInputBuffer(inputIndex) ?: continue
                inputBuffer.clear()
                val maxShorts = inputBuffer.remaining() / 2
                val chunk = min(count - offset, maxShorts)
                inputBuffer.order(ByteOrder.LITTLE_ENDIAN)
                for (i in 0 until chunk) {
                    inputBuffer.putShort(samples[offset + i])
                }
                val ptsUs = (totalSamplesWritten * 1_000_000L) / sampleRate
                totalSamplesWritten += chunk
                offset += chunk
                codec.queueInputBuffer(inputIndex, 0, chunk * 2, ptsUs, 0)
            }
            drainOutput(endOfStream = false)
        }
    }

    fun finish(): File {
        if (closed) return targetFile
        closed = true
        runCatching {
            val inputIndex = codec.dequeueInputBuffer(10_000)
            if (inputIndex >= 0) {
                val ptsUs = (totalSamplesWritten * 1_000_000L) / sampleRate
                codec.queueInputBuffer(inputIndex, 0, 0, ptsUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
            }
            drainOutput(endOfStream = true)
        }
        runCatching { codec.stop() }
        runCatching { codec.release() }
        runCatching { if (muxerStarted) muxer.stop() }
        runCatching { muxer.release() }
        if (targetFile.exists()) targetFile.delete()
        if (!tempFile.renameTo(targetFile)) {
            tempFile.copyTo(targetFile, overwrite = true)
            tempFile.delete()
        }
        return targetFile
    }

    fun abort() {
        if (closed) return
        closed = true
        runCatching { codec.stop() }
        runCatching { codec.release() }
        runCatching { if (muxerStarted) muxer.stop() }
        runCatching { muxer.release() }
        tempFile.delete()
    }

    private fun drainOutput(endOfStream: Boolean) {
        val info = MediaCodec.BufferInfo()
        while (true) {
            val outIndex = codec.dequeueOutputBuffer(info, if (endOfStream) 10_000 else 0)
            when {
                outIndex == MediaCodec.INFO_TRY_AGAIN_LATER -> if (!endOfStream) return
                outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    if (!muxerStarted) {
                        trackIndex = muxer.addTrack(codec.outputFormat)
                        muxer.start()
                        muxerStarted = true
                    }
                }
                outIndex >= 0 -> {
                    val outBuffer = codec.getOutputBuffer(outIndex)
                    if (outBuffer != null && info.size > 0 && (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0 && muxerStarted) {
                        outBuffer.position(info.offset)
                        outBuffer.limit(info.offset + info.size)
                        muxer.writeSampleData(trackIndex, outBuffer, info)
                    }
                    codec.releaseOutputBuffer(outIndex, false)
                    if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) return
                }
            }
        }
    }
}

/** Decodes `.m4a`, `.aac`, `.opus`, `.ogg`, `.wav` files into 16 kHz mono float samples [-1, 1]. */
object AudioPcmDecoder {
    const val TARGET_SAMPLE_RATE = 16_000

    fun decodeToMono16k(file: File): FloatArray {
        if (file.extension.equals("wav", ignoreCase = true)) {
            return decodeWav(file)
        }
        val extractor = MediaExtractor()
        extractor.setDataSource(file.absolutePath)
        var audioTrack = -1
        var format: MediaFormat? = null
        for (i in 0 until extractor.trackCount) {
            val trackFormat = extractor.getTrackFormat(i)
            val mime = trackFormat.getString(MediaFormat.KEY_MIME).orEmpty()
            if (mime.startsWith("audio/")) {
                audioTrack = i
                format = trackFormat
                break
            }
        }
        require(audioTrack >= 0 && format != null) { "No audio track in ${file.name}" }
        extractor.selectTrack(audioTrack)

        val mime = format.getString(MediaFormat.KEY_MIME)!!
        var sourceRate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
        var channels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
        val codec = MediaCodec.createDecoderByType(mime)
        codec.configure(format, null, null, 0)
        codec.start()

        val monoSamples = ArrayList<Float>(sourceRate * 10)
        val info = MediaCodec.BufferInfo()
        var sawInputEos = false
        var sawOutputEos = false
        try {
            while (!sawOutputEos) {
                if (!sawInputEos) {
                    val inIdx = codec.dequeueInputBuffer(10_000)
                    if (inIdx >= 0) {
                        val buf = codec.getInputBuffer(inIdx)!!
                        val read = extractor.readSampleData(buf, 0)
                        if (read < 0) {
                            codec.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            sawInputEos = true
                        } else {
                            codec.queueInputBuffer(inIdx, 0, read, extractor.sampleTime, 0)
                            extractor.advance()
                        }
                    }
                }
                val outIdx = codec.dequeueOutputBuffer(info, 10_000)
                when {
                    outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        val outFmt = codec.outputFormat
                        if (outFmt.containsKey(MediaFormat.KEY_SAMPLE_RATE)) sourceRate = outFmt.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                        if (outFmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) channels = outFmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                    }
                    outIdx >= 0 -> {
                        val outBuf = codec.getOutputBuffer(outIdx)
                        if (outBuf != null && info.size > 0) {
                            outBuf.position(info.offset)
                            outBuf.limit(info.offset + info.size)
                            outBuf.order(ByteOrder.LITTLE_ENDIAN)
                            val shortCount = info.size / 2
                            val ch = channels.coerceAtLeast(1)
                            var idx = 0
                            while (idx + ch <= shortCount) {
                                var sum = 0f
                                for (c in 0 until ch) sum += outBuf.getShort() / 32768f
                                monoSamples.add(sum / ch)
                                idx += ch
                            }
                        }
                        codec.releaseOutputBuffer(outIdx, false)
                        if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                            sawOutputEos = true
                        }
                    }
                }
            }
        } finally {
            runCatching { codec.stop() }
            runCatching { codec.release() }
            runCatching { extractor.release() }
        }
        val raw = FloatArray(monoSamples.size) { monoSamples[it] }
        return resampleLinear(raw, sourceRate, TARGET_SAMPLE_RATE)
    }

    internal fun resampleLinear(input: FloatArray, fromRate: Int, toRate: Int): FloatArray {
        if (input.isEmpty() || fromRate <= 0 || fromRate == toRate) return input
        val outLen = ((input.size.toDouble() * toRate) / fromRate).toInt().coerceAtLeast(1)
        val out = FloatArray(outLen)
        val ratio = (input.size - 1).toDouble() / (outLen - 1).coerceAtLeast(1)
        for (i in 0 until outLen) {
            val pos = i * ratio
            val lo = pos.toInt().coerceIn(0, input.lastIndex)
            val hi = (lo + 1).coerceAtMost(input.lastIndex)
            val frac = (pos - lo).toFloat()
            out[i] = input[lo] * (1f - frac) + input[hi] * frac
        }
        return out
    }

    private fun decodeWav(file: File): FloatArray {
        val bytes = file.readBytes()
        if (bytes.size < 44) return FloatArray(0)
        val bb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        val channels = bb.getShort(22).toInt().coerceAtLeast(1)
        val sampleRate = bb.getInt(24).coerceAtLeast(8_000)
        var pos = 12
        var dataOffset = 44
        var dataSize = bytes.size - 44
        while (pos + 8 <= bytes.size) {
            val id = String(bytes, pos, 4, Charsets.US_ASCII)
            val chunkSize = bb.getInt(pos + 4)
            if (id == "data") {
                dataOffset = pos + 8
                dataSize = min(chunkSize, bytes.size - dataOffset)
                break
            }
            pos += 8 + chunkSize + (chunkSize and 1)
        }
        val frames = dataSize / (2 * channels)
        val mono = FloatArray(frames)
        for (f in 0 until frames) {
            var sum = 0f
            for (c in 0 until channels) {
                sum += bb.getShort(dataOffset + (f * channels + c) * 2) / 32768f
            }
            mono[f] = sum / channels
        }
        return resampleLinear(mono, sampleRate, TARGET_SAMPLE_RATE)
    }
}

object WaveformGenerator {
    fun computePeaks(samples: FloatArray, buckets: Int = 96): ByteArray {
        if (samples.isEmpty() || buckets <= 0) return ByteArray(0)
        val out = ByteArray(buckets)
        val step = (samples.size.toFloat() / buckets).coerceAtLeast(1f)
        for (b in 0 until buckets) {
            val start = (b * step).toInt().coerceIn(0, samples.lastIndex)
            val end = ((b + 1) * step).toInt().coerceIn(start + 1, samples.size)
            var peak = 0f
            for (i in start until end) {
                val a = abs(samples[i])
                if (a > peak) peak = a
            }
            out[b] = (peak.coerceIn(0f, 1f) * 255f).toInt().toByte()
        }
        return out
    }

    fun rms(samples: ShortArray, count: Int): Float {
        if (count <= 0) return 0f
        var acc = 0.0
        for (i in 0 until count) {
            val v = samples[i] / 32768.0
            acc += v * v
        }
        return sqrt(acc / count).toFloat().coerceIn(0f, 1f)
    }

    fun sha256Hex(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buf = ByteArray(64 * 1024)
            while (true) {
                val read = input.read(buf)
                if (read <= 0) break
                digest.update(buf, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }
}
