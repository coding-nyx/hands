package app.hermes.hands.stream

import android.content.Context
import android.os.SystemClock
import android.view.WindowManager
import app.hermes.companion.device.CompanionAccessibilityService
import app.hermes.companion.device.DevicePrivacy
import app.hermes.companion.domain.DeviceLanePolicy
import app.hermes.hands.ClientTokens
import app.hermes.hands.HandsRuntime
import app.hermes.hands.engine.ShizukuController
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStream
import java.io.InputStreamReader
import java.io.OutputStream
import java.net.Socket
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

class StreamActionFence(
    private val elapsedClock: () -> Long = SystemClock::elapsedRealtime,
    private val wallClock: () -> Long = System::currentTimeMillis,
    private val pointerQuietPeriodMs: Long = 400L,
    private val onEmergencyRelease: () -> Unit = {},
) {
    private val generation = AtomicInteger(1)
    private val quietUntilMs = AtomicLong(0L)

    val currentGeneration: Int get() = generation.get()

    fun updateDisplayGeneration(next: Int) {
        generation.set(next)
    }

    fun bumpDisplayGeneration(): Int = generation.incrementAndGet()

    fun recordPhysicalOperatorTouch() {
        quietUntilMs.set(elapsedClock() + pointerQuietPeriodMs)
        onEmergencyRelease()
    }

    fun checkCommandAllowed(
        expectedGeneration: Int?,
        frameCapturedAtMs: Long?,
        maxFrameAgeMs: Long = 2_500L,
    ): String? {
        if (elapsedClock() < quietUntilMs.get()) {
            onEmergencyRelease()
            return "user_interrupt"
        }
        if (expectedGeneration != null && expectedGeneration != generation.get()) {
            onEmergencyRelease()
            return "stale_generation"
        }
        if (frameCapturedAtMs != null && maxFrameAgeMs > 0L) {
            val age = wallClock() - frameCapturedAtMs
            if (age > maxFrameAgeMs) {
                onEmergencyRelease()
                return "stale_frame"
            }
        }
        return null
    }
}

class StreamSafetyGate(
    private val isArmed: () -> Boolean,
    private val isPrivacyActive: () -> Boolean,
    private val isPairingProtected: () -> Boolean,
    private val foregroundPackage: () -> String?,
    private val protectedPackages: () -> Set<String>,
    private val isDisplayLockedOrOff: () -> Boolean = { false },
    private val requireKnownForeground: () -> Boolean = { false },
) {
    fun blockReason(): String? {
        if (!isArmed()) return "disarmed"
        if (isPairingProtected()) return "pairing_active"
        if (isPrivacyActive()) return "privacy_active"
        if (isDisplayLockedOrOff()) return "screen_locked"
        val fg = foregroundPackage()
        if (fg.isNullOrBlank()) {
            return if (requireKnownForeground()) "screen_unavailable" else null
        }
        if (DeviceLanePolicy.isProtected(fg, protectedPackages())) return "protected_package"
        return null
    }
}

