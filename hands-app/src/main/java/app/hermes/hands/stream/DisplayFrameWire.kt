package app.hermes.hands.stream

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import java.io.DataInputStream
import java.io.EOFException
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

enum class StreamCodec(val wireName: String) {
    H264("h264"),
    JPEG("jpeg");

    companion object {
        fun parse(raw: String?): StreamCodec = when (raw?.lowercase()) {
            "h264", "avc" -> H264
            "jpeg", "jpg", null, "" -> JPEG
            else -> throw IllegalArgumentException("unsupported_codec")
        }
    }
}

data class StreamConfig(
    val codec: StreamCodec = StreamCodec.JPEG,
    val maxEdge: Int = 768,
    val fps: Int = 5,
    val bitrateKbps: Int = 1_500,
    val jpegQuality: Int = 72,
    val compositeCursor: Boolean = true,
    val dedupeStaticFrames: Boolean = true,
) {
    init {
        require(maxEdge in 128..1920) { "invalid_max_edge" }
        require(fps in 1..30) { "invalid_fps" }
        require(bitrateKbps in 128..12_000) { "invalid_bitrate" }
        require(jpegQuality in 20..95) { "invalid_jpeg_quality" }
    }
}

data class DisplayFramePacket(
    val type: Byte,
    val flags: Int,
    val width: Int,
    val height: Int,
    val displayGeneration: Int,
    val frameId: Long,
    val capturedAtMs: Long,
    val payload: ByteArray,
) {
    companion object {
        const val TYPE_H264: Byte = 1
        const val TYPE_JPEG: Byte = 2
        const val TYPE_EVENT: Byte = 3

        const val FLAG_KEYFRAME: Int = 1 shl 0
        const val FLAG_CURSOR_COMPOSITED: Int = 1 shl 1
        const val FLAG_CODEC_CONFIG: Int = 1 shl 2
        const val MAX_PAYLOAD_BYTES: Int = 4_194_304
        const val HEADER_BYTES: Int = 30
    }
}

class FrameWireWriter(private val out: OutputStream) {
    private val writeLock = Any()

    fun writeHandshake() {
        synchronized(writeLock) {
            FrameWireCodec.writeHandshake(out)
        }
    }

    fun writePacket(packet: DisplayFramePacket) {
        synchronized(writeLock) {
            FrameWireCodec.writePacket(out, packet)
        }
    }
}

object FrameWireCodec {
    private val MAGIC = byteArrayOf(0x48, 0x4C, 0x53, 0x31) // "HLS1"

    fun writeHandshake(out: OutputStream) {
        out.write(MAGIC)
        out.flush()
    }

    fun verifyHandshake(input: InputStream) {
        val got = ByteArray(4)
        DataInputStream(input).readFully(got)
        require(got.contentEquals(MAGIC)) { "Invalid HLS1 stream magic" }
    }

    fun writePacket(out: OutputStream, packet: DisplayFramePacket) {
        require(packet.payload.size in 0..DisplayFramePacket.MAX_PAYLOAD_BYTES) { "Frame exceeds 4 MiB limit" }
        val header = ByteBuffer.allocate(DisplayFramePacket.HEADER_BYTES).order(ByteOrder.BIG_ENDIAN).apply {
            put(packet.type)
            put((packet.flags and 0xFF).toByte())
            putShort(packet.width.toShort())
            putShort(packet.height.toShort())
            putInt(packet.displayGeneration)
            putLong(packet.frameId)
            putLong(packet.capturedAtMs)
            putInt(packet.payload.size)
        }.array()
        out.write(header)
        if (packet.payload.isNotEmpty()) out.write(packet.payload)
        out.flush()
    }

    fun readPacket(input: InputStream): DisplayFramePacket? {
        val dis = DataInputStream(input)
        val header = ByteArray(DisplayFramePacket.HEADER_BYTES)
        try {
            dis.readFully(header)
        } catch (_: EOFException) {
            return null
        }
        val buf = ByteBuffer.wrap(header).order(ByteOrder.BIG_ENDIAN)
        val type = buf.get()
        val flags = buf.get().toInt() and 0xFF
        val width = buf.short.toInt() and 0xFFFF
        val height = buf.short.toInt() and 0xFFFF
        val gen = buf.int
        val frameId = buf.long
        val capturedAtMs = buf.long
        val length = buf.int
        require(length in 0..DisplayFramePacket.MAX_PAYLOAD_BYTES) { "Malformed frame payload length: $length" }
        val payload = ByteArray(length)
        if (length > 0) dis.readFully(payload)
        return DisplayFramePacket(type, flags, width, height, gen, frameId, capturedAtMs, payload)
    }
}

class StaticFrameDeduplicator(
    private val heartbeatMs: Long = 1_000L,
    private val maxHammingDistance: Int = 1,
    private val maxMeanLumaDelta: Int = 3,
) {
    data class FrameSignature(val fallingHash: Long, val risingHash: Long, val meanLuma: Int)

    private var lastSignature: FrameSignature? = null
    private var lastEmitMs = 0L

    @Synchronized fun reset() { lastSignature = null }

    @Synchronized fun shouldEmit(bitmap: Bitmap, nowMs: Long): Boolean {
        val sig = computeSignature(bitmap)
        val prev = lastSignature
        val changed = prev == null ||
            (nowMs - lastEmitMs) >= heartbeatMs ||
            kotlin.math.abs(sig.meanLuma - prev.meanLuma) > maxMeanLumaDelta ||
            java.lang.Long.bitCount(sig.fallingHash xor prev.fallingHash) > maxHammingDistance ||
            java.lang.Long.bitCount(sig.risingHash xor prev.risingHash) > maxHammingDistance
        if (changed) {
            lastSignature = sig
            lastEmitMs = nowMs
            return true
        }
        return false
    }

    companion object {
        fun computeSignature(bitmap: Bitmap): FrameSignature {
            val w = bitmap.width
            val h = bitmap.height
            if (w <= 0 || h <= 0) return FrameSignature(0L, 0L, 0)
            var falling = 0L
            var rising = 0L
            var lumaSum = 0
            var bit = 0
            for (gy in 0 until 8) {
                val py = (((gy * 2 + 1) * h) / 16).coerceAtMost(h - 1)
                var prevLuma = luma(bitmap.getPixel((w / 18).coerceAtMost(w - 1), py))
                lumaSum += prevLuma
                for (gx in 1..8) {
                    val px = (((gx * 2 + 1) * w) / 18).coerceAtMost(w - 1)
                    val nextLuma = luma(bitmap.getPixel(px, py))
                    lumaSum += nextLuma
                    if (prevLuma > nextLuma + 2) falling = falling or (1L shl bit)
                    if (nextLuma > prevLuma + 2) rising = rising or (1L shl bit)
                    prevLuma = nextLuma
                    bit++
                }
            }
            return FrameSignature(falling, rising, lumaSum / 72)
        }

        private fun luma(argb: Int): Int {
            val r = (argb shr 16) and 0xFF
            val g = (argb shr 8) and 0xFF
            val b = argb and 0xFF
            return (r * 77 + g * 150 + b * 29) shr 8
        }
    }
}

object CursorOverlayRenderer {
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#00E5C3")
        style = Paint.Style.FILL
    }
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.BLACK
        style = Paint.Style.STROKE
        strokeWidth = 2.5f
    }

    fun drawReticle(canvas: Canvas, x: Float, y: Float) {
        canvas.drawCircle(x, y, 10f, fill)
        canvas.drawCircle(x, y, 10f, stroke)
    }
}
