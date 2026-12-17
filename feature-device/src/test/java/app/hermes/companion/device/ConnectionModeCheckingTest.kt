package app.hermes.companion.device

import androidx.activity.ComponentActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import app.hermes.companion.design.CompanionTheme
import app.hermes.companion.design.ConnectionModePreference
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** The "Checking" spinner (PreferenceRow.valueBusy) shows only while the relay health check runs. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [31], qualifiers = "w360dp-h720dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ConnectionModeCheckingTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()
    private val spinner = SemanticsMatcher.expectValue(SemanticsProperties.ProgressBarRangeInfo, ProgressBarRangeInfo.Indeterminate)

    @Test fun spinnerOnlyWhileChecking() {
        var mode by mutableStateOf("")
        var checking by mutableStateOf(true)
        rule.setContent { CompanionTheme { ConnectionModePreference(mode, false, false, false, null, {}, checking = checking) } }
        rule.onAllNodes(spinner, useUnmergedTree = true).assertCountEquals(1)
        rule.onAllNodesWithText("Checking").assertCountEquals(1)
        // No host or an unknown mode, nothing in flight: no spinner and no "Checking".
        rule.runOnIdle { checking = false }
        rule.onAllNodes(spinner, useUnmergedTree = true).assertCountEquals(0)
        rule.onAllNodesWithText("Checking").assertCountEquals(0)
        // A known mode never spins, even while a refresh runs.
        rule.runOnIdle { mode = "proxy"; checking = true }
        rule.onAllNodes(spinner, useUnmergedTree = true).assertCountEquals(0)
        rule.onAllNodesWithText("Full Hermes").assertCountEquals(1)
    }
}
