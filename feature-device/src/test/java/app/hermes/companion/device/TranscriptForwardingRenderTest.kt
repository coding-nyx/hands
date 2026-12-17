package app.hermes.companion.device

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import app.hermes.companion.design.CompanionTheme
import app.hermes.companion.model.PairingPhase
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [31], qualifiers = "w360dp-h720dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class TranscriptForwardingRenderTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    @Test @Config(qualifiers = "+night") fun darkConsentAndOpenHandsViewer() = render("transcript-forwarding-dark")
    @Test @Config(qualifiers = "+notnight") fun lightConsentAndOpenHandsViewer() = render("transcript-forwarding-light")
    @Test @Config(qualifiers = "+night") fun largeTextRemainsReadable() {
        RuntimeEnvironment.setFontScale(2f)
        render("transcript-forwarding-large-text")
    }

    private fun render(name: String) {
        var toggled = 0
        var openedHandsRecorder = 0
        rule.setContent {
            CompanionTheme {
                DeviceScreen(
                    PairingPhase.PAIRED,
                    "",
                    "phone",
                    deviceProfileId = "assistant",
                    error = null,
                    externalHands = true,
                    transcriptStreamOrigin = "https://lab.example",
                    transcriptStreamProfile = "assistant",
                    transcriptStreamDetail = "full_transcript",
                    transcriptStreamIncludeCalls = true,
                    transcriptStreamRetentionHours = 24,
                    onPair = {},
                    onCancel = {},
                    onRevoke = {},
                    onToggleTranscriptStream = { toggled++ },
                    onOpenHandsRecorder = { openedHandsRecorder++ },
                )
            }
        }
        rule.onNodeWithTag("device.transcripts.open").performScrollTo().assertIsDisplayed().performClick()
        assertEquals(1, openedHandsRecorder)

        rule.onNodeWithTag("device.transcripts").performScrollTo().performClick()
        assertEquals(0, toggled)
        rule.onNodeWithText("Forward transcripts from Hands?", substring = true).assertIsDisplayed()
        rule.onNodeWithText("Transcript viewing stays in Hands.", substring = true).assertIsDisplayed()
        rule.onNodeWithTag("device.transcripts.confirm").assertIsDisplayed().assertIsEnabled()
        capture(name)
        rule.onNodeWithTag("device.transcripts.confirm").performClick()
        assertEquals(1, toggled)
    }

    private fun capture(name: String) {
        rule.waitForIdle()
        val view = rule.activity.window.decorView
        val bitmap = android.graphics.Bitmap.createBitmap(view.width, view.height, android.graphics.Bitmap.Config.ARGB_8888)
        rule.runOnIdle {
            val canvas = android.graphics.Canvas(bitmap)
            android.view.inspector.WindowInspector.getGlobalWindowViews().filter { it.isShown }.forEach { root ->
                val position = IntArray(2)
                root.getLocationOnScreen(position)
                canvas.save()
                canvas.translate(position[0].toFloat(), position[1].toFloat())
                root.draw(canvas)
                canvas.restore()
            }
        }
        val file = java.io.File("build/reports/device-render/$name.png")
        file.parentFile?.mkdirs()
        file.outputStream().use { bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }
        bitmap.recycle()
    }
}