object DuplexControlProcessor {
    fun processLines(
        input: InputStream,
        output: OutputStream,
        fence: StreamActionFence,
        safetyGate: StreamSafetyGate,
        onCursorUpdate: (Float, Float) -> Unit,
        onRequestKeyframe: () -> Unit,
        dispatchAction: (String, JSONObject) -> JSONObject,
        writer: FrameWireWriter = FrameWireWriter(output),
    ) {
        val reader = BufferedReader(InputStreamReader(input, Charsets.UTF_8))
        while (true) {
            val line = reader.readLine() ?: break
            if (line.isBlank()) continue
            if (line.length > 16_384) {
                writeEvent(writer, fence.currentGeneration, JSONObject().put("op", "input.nack").put("reason", "oversized_control_frame"))
                continue
            }
            val cmd = runCatching { JSONObject(line) }.getOrNull()
            if (cmd == null) {
                writeEvent(writer, fence.currentGeneration, JSONObject().put("op", "input.nack").put("reason", "invalid_json"))
                continue
            }
            val op = cmd.optString("op")
            val cmdId = cmd.optString("cmd_id")

            // Enforce terminal authorization / lease revocation even before stream.ping / stream.keyframe.
            val gateBlock = safetyGate.blockReason()
            if (gateBlock == "disarmed" || gateBlock == "unauthorized") {
                writeEvent(
                    writer,
                    fence.currentGeneration,
                    JSONObject()
                        .put("op", "stream.closed")
                        .put("cmd_id", cmdId)
                        .put("reason", gateBlock)
                        .put("display_generation", fence.currentGeneration),
                )
                break
            }

            if (op == "stream.ping") {
                writeEvent(writer, fence.currentGeneration, JSONObject().put("op", "stream.pong").put("cmd_id", cmdId))
                continue
            }
            if (op == "stream.keyframe") {
                onRequestKeyframe()
                writeEvent(writer, fence.currentGeneration, JSONObject().put("op", "stream.keyframe_ack").put("cmd_id", cmdId))
                continue
            }

            if (gateBlock != null) {
                writeEvent(
                    writer,
                    fence.currentGeneration,
                    JSONObject()
                        .put("op", "input.nack")
                        .put("cmd_id", cmdId)
                        .put("reason", gateBlock)
                        .put("display_generation", fence.currentGeneration),
                )
                continue
            }

            val isCancelTouch = op == "input.touch" && cmd.optString("phase") == "cancel"
            if (!isCancelTouch) {
                val expectedGen = if (cmd.has("display_generation")) cmd.optInt("display_generation") else null
                val capturedMs = if (cmd.has("frame_captured_at_ms")) cmd.optLong("frame_captured_at_ms") else null
                val maxAge = cmd.optLong("max_frame_age_ms", 2_500L)
                val fenceBlock = fence.checkCommandAllowed(expectedGen, capturedMs, maxAge)
                if (fenceBlock != null) {
                    writeEvent(
                        writer,
                        fence.currentGeneration,
                        JSONObject()
                            .put("op", "input.nack")
                            .put("cmd_id", cmdId)
                            .put("reason", fenceBlock)
                            .put("display_generation", fence.currentGeneration),
                    )
                    continue
                }
            }

            val mappedResult = runCatching { mapControlToDeviceAction(op, cmd, onCursorUpdate) }
            if (mappedResult.isFailure) {
                writeEvent(
                    writer,
                    fence.currentGeneration,
                    JSONObject().put("op", "input.nack").put("cmd_id", cmdId).put("reason", "bad_args"),
                )
                continue
            }
            val mapped = mappedResult.getOrNull()
            if (mapped == null) {
                writeEvent(
                    writer,
                    fence.currentGeneration,
                    JSONObject().put("op", "input.nack").put("cmd_id", cmdId).put("reason", "unsupported_op"),
                )
                continue
            }

            val startedNs = System.nanoTime()
            val reply = runCatching { dispatchAction(mapped.first, mapped.second) }
                .getOrElse { err -> JSONObject().put("ok", false).put("error", JSONObject().put("code", err.message ?: "execution_failed")) }
            val execMs = (System.nanoTime() - startedNs) / 1_000_000.0

            if (reply.optBoolean("ok")) {
                writeEvent(
                    writer,
                    fence.currentGeneration,
                    JSONObject()
                        .put("op", "input.ack")
                        .put("cmd_id", cmdId)
                        .put("exec_ms", execMs)
                        .put("display_generation", fence.currentGeneration),
                )
            } else {
                val code = reply.optJSONObject("error")?.optString("code").orEmpty().ifBlank { "action_failed" }
                writeEvent(
                    writer,
                    fence.currentGeneration,
                    JSONObject()
                        .put("op", "input.nack")
                        .put("cmd_id", cmdId)
                        .put("reason", code)
                        .put("display_generation", fence.currentGeneration),
                )
            }
        }
    }

