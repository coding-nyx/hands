package app.hermes.companion.design

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeDown
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [31], qualifiers = "w360dp-h720dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class PullRefreshTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    private var refreshes = 0
    private var refreshing by mutableStateOf(false)

    private fun mount() = rule.setContent {
        CompanionTheme {
            PullRefresh(refreshing, { refreshes++ }, Modifier.fillMaxSize().testTag("pr")) {
                LazyColumn(Modifier.fillMaxSize()) { items((1..30).toList()) { Text("row $it") } }
            }
        }
    }

    private fun customRefresh() = rule.onNodeWithTag("pr").fetchSemanticsNode().config[SemanticsActions.CustomActions].firstOrNull { it.label == "Refresh" }

    @Test fun pullingDownAsksForARefresh() {
        mount()
        rule.onNodeWithTag("pr").performTouchInput { swipeDown() }
        rule.waitForIdle()
        assertEquals(1, refreshes)
    }

    @Test fun theRefreshActionIsExposedToAccessibilityAndRuns() {
        mount()
        val action = customRefresh()
        assertTrue("Refresh must be a custom accessibility action", action != null)
        rule.runOnIdle { assertTrue(action!!.action()) }
        assertEquals(1, refreshes)
    }

    @Test fun theActionDoesNothingWhileARefreshIsRunning() {
        refreshing = true
        mount()
        rule.waitForIdle()
        val action = customRefresh()!!
        rule.runOnIdle { action.action() }
        assertEquals("A refresh already in flight is not started again", 0, refreshes)
        // Once it finishes the action works again.
        refreshing = false
        rule.waitForIdle()
        rule.runOnIdle { customRefresh()!!.action() }
        assertEquals(1, refreshes)
    }

    private fun spinners() = rule.onAllNodes(androidx.compose.ui.test.SemanticsMatcher.expectValue(SemanticsProperties.ProgressBarRangeInfo, androidx.compose.ui.semantics.ProgressBarRangeInfo.Indeterminate)).fetchSemanticsNodes().size

    @Test fun theIndicatorTracksTheRefreshingFlag() {
        mount()
        rule.waitForIdle()
        assertEquals("No spinner while idle", 0, spinners())
        refreshing = true
        rule.waitForIdle()
        assertTrue("A spinner shows while refreshing", spinners() > 0)
        // The list underneath stays on screen the whole time.
        rule.onNodeWithTag("pr").assertExists()
        refreshing = false
        rule.waitForIdle()
        rule.mainClock.advanceTimeBy(1_000)
        assertEquals("The spinner goes away when the refresh ends", 0, spinners())
    }
}
