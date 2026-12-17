package app.hermes.hands

import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.ui.Modifier
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.dp
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import app.hermes.companion.design.CompanionTheme
import app.hermes.hands.engine.ShizukuStatus
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Release-revamp states of every Hands tab, in light, dark and large text. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w360dp-h800dp-xhdpi", application = android.app.Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class HandsRevampRenderTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()
    private val clients = listOf(ClientTokens.Client("c-research-9f2a", "Research workstation"),
        ClientTokens.Client("c-local-41b7", "Local API client"), ClientTokens.Client("c-local-e03c", "Local API client"))
    private val permissions = listOf(
        HandsPermission("overlay", "Floating preview", "Keeps the Stop button and agent screen visible", true, true),
        HandsPermission("service_notifications", "Hands notifications", "Keeps status and Stop in your notifications", false, true),
        HandsPermission("accessibility", "Accessibility", "Lets agents use your screen. Optional with Shizuku.", false, true),
        HandsPermission("notifications", "Notification access", "Only apps you choose in Alerts", true, true),
    )
    private val remoteOn = RemoteAccessState(true, "ab12cd34".repeat(8),
        listOf("https://192.168.1.100:8766", "https://100.105.213.54:8766"), "Encrypted access is available to paired agents.")

    private fun show(state: HandsState, tab: Int = 0, clients: List<ClientTokens.Client> = emptyList(),
        remote: RemoteAccessState = RemoteAccessState(), sharing: HandsNotificationState = HandsNotificationState(),
        privacy: Boolean = false, onRevoke: () -> Unit = {}, webhooks: List<WebhookDestination> = emptyList()) {
        rule.setContent { CompanionTheme {
            HandsScreen(state, ShizukuStatus(installed = true, running = true), clients, {}, {}, {}, {}, {}, {}, {}, {}, {}, {}, {}, {},
                onRevoke, {}, remote = remote, permissions = permissions, notificationSharing = sharing,
                privacyActive = privacy, initialTab = tab, webhooks = webhooks)
        } }
    }
    private val ready = HandsState(serving = true, batteryUnrestricted = true)
    private val armed = HandsState(serving = true, armed = true, client = "Research workstation", batteryUnrestricted = true)

    @Test fun controlReadyLight() {
        show(ready); rule.onNodeWithText("Ready").assertIsDisplayed(); capture("control-ready-light")
        rule.onNodeWithText("Package names, one per line").performScrollTo(); capture("control-ready-light-method")
    }
    @Test @Config(qualifiers = "w360dp-h800dp-night-xhdpi") fun controlReadyDark() {
        show(ready); rule.onNodeWithTag("hands.stop.service").assertIsDisplayed(); rule.onNodeWithTag("hands.controller").assertDoesNotExist()
        capture("control-ready-dark")
    }
    @Test @Config(qualifiers = "w360dp-h800dp-night-xhdpi") fun controlArmedDark() {
        show(armed); rule.onNodeWithText("Agent in control").assertIsDisplayed(); capture("control-armed-dark")
    }
    @Test @Config(qualifiers = "w360dp-h800dp-night-xhdpi") fun controlStreamingDark() {
        show(armed.copy(streaming = true, streamSummary = "H.264 · 10 fps · 432×768"))
        rule.onNodeWithText("Live video").assertIsDisplayed()
        rule.onNodeWithTag("hands.stream.status").assertIsDisplayed()
        rule.onNodeWithTag("hands.stream.stop").assertIsDisplayed()
        capture("control-streaming-dark")
    }
    @Test fun controlPrivateEntryLight() {
        show(armed, privacy = true)
        // Safety wins: the chip still says an agent is in control, and Session explains both facts.
        rule.onNodeWithText("Agent in control").assertIsDisplayed()
        rule.onNodeWithTag("hands.controller").assertTextEquals("Research workstation is in control.")
        rule.onNodeWithTag("hands.private").assertTextEquals("Remote access is paused until you finish private entry.")
        capture("control-private-light")
    }
    @Test fun controlOffBatteryLight() {
        show(HandsState(alwaysOn = true)); rule.onNodeWithTag("hands.always_on.battery").assertIsDisplayed(); capture("control-off-battery-light")
    }
    @Test @Config(qualifiers = "w320dp-h720dp-xhdpi") fun controlLargeLight() {
        RuntimeEnvironment.setFontScale(1.5f); show(ready); capture("control-ready-large15-light")
    }
    @Test @Config(qualifiers = "w320dp-h720dp-night-xhdpi") fun controlHugeDark() {
        RuntimeEnvironment.setFontScale(2f); show(armed)
        rule.onNodeWithTag("hands.disarm").performScrollTo().assertIsDisplayed(); capture("control-armed-large20-dark")
    }
    @Test fun clientsRemoteOffWithAgentsLight() {
        show(ready, 1, clients); rule.onNodeWithText("Approved agents").performScrollTo()
        assertEquals(2, rule.onAllNodesWithText("Local API client").fetchSemanticsNodes().size)
        rule.onNodeWithText("Agent ending 41B7").assertExists(); rule.onNodeWithText("Agent ending E03C").assertExists()
        capture("clients-off-agents-light")
    }
    @Test @Config(qualifiers = "w360dp-h800dp-night-xhdpi") fun clientsRemoteOnDark() {
        show(ready, 1, clients, remoteOn); capture("clients-on-dark")
        rule.onNodeWithTag("hands.clients.remove_all").performScrollTo(); capture("clients-on-dark-agents")
    }
    @Test fun removeAllAsksFirst() {
        var revoked = 0
        show(ready, 1, clients, onRevoke = { revoked++ })
        rule.onNodeWithTag("hands.clients.remove_all").performScrollTo().performClick()
        assertEquals(0, revoked)
        captureDialog("clients-remove-all-dialog-light")
        rule.onNodeWithTag("hands.clients.remove_all.confirm").performClick()
        assertEquals(1, revoked)
    }
    @Test @Config(qualifiers = "w320dp-h720dp-xhdpi") fun clientsLargeLight() {
        RuntimeEnvironment.setFontScale(1.5f); show(ready, 1, clients, remoteOn); capture("clients-large15-light")
    }
    @Test @Config(qualifiers = "w320dp-h720dp-xhdpi") fun controlSetupRowsLarge15Light() {
        RuntimeEnvironment.setFontScale(1.5f); show(ready)
        rule.onNodeWithText("Floating preview").performScrollTo(); capture("control-setup-large15-light")
    }
    @Test @Config(qualifiers = "w320dp-h720dp-night-xhdpi") fun controlSetupRowsLarge20Dark() {
        RuntimeEnvironment.setFontScale(2f); show(ready)
        rule.onNodeWithText("Floating preview").performScrollTo(); capture("control-setup-large20-dark")
    }
    @Test @Config(qualifiers = "w320dp-h720dp-night-xhdpi") fun clientsRemoteOnLarge20Dark() {
        RuntimeEnvironment.setFontScale(2f); show(ready, 1, clients, remoteOn)
        rule.onNodeWithText("Addresses").performScrollTo(); capture("clients-on-large20-dark")
        rule.onNodeWithText("Local address").performScrollTo(); capture("clients-local-large20-dark")
        rule.onNodeWithText("Approved agents").performScrollTo(); capture("clients-agents-large20-dark")
    }
    @Test @Config(qualifiers = "w320dp-h720dp-xhdpi") fun alertsLarge20Light() {
        RuntimeEnvironment.setFontScale(2f)
        show(ready, 3, sharing = HandsNotificationState(enabled = true, packages = setOf("app.synthetic.mail"), content = "title"))
        rule.onTab("Alerts").assertIsDisplayed().assertIsSelected()
        capture("alerts-large20-light")
        rule.onNodeWithText("Notification access").performScrollTo(); capture("alerts-large20-light-bottom")
    }
    @Test @Config(qualifiers = "w320dp-h720dp-night-xhdpi") fun tabsStayOneRowAtLargeText() {
        RuntimeEnvironment.setFontScale(2f); show(ready, 2)
        // Unclipped positions: a tab scrolled sideways out of view still sits on the same row.
        val control = rule.onTab("Control").fetchSemanticsNode().positionInRoot
        val access = rule.onTab("Access").fetchSemanticsNode().positionInRoot
        org.junit.Assert.assertEquals("Tabs share one row at large text", control.y, access.y, 1f)
        rule.onTab("Access").assertIsDisplayed().assertIsSelected().assertHeightIsAtLeast(48.dp)
        capture("tabs-access-large20-dark")
    }
    @Test @Config(qualifiers = "w320dp-h720dp-xhdpi") fun pairingAddressesLarge20Light() {
        RuntimeEnvironment.setFontScale(2f)
        rule.setContent { CompanionTheme {
            RemotePairingPanel(PairingState(open = true, code = "12345678", expiresInSeconds = 117), remoteOn, {}, {}, {})
        } }
        rule.onNodeWithText("Addresses").performScrollTo(); capture("pairing-addresses-large20-light")
    }
    @Test fun alertsEventDestinationsLight() {
        show(ready, 3, webhooks = listOf(WebhookDestination("https://hooks.example.com:443", false, 1), WebhookDestination("http://192.168.1.5:80", true, 2)))
        rule.onNodeWithText("Event destinations").performScrollTo().assertIsDisplayed(); capture("alerts-destinations-light")
    }
    @Test @Config(qualifiers = "w320dp-h720dp-night-xhdpi") fun alertsEventDestinationsLarge20Dark() {
        RuntimeEnvironment.setFontScale(2f)
        show(ready, 3, webhooks = listOf(WebhookDestination("http://phone.tail1234.ts.net:8080", false, 1), WebhookDestination("http://192.168.1.5:80", true, 2)))
        rule.onNodeWithText("Event destinations").performScrollTo().assertIsDisplayed()
        rule.onNodeWithContentDescription("Remove http://192.168.1.5:80").performScrollTo(); capture("alerts-destinations-large20-dark")
    }
    @Test fun callerTrustLinesLight() {
        rule.setContent { CompanionTheme { androidx.compose.foundation.layout.Column(Modifier.padding(20.dp), verticalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(16.dp)) {
            CallerTrustLine(CallerTrust.Verdict.VERIFIED_COMPANION); CallerTrustLine(CallerTrust.Verdict.UNVERIFIED_LOOKALIKE)
        } } }
        rule.onNodeWithText("Not verified", substring = true).assertIsDisplayed(); capture("caller-trust-light")
    }
    @Test @Config(qualifiers = "w320dp-h720dp-night-xhdpi") fun callerTrustLinesLarge20Dark() {
        RuntimeEnvironment.setFontScale(2f)
        rule.setContent { CompanionTheme { androidx.compose.foundation.layout.Column(Modifier.background(app.hermes.companion.design.CompanionColor.Void).padding(20.dp), verticalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(16.dp)) {
            CallerTrustLine(CallerTrust.Verdict.UNVERIFIED_LOOKALIKE)
        } } }
        rule.onNodeWithText("Not verified", substring = true).assertIsDisplayed(); capture("caller-trust-large20-dark")
    }
    @Test @Config(qualifiers = "w360dp-h800dp-night-xhdpi") fun alertsBlockedDestinationDark() {
        show(ready, 3, webhooks = listOf(WebhookDestination("blocked:old", false, 1, blocked = true, label = "http://example.com"),
            WebhookDestination("https://hooks.example.com:443", false, 1)))
        rule.onNodeWithText("Event destinations").performScrollTo().assertIsDisplayed()
        rule.onNodeWithText("http://example.com").performScrollTo(); capture("alerts-destinations-blocked-dark")
    }
    @Test fun alertsOffLight() {
        show(ready, 3); rule.onNodeWithTag("hands.notifications.setup").assertIsDisplayed().assertIsEnabled(); capture("alerts-off-light")
    }
    @Test @Config(qualifiers = "w360dp-h800dp-night-xhdpi") fun alertsOnDark() {
        show(ready, 3, sharing = HandsNotificationState(enabled = true, clientId = "c-research-9f2a",
            packages = setOf("app.synthetic.mail", "app.synthetic.chat"), content = "title", queued = 3))
        rule.onNodeWithText("On · 2 apps · titles · 3 waiting").assertIsDisplayed(); capture("alerts-on-dark")
    }
    @Test @Config(qualifiers = "w320dp-h720dp-xhdpi") fun alertsLargeLight() {
        RuntimeEnvironment.setFontScale(1.5f); show(ready, 3); capture("alerts-large15-light")
    }
    @Test fun recorderActivityLight() {
        val activity = Robolectric.buildActivity(RecorderSettingsActivity::class.java).setup().get()
        rule.waitForIdle()
        save(activity.window.decorView, "recorder-light")
    }

    @Test fun howAgentsConnectDialogLight() {
        show(ready, 1)
        rule.onNodeWithText("How agents connect").performClick()
        captureDialog("clients-how-dialog-light")
    }
    @Test @Config(qualifiers = "w360dp-h800dp-night-xhdpi") fun pairingDialogOverScrimDark() {
        rule.setContent { CompanionTheme {
            androidx.compose.ui.window.Dialog({}, androidx.compose.ui.window.DialogProperties(usePlatformDefaultWidth = false)) {
                androidx.compose.foundation.layout.Box(androidx.compose.ui.Modifier.fillMaxSize()
                    .background(app.hermes.companion.design.LocalCompanionTokens.current.colors.scrim)
                    .padding(horizontal = 20.dp, vertical = 24.dp), contentAlignment = androidx.compose.ui.Alignment.Center) {
                    RemotePairingPanel(PairingState(open = true, code = "12345678", expiresInSeconds = 117), remoteOn, {}, {}, {})
                }
            }
        } }
        captureDialog("pairing-dialog-dark")
    }

    /** Dialogs draw in their own window, outside the activity's decor view. */
    private fun captureDialog(name: String) {
        rule.waitForIdle()
        rule.onNode(isDialog()).assertExists()
        val dialog = checkNotNull(org.robolectric.shadows.ShadowDialog.getLatestDialog()) { "no dialog window" }
        save(dialog.window!!.decorView, name)
    }
    private fun capture(name: String) {
        rule.waitForIdle()
        save(rule.activity.window.decorView, name)
    }
    private fun save(view: android.view.View, name: String) {
        val bitmap = android.graphics.Bitmap.createBitmap(view.width.coerceAtLeast(1), view.height.coerceAtLeast(1),
            android.graphics.Bitmap.Config.ARGB_8888)
        rule.runOnIdle { view.draw(android.graphics.Canvas(bitmap)) }
        val file = java.io.File("build/reports/hands-revamp/$name.png")
        file.parentFile?.mkdirs()
        file.outputStream().use { bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }
        bitmap.recycle()
    }
}
