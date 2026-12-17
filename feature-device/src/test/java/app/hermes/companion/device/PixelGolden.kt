package app.hermes.companion.device

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import java.io.File
import org.junit.Assert.assertTrue

/** Opt-in recording; normal test runs compare the real rendered pixels with the checked-in fixture. */
internal fun assertPixelGolden(name: String, actual: Bitmap, directory: String = "src/test/goldens") {
    val golden = File(directory, "$name.png")
    if (System.getenv("COMPANION_RECORD_GOLDENS") == "1") {
        golden.parentFile?.mkdirs()
        golden.outputStream().use { actual.compress(Bitmap.CompressFormat.PNG, 100, it) }
        return
    }
    assertTrue("Missing $golden. Record with COMPANION_RECORD_GOLDENS=1 after reviewing the render.", golden.isFile)
    val expected = checkNotNull(BitmapFactory.decodeFile(golden.path)) { "Unreadable golden: $golden" }
    try {
        assertTrue("Pixels differ for $name; inspect build/reports before recording.", expected.sameAs(actual))
    } finally {
        expected.recycle()
    }
}