    private fun mapControlToDeviceAction(
        op: String,
        cmd: JSONObject,
        onCursorUpdate: (Float, Float) -> Unit,
    ): Pair<String, JSONObject>? = when (op) {
        "input.tap" -> {
            val x = cmd.getDouble("x")
            val y = cmd.getDouble("y")
            require(x.isFinite() && y.isFinite())
            onCursorUpdate(x.toFloat(), y.toFloat())
            "device.click" to JSONObject().put("x", x).put("y", y)
        }
        "input.touch" -> {
            val phase = cmd.getString("phase")
            val args = JSONObject().put("phase", phase)
            if (phase != "cancel") {
                val x = cmd.getDouble("x")
                val y = cmd.getDouble("y")
                require(x.isFinite() && y.isFinite())
                onCursorUpdate(x.toFloat(), y.toFloat())
                args.put("x", x).put("y", y)
            }
            "device.touch" to args
        }
        "input.swipe" -> {
            val x1 = cmd.getDouble("x1")
            val y1 = cmd.getDouble("y1")
            val x2 = cmd.getDouble("x2")
            val y2 = cmd.getDouble("y2")
            require(x1.isFinite() && y1.isFinite() && x2.isFinite() && y2.isFinite())
            onCursorUpdate(x2.toFloat(), y2.toFloat())
            "device.swipe" to JSONObject()
                .put("x1", x1)
                .put("y1", y1)
                .put("x2", x2)
                .put("y2", y2)
                .put("duration_ms", cmd.optInt("duration_ms", 300))
        }
        "input.scroll" -> "device.scroll" to JSONObject().put("direction", cmd.getString("direction"))
        "input.type" -> "device.type" to JSONObject().put("text", cmd.getString("text"))
        "input.press" -> "device.press" to JSONObject().put("key", cmd.getString("key"))
        else -> null
    }

    internal fun writeEvent(writer: FrameWireWriter, displayGeneration: Int, event: JSONObject) {
        val bytes = event.toString().toByteArray(Charsets.UTF_8)
        writer.writePacket(
            DisplayFramePacket(
                type = DisplayFramePacket.TYPE_EVENT,
                flags = 0,
                width = 0,
                height = 0,
                displayGeneration = displayGeneration,
                frameId = 0L,
                capturedAtMs = System.currentTimeMillis(),
                payload = bytes,
            ),
        )
    }
}

/**
 * Owns at most one lease-bound duplex /v1/stream session on the phone.
 */
