package app.hermes.hands

import android.graphics.Bitmap
import android.graphics.Canvas
import androidx.core.content.ContextCompat
import java.io.File
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Writes each adaptive-icon layer at 432 px (108 dp at 4x) for launcher-mask review. Captures only. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class HandsLauncherIconLayersRenderTest {
    @Test fun writeLayers() {
        val context = RuntimeEnvironment.getApplication()
        mapOf("background" to R.drawable.ic_hands_background, "foreground" to R.drawable.ic_hands_foreground,
            "monochrome" to R.drawable.ic_hands_monochrome).forEach { (name, id) ->
            val bitmap = Bitmap.createBitmap(432, 432, Bitmap.Config.ARGB_8888)
            ContextCompat.getDrawable(context, id)!!.apply { setBounds(0, 0, 432, 432) }.draw(Canvas(bitmap))
            File("build/reports/launcher-icon/hands-$name.png").apply { parentFile?.mkdirs() }
                .outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        }
    }

    /**
     * The service notification's small icon, drawn white on a dark bar at 24 dp (3x and 1x), with the same checks as
     * the Companion silhouette: a 2 dp margin and not a solid block. Writes the captures too.
     */
    @Test fun statusBarGlyphKeepsItsMarginAndIsNotASolidBlock() {
        val context = RuntimeEnvironment.getApplication()
        listOf(3 to 72, 1 to 24).forEach { (scale, px) ->
            val bar = Bitmap.createBitmap(px, px, Bitmap.Config.ARGB_8888).also { it.eraseColor(android.graphics.Color.rgb(17, 17, 16)) }
            ContextCompat.getDrawable(context, R.drawable.ic_hands)!!.mutate().apply {
                colorFilter = android.graphics.PorterDuffColorFilter(android.graphics.Color.WHITE, android.graphics.PorterDuff.Mode.SRC_IN)
                setBounds(0, 0, px, px)
            }.draw(Canvas(bar))
            File("build/reports/status-bar/hands-${scale}x.png").apply { parentFile?.mkdirs() }
                .outputStream().use { bar.compress(Bitmap.CompressFormat.PNG, 100, it) }
            if (scale == 3) {
                val lit = (0 until px).flatMap { y -> (0 until px).map { x -> x to y } }
                    .filter { (x, y) -> android.graphics.Color.red(bar.getPixel(x, y)) > 128 }
                val margin = 2 * scale
                org.junit.Assert.assertTrue("glyph is blank", lit.isNotEmpty())
                org.junit.Assert.assertTrue("glyph leaves its 2 dp margin",
                    lit.all { (x, y) -> x >= margin - 1 && x < px - margin + 1 && y >= margin - 1 && y < px - margin + 1 })
                org.junit.Assert.assertTrue("glyph is not a solid block", lit.size < px * px * 0.6)
            }
            bar.recycle()
        }
    }
}
