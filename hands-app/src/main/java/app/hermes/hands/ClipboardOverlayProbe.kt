package app.hermes.hands

import android.content.ClipboardManager
import android.content.Context
import android.graphics.PixelFormat
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Android 10+ background clipboard fallback using a transient 1x1 focusable overlay window
 * when Shizuku is disconnected and Display over other apps is granted.
 */
internal object ClipboardOverlayProbe {
    data class Outcome(
        val text: String,
        val hasText: Boolean,
        val hasClip: Boolean,
        val available: Boolean,
    )

    fun tryRead(context: Context): Outcome? {
        if (!Settings.canDrawOverlays(context)) return null
        if (Looper.myLooper() == Looper.getMainLooper()) return null
        val wm = context.getSystemService(WindowManager::class.java) ?: return null
        val cm = context.getSystemService(ClipboardManager::class.java) ?: return null
        val handler = Handler(Looper.getMainLooper())
        val latch = CountDownLatch(1)
        var result: Outcome? = null

        handler.post {
            val probe = object : View(context) {
                private var readDone = false
                override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
                    super.onWindowFocusChanged(hasWindowFocus)
                    if (!hasWindowFocus || readDone) return
                    readDone = true
                    readAndDetach()
                }

                fun readAndDetach() {
                    try {
                        val clip = cm.primaryClip
                        val hasClip = clip != null && clip.itemCount > 0
                        val text = if (hasClip && clip != null) {
                            clip.getItemAt(0).coerceToText(context)?.toString().orEmpty()
                        } else {
                            ""
                        }
                        result = Outcome(text = text, hasText = text.isNotEmpty(), hasClip = hasClip, available = true)
                    } catch (_: Throwable) {
                        result = null
                    } finally {
                        runCatching { wm.removeViewImmediate(this) }
                        latch.countDown()
                    }
                }
            }
            val params = WindowManager.LayoutParams(
                1,
                1,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
                PixelFormat.TRANSLUCENT,
            ).apply {
                gravity = Gravity.TOP or Gravity.START
                x = 0
                y = 0
                title = "hands_clip_probe"
            }
            try {
                wm.addView(probe, params)
                // Safety fallback if window focus callback does not arrive within 220ms.
                handler.postDelayed({
                    if (latch.count > 0) {
                        runCatching { wm.removeViewImmediate(probe) }
                        latch.countDown()
                    }
                }, 220L)
            } catch (_: Throwable) {
                runCatching { wm.removeViewImmediate(probe) }
                latch.countDown()
            }
        }

        latch.await(400L, TimeUnit.MILLISECONDS)
        return result
    }
}