class HandsStreamController(
    private val context: Context,
    private val runtime: HandsRuntime,
) {
    private data class ActiveSession(
        val clientId: String,
        val controllerId: String,
        val leaseId: String,
        val config: StreamConfig,
        val socket: Socket?,
        val encoder: DisplayStreamEncoder?,
    )

    private val lock = Any()
    private val active = AtomicReference<ActiveSession?>(null)
    private val lastCursor = AtomicReference<Pair<Float, Float>?>(null)
    private var preparedConfig = StreamConfig()

    val fence = StreamActionFence(
        onEmergencyRelease = {
            runCatching {
                val disp = runtime.state.value.displayId.takeIf { it > 0 } ?: 0
                if (runtime.shizuku.status.value.bound) {
                    runtime.shizuku.execute("device.touch", JSONObject().put("phase", "cancel"), disp)
                }
            }
        },
    )

    fun bumpDisplayGeneration(): Int = fence.bumpDisplayGeneration()

    fun statusJson(): JSONObject {
        val current = active.get()
        val cfg = current?.config ?: preparedConfig
        return JSONObject()
            .put("streaming", current?.socket != null)
            .put("prepared", current != null)
            .put("codec", cfg.codec.wireName)
            .put("fps", cfg.fps)
            .put("max_edge", cfg.maxEdge)
            .put("bitrate_kbps", cfg.bitrateKbps)
            .put("composite_cursor", cfg.compositeCursor)
            .put("dedupe_static_frames", cfg.dedupeStaticFrames)
            .put("display_generation", fence.currentGeneration)
            .put("stream_path", "/v1/stream")
    }

    fun prepare(clientId: String, controllerId: String, leaseId: String, args: JSONObject): JSONObject = synchronized(lock) {
        stop()
        val config = StreamConfig(
            codec = StreamCodec.parse(args.optString("codec", "jpeg")),
            maxEdge = args.optInt("max_edge", 768),
            fps = args.optInt("fps", 5),
            bitrateKbps = args.optInt("bitrate_kbps", 1_500),
            jpegQuality = args.optInt("jpeg_quality", 72),
            compositeCursor = args.optBoolean("composite_cursor", true),
            dedupeStaticFrames = args.optBoolean("dedupe_static_frames", true),
        )
        preparedConfig = config
        active.set(ActiveSession(clientId, controllerId, leaseId, config, socket = null, encoder = null))
        statusJson()
    }

    fun stopIfOwner(clientId: String? = null, leaseId: String? = null) = synchronized(lock) {
        val current = active.get() ?: return@synchronized
        val matchesClient = clientId != null && current.clientId == clientId
        val matchesLease = leaseId != null && current.leaseId == leaseId
        if (matchesClient || matchesLease) {
            stop()
        }
    }

    fun stop() = synchronized(lock) {
        val prev = active.getAndSet(null)
        lastCursor.set(null)
        runCatching { prev?.encoder?.close() }
        runCatching { prev?.socket?.close() }
        runtime.updateStreamUiState(streaming = false, summary = null)
    }

    fun handleHttpStream(
        client: ClientTokens.Client,
        query: Map<String, String>,
        input: InputStream,
        socket: Socket,
    ) {
        val leaseId = query["lease_id"].orEmpty()
        val controllerId = query["controller_id"].orEmpty().ifBlank { "stream-client" }
        if (!runtime.verifyStreamPermit(client, controllerId, leaseId)) {
            val body = JSONObject().put("ok", false).put("error", JSONObject().put("code", "disarmed").put("message", "Active controller lease required for /v1/stream")).toString().toByteArray(Charsets.UTF_8)
            val headers = "HTTP/1.1 403 Forbidden\r\nContent-Type: application/json; charset=utf-8\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n"
            socket.getOutputStream().apply { write(headers.toByteArray(Charsets.US_ASCII)); write(body); flush() }
            return
        }

        val config = try {
            val base = active.get()?.config ?: preparedConfig
            StreamConfig(
                codec = query["codec"]?.let(StreamCodec::parse) ?: base.codec,
                maxEdge = query["max_edge"]?.toIntOrNull() ?: base.maxEdge,
                fps = query["fps"]?.toIntOrNull() ?: base.fps,
                bitrateKbps = query["bitrate_kbps"]?.toIntOrNull() ?: base.bitrateKbps,
                jpegQuality = query["jpeg_quality"]?.toIntOrNull() ?: base.jpegQuality,
                compositeCursor = query["composite_cursor"]?.toBooleanStrictOrNull() ?: base.compositeCursor,
                dedupeStaticFrames = query["dedupe_static_frames"]?.toBooleanStrictOrNull() ?: base.dedupeStaticFrames,
            )
        } catch (_: Exception) {
            val body = JSONObject().put("ok", false).put("error", JSONObject().put("code", "bad_args").put("message", "Invalid stream parameters")).toString().toByteArray(Charsets.UTF_8)
            val headers = "HTTP/1.1 400 Bad Request\r\nContent-Type: application/json; charset=utf-8\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n"
            socket.getOutputStream().apply { write(headers.toByteArray(Charsets.US_ASCII)); write(body); flush() }
            return
        }

        val initialDims = resolveSourceDimensions()
        val (srcW, srcH) = initialDims
        val out = socket.getOutputStream()
        val writer = FrameWireWriter(out)
        val headers = "HTTP/1.1 200 OK\r\nContent-Type: application/vnd.hands.stream-v1\r\nCache-Control: no-store\r\nConnection: close\r\n\r\n"
        out.write(headers.toByteArray(Charsets.US_ASCII))
        writer.writeHandshake()

        val safetyGate = StreamSafetyGate(
            isArmed = { runtime.verifyStreamPermit(client, controllerId, leaseId) },
            isPrivacyActive = { DevicePrivacy.active },
            isPairingProtected = { runtime.isPairingProtected() },
            foregroundPackage = { runtime.currentStreamForegroundPackage() },
            protectedPackages = { runtime.state.value.protectedPackages + context.packageName },
            isDisplayLockedOrOff = { runtime.isStreamDisplayLockedOrOff() },
            requireKnownForeground = { runtime.effectiveStreamDisplayId() == 0 },
        )

        var lastForeground: String? = runtime.currentStreamForegroundPackage()
        var lastDims = initialDims
        lateinit var encoder: DisplayStreamEncoder
        encoder = DisplayStreamEncoder(
            config = config,
            sourceWidth = srcW,
            sourceHeight = srcH,
            displayGenerationProvider = { fence.currentGeneration },
            cursorProvider = { lastCursor.get() },
            gateBlockReason = safetyGate::blockReason,
            pumpToSurface = { surface, cx, cy ->
                val disp = runtime.effectiveStreamDisplayId()
                if (disp >= 0 && runtime.shizuku.status.value.bound) {
                    runtime.shizuku.captureDisplayToSurface(disp, surface, cx, cy)
                } else {
                    ShizukuController.CAPTURE_FAILED
                }
            },
            fallbackPngCapture = { maxEdge ->
                if (runtime.effectiveStreamDisplayId() == 0 && !runtime.shizuku.status.value.bound) {
                    CompanionAccessibilityService.instance?.screenshotPng(maxEdge)?.bytes
                } else {
                    null
                }
            },
            onPacket = { packet -> writer.writePacket(packet) },
            onPaused = { reason ->
                DuplexControlProcessor.writeEvent(writer, fence.currentGeneration, JSONObject().put("op", "stream.paused").put("reason", reason))
            },
            onResumed = {
                DuplexControlProcessor.writeEvent(writer, fence.currentGeneration, JSONObject().put("op", "stream.resumed"))
            },
            onTerminalStop = { reason ->
                runCatching {
                    DuplexControlProcessor.writeEvent(writer, fence.currentGeneration, JSONObject().put("op", "stream.closed").put("reason", reason))
                }
                runCatching { socket.close() }
            },
            onError = {
                runCatching { socket.close() }
            },
            onTick = {
                val fg = runtime.currentStreamForegroundPackage()
                if (!fg.isNullOrBlank() && lastForeground != null && fg != lastForeground) {
                    fence.bumpDisplayGeneration()
                }
                if (!fg.isNullOrBlank()) lastForeground = fg

                val curDims = resolveSourceDimensions()
                if (curDims != lastDims) {
                    lastDims = curDims
                    fence.bumpDisplayGeneration()
                    runCatching {
                        DuplexControlProcessor.writeEvent(
                            writer,
                            fence.currentGeneration,
                            JSONObject()
                                .put("op", "stream.meta")
                                .put("codec", config.codec.wireName)
                                .put("width", encoder.encodedWidth)
                                .put("height", encoder.encodedHeight)
                                .put("source_width", curDims.first)
                                .put("source_height", curDims.second)
                                .put("display_generation", fence.currentGeneration),
                        )
                    }
                }
            },
        )

        synchronized(lock) {
            stop()
            active.set(ActiveSession(client.id, controllerId, leaseId, config, socket, encoder))
            val codecLabel = if (config.codec == StreamCodec.H264) "H.264" else "JPEG"
            runtime.updateStreamUiState(
                streaming = true,
                summary = "$codecLabel · ${config.fps} fps · ${encoder.encodedWidth}×${encoder.encodedHeight}",
            )
        }

        DuplexControlProcessor.writeEvent(
            writer,
            fence.currentGeneration,
            JSONObject()
                .put("op", "stream.meta")
                .put("codec", config.codec.wireName)
                .put("width", encoder.encodedWidth)
                .put("height", encoder.encodedHeight)
                .put("source_width", srcW)
                .put("source_height", srcH)
                .put("display_generation", fence.currentGeneration),
        )

        try {
            encoder.start()
            DuplexControlProcessor.processLines(
                input = input,
                output = out,
                fence = fence,
                safetyGate = safetyGate,
                onCursorUpdate = { x, y -> lastCursor.set(x to y) },
                onRequestKeyframe = encoder::requestKeyFrame,
                dispatchAction = { action, args ->
                    val req = JSONObject()
                        .put("controller_id", controllerId)
                        .put("lease_id", leaseId)
                        .put("action", action)
                        .put("arguments", args)
                    runtime.command(client, req).also {
                        if (it.optBoolean("ok")) encoder.notifyInputApplied()
                    }
                },
                writer = writer,
            )
        } finally {
            synchronized(lock) {
                if (active.get()?.socket === socket) {
                    active.set(null)
                    runtime.updateStreamUiState(streaming = false, summary = null)
                }
            }
            encoder.close()
        }
    }

    private fun resolveSourceDimensions(): Pair<Int, Int> {
        runtime.screenHost?.dimensions()?.let { return it }
        val metrics = context.getSystemService(WindowManager::class.java)?.currentWindowMetrics?.bounds
        if (metrics != null && metrics.width() > 0 && metrics.height() > 0) {
            return metrics.width() to metrics.height()
        }
        val dm = context.resources.displayMetrics
        return dm.widthPixels.coerceAtLeast(720) to dm.heightPixels.coerceAtLeast(1280)
    }
}
