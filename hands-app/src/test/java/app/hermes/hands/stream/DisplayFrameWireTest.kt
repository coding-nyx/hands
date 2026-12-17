package app.hermes.hands.stream

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], application = android.app.Application::class, manifest = Config.NONE)
class DisplayFrameWireTest {
    @Test
    fun roundTripsHandshakeAnd30ByteFrameHeaderDeterministically() {
        val out = ByteArrayOutputStream()
        FrameWireCodec.writeHandshake(out)
        val packet = DisplayFramePacket(
            type = DisplayFramePacket.TYPE_H264,
            flags = DisplayFramePacket.FLAG_KEYFRAME or DisplayFramePacket.FLAG_CURSOR_COMPOSITED,
            width = 720,
            height = 1280,
            displayGeneration = 3,
            frameId = 42L,
            capturedAtMs = 1_765_972_000_123L,
            payload = byteArrayOf(0x00, 0x00, 0x00, 0x01, 0x65),
        )
        FrameWireCodec.writePacket(out, packet)

        val raw = out.toByteArray()
        assertEquals(4 + 30 + 5, raw.size)

        val input = ByteArrayInputStream(raw)
        FrameWireCodec.verifyHandshake(input)
        val decoded = checkNotNull(FrameWireCodec.readPacket(input))
        assertEquals(DisplayFramePacket.TYPE_H264, decoded.type)
        assertEquals(DisplayFramePacket.FLAG_KEYFRAME or DisplayFramePacket.FLAG_CURSOR_COMPOSITED, decoded.flags)
        assertEquals(720, decoded.width)
        assertEquals(1280, decoded.height)
        assertEquals(3, decoded.displayGeneration)
        assertEquals(42L, decoded.frameId)
        assertEquals(1_765_972_000_123L, decoded.capturedAtMs)
        assertArrayEquals(byteArrayOf(0x00, 0x00, 0x00, 0x01, 0x65), decoded.payload)
        assertNull(FrameWireCodec.readPacket(input))
    }

    @Test
    fun perceptualHasherSuppressesIdenticalFramesUntilHeartbeatAndDetectsUiChange() {
        val deduper = StaticFrameDeduplicator(heartbeatMs = 1_000L, maxHammingDistance = 1)
        val bmpA = Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.BLACK) }
        val bmpB = Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888).apply {
            eraseColor(Color.BLACK)
            for (y in 0 until 64) for (x in 32 until 64) setPixel(x, y, Color.WHITE)
        }

        assertTrue("First frame always emits", deduper.shouldEmit(bmpA, nowMs = 100L))
        assertFalse("Identical frame within heartbeat is skipped", deduper.shouldEmit(bmpA, nowMs = 300L))
        assertTrue("Identical frame after heartbeat emits keepalive", deduper.shouldEmit(bmpA, nowMs = 1_150L))
        assertTrue("Distinct UI frame emits immediately", deduper.shouldEmit(bmpB, nowMs = 1_200L))
    }

    @Test
    fun streamConfigValidatesBoundsAndCursorOverlayDrawsReticle() {
        val config = StreamConfig(codec = StreamCodec.parse("h264"), maxEdge = 1080, fps = 10, bitrateKbps = 1800)
        assertEquals(StreamCodec.H264, config.codec)
        assertThrows(IllegalArgumentException::class.java) { StreamConfig(fps = 60) }
        assertThrows(IllegalArgumentException::class.java) { StreamCodec.parse("vp99") }

        val bmp = Bitmap.createBitmap(32, 32, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.BLACK) }
        CursorOverlayRenderer.drawReticle(Canvas(bmp), 16f, 16f)
        assertNotEquals(Color.BLACK, bmp.getPixel(16, 16))
    }
}
