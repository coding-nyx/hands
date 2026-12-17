package app.hermes.hands

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageFormat
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.util.Base64
import androidx.core.content.ContextCompat
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.barcode.BarcodeScanning
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.max

/**
 * Headless Camera2 capture, QR/barcode decoding, and on-device OCR text+bounding-box
 * fallback for Canvas/WebView/game screens that lack an Accessibility node tree.
 */
internal class HandsCameraOcrTools(
    private val context: Context,
    private val captureScreen: () -> JSONObject,
) {
    fun execute(action: String, args: JSONObject, checkAllowed: () -> Unit): JSONObject? {
        if (action !in ACTIONS) return null
        checkAllowed()
        return when (action) {
            "device.camera.capture" -> capturePhoto(args)
            "device.camera.scan_qr" -> scanQr(args)
            "device.ocr_snapshot" -> ocrSnapshot(args)
            else -> null
        }
    }

    @SuppressLint("MissingPermission")
    private fun captureStillBitmap(facing: String, maxWidth: Int): Bitmap {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            throw IllegalStateException("permission_missing:android.permission.CAMERA")
        }
        val manager = context.getSystemService(CameraManager::class.java)
            ?: throw IllegalStateException("camera_unavailable")
        val targetFacing = if (facing.equals("front", ignoreCase = true)) {
            CameraCharacteristics.LENS_FACING_FRONT
        } else {
            CameraCharacteristics.LENS_FACING_BACK
        }
        val cameraId = manager.cameraIdList.firstOrNull { id ->
            manager.getCameraCharacteristics(id).get(CameraCharacteristics.LENS_FACING) == targetFacing
        } ?: manager.cameraIdList.firstOrNull() ?: throw IllegalStateException("no_camera_found")

        val chars = manager.getCameraCharacteristics(cameraId)
        val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
        val chosen = map?.getOutputSizes(ImageFormat.JPEG)
            ?.filter { it.width <= 1920 }
            ?.maxByOrNull { it.width * it.height }
            ?: android.util.Size(1280, 720)

        val thread = HandlerThread("hands-camera").apply { start() }
        val handler = Handler(thread.looper)
        val latch = CountDownLatch(1)
        var jpegBytes: ByteArray? = null
        var failureCode: String? = null
        var cameraDevice: CameraDevice? = null
        val reader = ImageReader.newInstance(chosen.width, chosen.height, ImageFormat.JPEG, 2)

        reader.setOnImageAvailableListener({ r ->
            val img = r.acquireLatestImage() ?: return@setOnImageAvailableListener
            try {
                val buf = img.planes[0].buffer
                val bytes = ByteArray(buf.remaining())
                buf.get(bytes)
                jpegBytes = bytes
            } finally {
                img.close()
                latch.countDown()
            }
        }, handler)

        try {
            val openLatch = CountDownLatch(1)
            manager.openCamera(cameraId, object : CameraDevice.StateCallback() {
                override fun onOpened(camera: CameraDevice) {
                    cameraDevice = camera
                    openLatch.countDown()
                }
                override fun onDisconnected(camera: CameraDevice) {
                    failureCode = "camera_disconnected"
                    camera.close()
                    openLatch.countDown()
                    latch.countDown()
                }
                override fun onError(camera: CameraDevice, error: Int) {
                    failureCode = "camera_error_$error"
                    camera.close()
                    openLatch.countDown()
                    latch.countDown()
                }
            }, handler)

            if (!openLatch.await(4, TimeUnit.SECONDS) || cameraDevice == null) {
                throw IllegalStateException(failureCode ?: "camera_open_timeout")
            }

            val cam = cameraDevice!!
            val sessionLatch = CountDownLatch(1)
            var activeSession: CameraCaptureSession? = null
            @Suppress("DEPRECATION")
            cam.createCaptureSession(listOf(reader.surface), object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(session: CameraCaptureSession) {
                    activeSession = session
                    sessionLatch.countDown()
                }
                override fun onConfigureFailed(session: CameraCaptureSession) {
                    failureCode = "camera_session_failed"
                    sessionLatch.countDown()
                    latch.countDown()
                }
            }, handler)

            if (!sessionLatch.await(4, TimeUnit.SECONDS) || activeSession == null) {
                throw IllegalStateException(failureCode ?: "camera_session_timeout")
            }

            val req = cam.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
                addTarget(reader.surface)
                set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
                set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
                set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
            }.build()
            activeSession!!.capture(req, null, handler)
            if (!latch.await(6, TimeUnit.SECONDS) || jpegBytes == null) {
                throw IllegalStateException(failureCode ?: "camera_capture_timeout")
            }
            val raw = BitmapFactory.decodeByteArray(jpegBytes, 0, jpegBytes!!.size)
                ?: throw IllegalStateException("camera_decode_failed")
            val edge = max(raw.width, raw.height)
            return if (edge > maxWidth) {
                val scaled = Bitmap.createScaledBitmap(raw, raw.width * maxWidth / edge, raw.height * maxWidth / edge, true)
                raw.recycle()
                scaled
            } else {
                raw
            }
        } finally {
            runCatching { cameraDevice?.close() }
            runCatching { reader.close() }
            thread.quitSafely()
        }
    }

    private fun capturePhoto(args: JSONObject): JSONObject {
        val facing = args.optString("facing", "back")
        val maxWidth = args.optInt("max_width", 1080).coerceIn(320, 1920)
        val quality = args.optInt("quality", 82).coerceIn(30, 95)
        val bitmap = captureStillBitmap(facing, maxWidth)
        return try {
            val bytes = ByteArrayOutputStream().use { out ->
                bitmap.compress(Bitmap.CompressFormat.JPEG, quality, out)
                out.toByteArray()
            }
            JSONObject()
                .put("mime", "image/jpeg")
                .put("jpg_b64", Base64.encodeToString(bytes, Base64.NO_WRAP))
                .put("w", bitmap.width)
                .put("h", bitmap.height)
                .put("facing", facing)
                .put("captured_at_ms", System.currentTimeMillis())
        } finally {
            bitmap.recycle()
        }
    }

    private fun scanQr(args: JSONObject): JSONObject {
        val source = args.optString("source", "camera").lowercase()
        val bitmap = if (source == "screen") {
            val shot = captureScreen()
            val bytes = Base64.decode(shot.getString("png_b64"), Base64.DEFAULT)
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                ?: throw IllegalStateException("screenshot_decode_failed")
        } else {
            captureStillBitmap(args.optString("facing", "back"), 1280)
        }
        return try {
            val scanner = BarcodeScanning.getClient()
            val codes = try {
                Tasks.await(scanner.process(InputImage.fromBitmap(bitmap, 0)), 5, TimeUnit.SECONDS)
            } finally {
                scanner.close()
            }
            val arr = JSONArray()
            codes.forEach { b ->
                val box = b.boundingBox
                arr.put(
                    JSONObject()
                        .put("raw_value", b.rawValue.orEmpty())
                        .put("display_value", b.displayValue.orEmpty())
                        .put("format", b.format)
                        .put("value_type", b.valueType)
                        .also { obj ->
                            if (box != null) {
                                obj.put("bounds", JSONArray(listOf(box.left, box.top, box.right, box.bottom)))
                                obj.put("center", JSONArray(listOf((box.left + box.right) / 2, (box.top + box.bottom) / 2)))
                            }
                        },
                )
            }
            JSONObject().put("source", source).put("barcodes", arr).put("count", arr.length())
        } finally {
            bitmap.recycle()
        }
    }

    private fun ocrSnapshot(args: JSONObject): JSONObject {
        val shot = captureScreen()
        val b64 = shot.getString("png_b64")
        val bytes = Base64.decode(b64, Base64.DEFAULT)
        val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
            ?: throw IllegalStateException("screenshot_decode_failed")
        val shotW = bitmap.width.toFloat().coerceAtLeast(1f)
        val shotH = bitmap.height.toFloat().coerceAtLeast(1f)
        val screenSize = shot.optJSONObject("screen_size") ?: shot.optJSONObject("size")
        val targetW = screenSize?.optInt("w", bitmap.width)?.toFloat() ?: shotW
        val targetH = screenSize?.optInt("h", bitmap.height)?.toFloat() ?: shotH
        val scaleX = targetW / shotW
        val scaleY = targetH / shotH

        return try {
            val recognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
            val result = try {
                Tasks.await(recognizer.process(InputImage.fromBitmap(bitmap, 0)), 8, TimeUnit.SECONDS)
            } finally {
                recognizer.close()
            }
            val blocks = JSONArray()
            var idx = 1
            result.textBlocks.forEach { block ->
                block.lines.forEach { line ->
                    val box = line.boundingBox ?: block.boundingBox ?: return@forEach
                    val l = (box.left * scaleX).toInt()
                    val t = (box.top * scaleY).toInt()
                    val r = (box.right * scaleX).toInt()
                    val b = (box.bottom * scaleY).toInt()
                    blocks.put(
                        JSONObject()
                            .put("ref", "ocr$idx")
                            .put("text", line.text)
                            .put("bounds", JSONArray(listOf(l, t, r, b)))
                            .put("center", JSONArray(listOf((l + r) / 2, (t + b) / 2))),
                    )
                    idx++
                }
            }
            JSONObject()
                .put("display_id", shot.optInt("display_id", 0))
                .put("full_text", result.text)
                .put("nodes", blocks)
                .put("count", blocks.length())
                .put("size", JSONObject().put("w", targetW.toInt()).put("h", targetH.toInt()))
                .put("coordinate_space", "display")
                .put("captured_at_ms", System.currentTimeMillis())
        } finally {
            bitmap.recycle()
        }
    }

    companion object {
        val ACTIONS = setOf(
            "device.camera.capture",
            "device.camera.scan_qr",
            "device.ocr_snapshot",
        )
    }
}
