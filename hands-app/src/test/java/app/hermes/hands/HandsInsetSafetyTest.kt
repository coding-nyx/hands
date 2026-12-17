package app.hermes.hands

import androidx.activity.ComponentActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import app.hermes.hands.engine.ShizukuStatus
import app.hermes.testsupport.insets.*
import app.hermes.hands.ui.HandsNotificationAppPicker
import org.junit.After
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Hands, rendered with the insets of real phones (gesture bar, three-button bar, tall notch, the S22's punch hole and the keyboard):
 * its four pages, the pairing dialog, notification sharing and its app picker, and the private-entry screen.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class, qualifiers = "w360dp-h780dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class HandsInsetSafetyTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()
    private var view by mutableStateOf("screen")
    private var state by mutableStateOf(HandsState(serving = true, batteryUnrestricted = true))
    @After fun restoreFontScale() { org.robolectric.RuntimeEnvironment.setFontScale(1f) }

    private val permissions = listOf(
        HandsPermission("overlay", "Floating preview", "Keeps the Stop button and agent screen visible", true, true),
        HandsPermission("service_notifications", "Hands notifications", "Keeps status and Stop in your notifications", false, true),
        HandsPermission("accessibility", "Accessibility", "Lets agents use your screen. Optional with Shizuku.", false, true),
        HandsPermission("notifications", "Notification access", "Only apps you choose in Alerts", true, true))
    private val remoteOn = RemoteAccessState(true, "ab12cd34".repeat(8),
        listOf("https://192.168.1.100:8766", "https://100.105.213.54:8766"), "Encrypted access is available to paired agents.")
    private val clients = listOf(ClientTokens.Client("workstation", "Research workstation"), ClientTokens.Client("laptop", "A laptop with a rather long label for the list"))
    private val sharing = HandsNotificationState(enabled = true, clientId = "workstation", packages = setOf("app.synthetic.mail"), content = "metadata", retentionMinutes = 15, includeCalls = false)

    private fun mount(font: Float) = rule.mountEdgeToEdge(font) {
        when (view) {
            "pairing" -> PairingDialog(PairingState(open = true, code = "12345678", expiresInSeconds = 117), remoteOn, {}, {}, {})
            "notifications" -> NotificationConsentScreen(sharing, clients, accessGranted = true, onSave = {}, onClose = {})
            "picker" -> HandsNotificationAppPicker(setOf("app.synthetic.mail"), { _, _ -> }, {})
            "secure-entry" -> SecureEntryScreen("request-1", "pending", "com.example.profile", "Postal address", true, { _, _ -> false }, {}, {}, {})
            else -> HandsScreen(state, ShizukuStatus(installed = true, running = true), clients, {}, {}, {}, {}, {}, {}, {}, {}, {}, {}, {}, {},
                {}, {}, remote = remoteOn, permissions = permissions, notificationSharing = sharing, privacyActive = false)
        }
    }

    private fun show(name: String) { rule.runOnIdle { view = name }; rule.mainClock.advanceTimeBy(500) }

    private fun sweep(font: Float, theme: String) {
        mount(font)
        val run = InsetRun(rule, "hands", "$theme-${font}x")
        val all = InsetProfiles.Everyday
        val kb = all + InsetProfiles.Keyboard + InsetProfiles.S22Keyboard
        show("screen")
        run.check("control", all)
        listOf("Clients", "Permissions", "Alerts").forEach { label ->
            if (rule.onAllNodes(hasText(label) and SemanticsMatcher.expectValue(androidx.compose.ui.semantics.SemanticsProperties.Role, androidx.compose.ui.semantics.Role.Tab)).fetchSemanticsNodes().isNotEmpty()) {
                rule.onTab(label).performClick(); rule.mainClock.advanceTimeBy(500)
                run.check(label.lowercase(), if (label == "Clients") kb else all)
            }
        }
        rule.runOnIdle { state = HandsState(serving = true, armed = true, client = "Research workstation", batteryUnrestricted = true, message = "You can stop control at any time here or from the notification.") }
        show("screen"); run.check("control-armed", all)
        listOf("pairing", "notifications", "picker").forEach { name -> show(name); run.check(name, all) }
        // With the keyboard up the private field (a platform EditText) and the buttons below it need a scroll; the page itself clears the bars.
        show("secure-entry"); run.check("secure-entry", all)
        run.check("secure-entry-keyboard", listOf(InsetProfiles.Keyboard, InsetProfiles.S22Keyboard), scrollEnd = false, requireReachable = false)
        run.finish()
    }

    @Test fun lightGestureAndButtons() = sweep(1f, "light")
    @Config(sdk = [35], qualifiers = "w360dp-h780dp-night-xhdpi") @Test fun darkLargeText() = sweep(1.5f, "dark")
    @Config(sdk = [35], qualifiers = S22Qualifiers) @Test fun s22Light() = sweep(1f, "s22-light")
    @Config(sdk = [35], qualifiers = S22NightQualifiers) @Test fun s22DarkDoubleText() = sweep(2f, "s22-dark")
}
