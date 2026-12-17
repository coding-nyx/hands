package app.hermes.hands.stream

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.PixelFormat
import android.media.ImageReader
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.os.Bundle
import android.view.Surface
import app.hermes.hands.engine.ShizukuController
import java.io.ByteArrayOutputStream
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.max

/**
 * Hardware-accelerated low-latency H.264 Annex-B (MediaCodec surface mode with OEM fallback)
 * and dirty-deduplicated JPEG frame producer for Display N or Display 0.
 */
class DisplayStreamEncoder(
    private val config: StreamConfig,
    private val sourceWidth: Int,
    private val sourceHeight: Int,
    private val displayGenerationProvider: () -> Int,
    private val cursorProvider: () -> Pair<Float, Float>?,
    private val gateBlockReason: () -> String?,
    private val pumpToSurface: (Surface, Float, Float) -> Int,
    private val fallbackPngCapture: ((Int) -> ByteArray?)? = null,
    private val onPacket: (DisplayFramePacket) -> Unit,
    private val onPaused: (String) -> Unit,
    private val onResumed: () -> Unit,
    private val onTerminalStop: (String) -> Unit = {},
    private val onError: () -> Unit = {},
    private val onTick: () -> Unit = {},
) : AutoCloseable {
    private val closed = AtomicBoolean(false)
    private val forceKeyframe = AtomicBoolean(true)
    private val forceImmediateCapture = AtomicBoolean(true)
    private val frameSequence = AtomicLong(0L)
    private val deduper = StaticFrameDeduplicator(heartbeatMs = 1_000L)
    private val resourceLock = Any()
    private var workerThread: Thread? = null
    private var codec: MediaCodec? = null
    private var inputSurface: Surface? = null
    private var reader: ImageReader? = null
    private var codecConfigBytes: ByteArray = ByteArray(0)

    val encodedWidth: Int
    val encodedHeight: Int

    init {
        val edge = max(sourceWidth, sourceHeight).coerceAtLeast(1)
        val scale = if (edge > config.maxEdge) config.maxEdge.toDouble() / edge.toDouble() else 1.0
        // H.264 macroblocks require even dimensions.
        encodedWidth = ((sourceWidth * scale).toInt().coerceAtLeast(128) and 1.inv())
        encodedHeight = ((sourceHeight * scale).toInt().coerceAtLeast(128) and 1.inv())
    }

    fun start() {
        check(!closed.get() && workerThread == null) { "stream_already_started" }
        if (config.codec == StreamCodec.H264) startH264Loop() else startJpegLoop()
    }

    fun requestKeyFrame() {
        forceKeyframe.set(true)
        forceImmediateCapture.set(true)
        deduper.reset()
    }

    fun notifyInputApplied() {
        forceImmediateCapture.set(true)
    }

    private fun configureAvcEncoder(): Pair<MediaCodec, Surface> {
        var encoder: MediaCodec? = null
        var surface: Surface? = null
        try {
            encoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
            val lowLatencyFormat = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, encodedWidth, encodedHeight).apply {
                setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                setInteger(MediaFormat.KEY_BIT_RATE, config.bitrateKbps * 1_000)
                setInteger(MediaFormat.KEY_FRAME_RATE, config.fps)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2)
                setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0)
                setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
                setInteger(MediaFormat.KEY_PRIORITY, 0)
                setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, 1_000_000L / config.fps)
            }
            val configured = runCatching {
                encoder.configure(lowLatencyFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                true
            }.getOrDefault(false)
            if (!configured) {
                encoder.reset()
                val baselineFormat = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, encodedWidth, encodedHeight).apply {
                    setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                    setInteger(MediaFormat.KEY_BIT_RATE, config.bitrateKbps * 1_000)
                    setInteger(MediaFormat.KEY_FRAME_RATE, config.fps)
                    setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2)
                }
                encoder.configure(baselineFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            }
            surface = encoder.createInputSurface()
            encoder.start()
            return encoder to surface
        } catch (t: Throwable) {
            runCatching { surface?.release() }
            runCatching { encoder?.release() }
            throw t
        }
    }

    private fun isTerminalBlock(reason: String): Boolean = reason == "disarmed" || reason == "unauthorized"

    private fun startH264Loop() {
        val (encoder, surface) = configureAvcEncoder()
        synchronized(resourceLock) {
            codec = encoder
            inputSurface = surface
        }

        workerThread = Thread({
            val info = MediaCodec.BufferInfo()
            val frameIntervalMs = (1_000L / config.fps).coerceAtLeast(33L)
            var lastPumpMs = 0L
            var wasBlocked: String? = null
            var unexpectedFailure = false
            try {
                while (!closed.get()) {
                    onTick()
                    val blocked = gateBlockReason()
                    if (blocked != null) {
                        if (isTerminalBlock(blocked)) {
                            onTerminalStop(blocked)
                            break
                        }
                        if (wasBlocked != blocked) {
                            wasBlocked = blocked
                            onPaused(blocked)
                        }
                        Thread.sleep(80L)
                        continue
                    } else if (wasBlocked != null && wasBlocked != "secure_window") {
                        wasBlocked = null
                        forceKeyframe.set(true)
                        onResumed()
                    }

                    if (forceKeyframe.getAndSet(false)) {
                        val params = Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0) }
                        runCatching { encoder.setParameters(params) }
                    }

                    val now = System.currentTimeMillis()
                    if (forceImmediateCapture.getAndSet(false) || (now - lastPumpMs) >= frameIntervalMs) {
                        val cursor = if (config.compositeCursor) cursorProvider() else null
                        val captureStatus = pumpToSurface(surface, cursor?.first ?: -1f, cursor?.second ?: -1f)
                        if (captureStatus == ShizukuController.CAPTURE_SECURE_WINDOW) {
                            if (wasBlocked != "secure_window") {
                                wasBlocked = "secure_window"
                                onPaused("secure_window")
                            }
                            lastPumpMs = now
                            Thread.sleep(80L)
                            continue
                        } else if (captureStatus == ShizukuController.CAPTURE_OK) {
                            if (wasBlocked == "secure_window") {
                                wasBlocked = null
                                forceKeyframe.set(true)
                                onResumed()
                            }
                        } else if (fallbackPngCapture != null) {
                            if (pumpFallbackPngToSurface(surface, cursor) && wasBlocked == "secure_window") {
                                wasBlocked = null
                                forceKeyframe.set(true)
                                onResumed()
                            }
                        }
                        lastPumpMs = now
                    }

                    val outIndex = encoder.dequeueOutputBuffer(info, 25_000L)
                    if (outIndex >= 0) {
                        try {
                            val buf = encoder.getOutputBuffer(outIndex)
                            if (buf != null && info.size > 0) {
                                buf.position(info.offset)
                                buf.limit(info.offset + info.size)
                                val raw = ByteArray(info.size)
                                buf.get(raw)
                                if ((info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) {
                                    codecConfigBytes = raw
                                } else {
                                    val isKey = (info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0
                                    val payload = if (isKey && codecConfigBytes.isNotEmpty()) codecConfigBytes + raw else raw
                                    var flags = if (isKey) DisplayFramePacket.FLAG_KEYFRAME else 0
                                    if (config.compositeCursor && cursorProvider() != null) {
                                        flags = flags or DisplayFramePacket.FLAG_CURSOR_COMPOSITED
                                    }
                                    onPacket(
                                        DisplayFramePacket(
                                            type = DisplayFramePacket.TYPE_H264,
                                            flags = flags,
                                            width = encodedWidth,
                                            height = encodedHeight,
                                            displayGeneration = displayGenerationProvider(),
                                            frameId = frameSequence.incrementAndGet(),
                                            capturedAtMs = System.currentTimeMillis(),
                                            payload = payload,
                                        )
                                    )
                                }
                            }
                        } finally {
                            encoder.releaseOutputBuffer(outIndex, false)
                        }
                    }
                }
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            } catch (_: Throwable) {
                if (!closed.get()) unexpectedFailure = true
            } finally {
                releaseResources()
                if (unexpectedFailure) onError()
            }
        }, "hands-stream-h264").apply { isDaemon = true; start() }
    }

    private fun startJpegLoop() {
        val imgReader = runCatching {
            ImageReader.newInstance(
                encodedWidth,
                encodedHeight,
                PixelFormat.RGBA_8888,
                2,
                android.hardware.HardwareBuffer.USAGE_CPU_READ_OFTEN or android.hardware.HardwareBuffer.USAGE_GPU_COLOR_OUTPUT,
            )
        }.getOrElse {
            ImageReader.newInstance(encodedWidth, encodedHeight, PixelFormat.RGBA_8888, 2)
        }
        val surface = imgReader.surface
        synchronized(resourceLock) {
            reader = imgReader
            inputSurface = surface
        }

        workerThread = Thread({
            val frameIntervalMs = (1_000L / config.fps).coerceAtLeast(50L)
            var wasBlocked: String? = null
            var unexpectedFailure = false
            try {
                while (!closed.get()) {
                    val loopStart = System.currentTimeMillis()
                    onTick()
                    val blocked = gateBlockReason()
                    if (blocked != null) {
                        if (isTerminalBlock(blocked)) {
                            onTerminalStop(blocked)
                            break
                        }
                        if (wasBlocked != blocked) {
                            wasBlocked = blocked
                            onPaused(blocked)
                        }
                        Thread.sleep(100L)
                        continue
                    } else if (wasBlocked != null && wasBlocked != "secure_window") {
                        wasBlocked = null
                        deduper.reset()
                        onResumed()
                    }

                    val cursor = if (config.compositeCursor) cursorProvider() else null
                    val (captureStatus, bitmap) = acquireBitmapFrame(imgReader, surface, cursor)
                    if (captureStatus == ShizukuController.CAPTURE_SECURE_WINDOW) {
                        bitmap?.recycle()
                        if (wasBlocked != "secure_window") {
                            wasBlocked = "secure_window"
                            onPaused("secure_window")
                        }
                        Thread.sleep(100L)
                        continue
                    }
                    if (bitmap != null) {
                        if (wasBlocked == "secure_window") {
                            wasBlocked = null
                            deduper.reset()
                            onResumed()
                        }
                        try {
                            val now = System.currentTimeMillis()
                            val force = forceImmediateCapture.getAndSet(false) || forceKeyframe.getAndSet(false)
                            if (force || !config.dedupeStaticFrames || deduper.shouldEmit(bitmap, now)) {
                                val jpeg = ByteArrayOutputStream().use { bos ->
                                    bitmap.compress(Bitmap.CompressFormat.JPEG, config.jpegQuality, bos)
                                    bos.toByteArray()
                                }
                                var flags = DisplayFramePacket.FLAG_KEYFRAME
                                if (cursor != null) flags = flags or DisplayFramePacket.FLAG_CURSOR_COMPOSITED
                                onPacket(
                                    DisplayFramePacket(
                                        type = DisplayFramePacket.TYPE_JPEG,
                                        flags = flags,
                                        width = bitmap.width,
                                        height = bitmap.height,
                                        displayGeneration = displayGenerationProvider(),
                                        frameId = frameSequence.incrementAndGet(),
                                        capturedAtMs = now,
                                        payload = jpeg,
                                    )
                                )
                            }
                        } finally {
                            bitmap.recycle()
                        }
                    }

                    val elapsed = System.currentTimeMillis() - loopStart
                    val sleepMs = (frameIntervalMs - elapsed).coerceAtLeast(10L)
                    if (!forceImmediateCapture.get()) Thread.sleep(sleepMs)
                }
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            } catch (_: Throwable) {
                if (!closed.get()) unexpectedFailure = true
            } finally {
                releaseResources()
                if (unexpectedFailure) onError()
            }
        }, "hands-stream-jpeg").apply { isDaemon = true; start() }
    }

    private fun pumpFallbackPngToSurface(surface: Surface, cursor: Pair<Float, Float>?): Boolean = runCatching {
        val png = fallbackPngCapture?.invoke(config.maxEdge) ?: return@runCatching false
        val decoded = BitmapFactory.decodeByteArray(png, 0, png.size) ?: return@runCatching false
        try {
            val canvas = surface.lockCanvas(null)
            try {
                val dst = android.graphics.Rect(0, 0, canvas.width, canvas.height)
                canvas.drawBitmap(decoded, null, dst, null)
                if (cursor != null && sourceWidth > 0 && sourceHeight > 0) {
                    val sx = cursor.first * canvas.width / sourceWidth
                    val sy = cursor.second * canvas.height / sourceHeight
                    CursorOverlayRenderer.drawReticle(canvas, sx, sy)
                }
            } finally {
                surface.unlockCanvasAndPost(canvas)
            }
            true
        } finally {
            decoded.recycle()
        }
    }.getOrDefault(false)

    private fun acquireBitmapFrame(imgReader: ImageReader, surface: Surface, cursor: Pair<Float, Float>?): Pair<Int, Bitmap?> {
        val captureStatus = pumpToSurface(surface, cursor?.first ?: -1f, cursor?.second ?: -1f)
        if (captureStatus == ShizukuController.CAPTURE_SECURE_WINDOW) {
            return ShizukuController.CAPTURE_SECURE_WINDOW to null
        }
        if (captureStatus != ShizukuController.CAPTURE_OK && fallbackPngCapture != null) {
            val png = fallbackPngCapture.invoke(config.maxEdge) ?: return ShizukuController.CAPTURE_FAILED to null
            val rawDecoded = BitmapFactory.decodeByteArray(png, 0, png.size) ?: return ShizukuController.CAPTURE_FAILED to null
            val decoded = try {
                rawDecoded.copy(Bitmap.Config.ARGB_8888, true)
            } finally {
                rawDecoded.recycle()
            } ?: return ShizukuController.CAPTURE_FAILED to null
            if (cursor != null && sourceWidth > 0 && sourceHeight > 0) {
                val sx = cursor.first * decoded.width / sourceWidth
                val sy = cursor.second * decoded.height / sourceHeight
                CursorOverlayRenderer.drawReticle(Canvas(decoded), sx, sy)
            }
            return ShizukuController.CAPTURE_OK to decoded
        }
        val image = imgReader.acquireLatestImage() ?: return ShizukuController.CAPTURE_FAILED to null
        try {
            val plane = image.planes[0]
            val pixelStride = plane.pixelStride
            val rowStride = plane.rowStride
            val rowPadding = rowStride - pixelStride * image.width
            val padded = Bitmap.createBitmap(
                image.width + (rowPadding / pixelStride).coerceAtLeast(0),
                image.height,
                Bitmap.Config.ARGB_8888,
            )
            padded.copyPixelsFromBuffer(plane.buffer)
            val cropped = if (padded.width == image.width) padded else {
                Bitmap.createBitmap(padded, 0, 0, image.width, image.height).also { padded.recycle() }
            }
            return ShizukuController.CAPTURE_OK to cropped
        } finally {
            image.close()
        }
    }

    private fun releaseResources() = synchronized(resourceLock) {
        runCatching { codec?.stop() }
        runCatching { codec?.release() }
        codec = null
        runCatching { inputSurface?.release() }
        inputSurface = null
        runCatching { reader?.close() }
        reader = null
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        val thread = workerThread
        workerThread = null
        if (thread != null && thread !== Thread.currentThread()) {
            thread.interrupt()
            runCatching { thread.join(1_500L) }
        }
        releaseResources()
    }
}
