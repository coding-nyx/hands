package app.hermes.hands

import android.content.ClipboardManager
import androidx.activity.ComponentActivity
import androidx.activity.ComponentDialog
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import app.hermes.companion.design.CompanionTheme
import app.hermes.hands.engine.ShizukuStatus
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowDialog

/** What the revamped Hands controls do, not only how they look. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w360dp-h800dp-xhdpi", application = android.app.Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class HandsBehaviourTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()
    private val agents = listOf(ClientTokens.Client("c-research-9f2a", "Research workstation"))
    private val remoteOn = RemoteAccessState(true, "ab12cd34".repeat(8), listOf("https://192.168.1.100:8766"), "")
    private val ready = HandsState(serving = true, batteryUnrestricted = true)
    private val armed = ready.copy(armed = true, client = "Research workstation")

    private fun screen(
        state: HandsState = ready,
        tab: Int = 0,
        remote: RemoteAccessState = RemoteAccessState(),
        engine: ShizukuStatus = ShizukuStatus(),
        privacy: Boolean = false,
        sharing: HandsNotificationState = HandsNotificationState(),
        permissions: List<HandsPermission> = emptyList(),
        onRevoke: () -> Unit = {},
        onRemote: (Boolean) -> Unit = {},
        onStopSharing: () -> Unit = {},
        onShizuku: () -> Unit = {},
        onOpenShizuku: () -> Unit = {},
        webhooks: List<WebhookDestination> = emptyList(),
        onAllowWebhook: (String) -> Unit = {},
        onRemoveWebhook: (String) -> Unit = {},
    ) {
        rule.setContent { CompanionTheme {
            HandsScreen(state, engine, agents, onStart = {}, onStopService = {}, onAllow = {}, onDisarm = {}, onBackend = {},
                onTarget = {}, onShizuku = onShizuku, onOpenShizuku = onOpenShizuku, onAccessibility = {}, onOverlay = {},
                onStartScreen = {}, onCreateToken = {}, onRevoke = onRevoke, onProtect = {}, remote = remote, onRemote = onRemote,
                permissions = permissions, notificationSharing = sharing, onStopSharing = onStopSharing,
                privacyActive = privacy, initialTab = tab, webhooks = webhooks, onAllowWebhook = onAllowWebhook,
                onRemoveWebhook = onRemoveWebhook)
        } }
    }

    private fun backOnDialog() {
        rule.waitForIdle()
        rule.onNode(isDialog()).assertExists()
        rule.runOnUiThread { (ShadowDialog.getLatestDialog() as ComponentDialog).onBackPressedDispatcher.onBackPressed() }
        rule.waitForIdle()
    }

    @Test fun eventDestinationsAreHiddenUntilAnAgentAsksForOne() {
        screen(tab = 3)
        rule.onNodeWithText("Event destinations").assertDoesNotExist()
    }

    @Test fun allowingAndRemovingAnEventDestinationReportsTheExactAddress() {
        val allowed = mutableListOf<String>(); val removed = mutableListOf<String>()
        screen(tab = 3, webhooks = listOf(WebhookDestination("https://hooks.example.com:443", approved = false, webhooks = 1),
            WebhookDestination("http://192.168.1.5:80", approved = true, webhooks = 2)),
            onAllowWebhook = { allowed += it }, onRemoveWebhook = { removed += it })
        rule.onNodeWithText("Event destinations").performScrollTo().assertIsDisplayed()
        rule.onNodeWithText("Waiting for your approval").assertIsDisplayed()
        rule.onNodeWithText("Allowed").assertIsDisplayed()
        // Only the waiting destination offers Allow.
        rule.onAllNodesWithTag("hands.webhook.allow").assertCountEquals(1)
        rule.onNodeWithTag("hands.webhook.allow").performScrollTo().assertHeightIsAtLeast(48.dp).performClick()
        assertEquals(listOf("https://hooks.example.com:443"), allowed)
        rule.onNodeWithContentDescription("Remove http://192.168.1.5:80").performScrollTo().performClick()
        assertEquals(listOf("http://192.168.1.5:80"), removed)
        assertEquals(emptyList<String>(), allowed.drop(1))
    }

    @Test fun aBlockedDestinationOffersOnlyRemove() {
        val allowed = mutableListOf<String>(); val removed = mutableListOf<String>()
        screen(tab = 3, webhooks = listOf(WebhookDestination("blocked:old", approved = false, webhooks = 1, blocked = true, label = "http://example.com")),
            onAllowWebhook = { allowed += it }, onRemoveWebhook = { removed += it })
        rule.onNodeWithText("http://example.com").performScrollTo().assertIsDisplayed()
        rule.onNodeWithText("Blocked. Nothing is sent. Remove it to delete what Hands stored.").assertIsDisplayed()
        rule.onAllNodesWithTag("hands.webhook.allow").assertCountEquals(0)
        rule.onNodeWithTag("hands.webhook.remove").performScrollTo().assertHeightIsAtLeast(48.dp).performClick()
        assertEquals(listOf("blocked:old"), removed); assertTrue(allowed.isEmpty())
    }

    @Test fun theApprovalScreenOnlyEverSaysVerifiedForTheProvenCompanionAndWarnsOtherwise() {
        var verdict by mutableStateOf(CallerTrust.Verdict.VERIFIED_COMPANION)
        rule.setContent { CompanionTheme { CallerTrustLine(verdict) } }
        rule.onNodeWithText("Verified: this is the Hermes Companion app.").assertIsDisplayed()
        verdict = CallerTrust.Verdict.UNVERIFIED_LOOKALIKE
        rule.onNodeWithText("Verified: this is", substring = true).assertDoesNotExist()
        rule.onNodeWithText("test build", substring = true).assertDoesNotExist() // no reassurance for a different key
        rule.onNodeWithText("Not verified. This app uses the Hermes name but could not be confirmed as the Hermes Companion app. Allow it only if you trust it.").assertIsDisplayed()
        verdict = CallerTrust.Verdict.OTHER
        rule.onNodeWithText("verified", substring = true, ignoreCase = true).assertDoesNotExist()
    }

    @Test fun removeAllCancelKeepsEveryAgent() {
        var revoked = 0
        screen(tab = 1, onRevoke = { revoked++ })
        rule.onNodeWithTag("hands.clients.remove_all").performScrollTo().performClick()
        rule.onNodeWithText("Cancel").performClick()
        rule.onNode(isDialog()).assertDoesNotExist()
        assertEquals(0, revoked)
    }

    @Test fun removeAllDismissKeepsEveryAgent() {
        var revoked = 0
        screen(tab = 1, onRevoke = { revoked++ })
        rule.onNodeWithTag("hands.clients.remove_all").performScrollTo().performClick()
        backOnDialog()
        rule.onNode(isDialog()).assertDoesNotExist()
        assertEquals(0, revoked)
    }

    @Test fun pairingDenyCallsDeny() {
        var denied = 0
        var approved = 0
        rule.setContent { CompanionTheme {
            RemotePairingPanel(PairingState(pending = PendingPairing("Research workstation", "192.0.2.10")), remoteOn,
                onApprove = { approved++ }, onDeny = { denied++ }, onClose = {})
        } }
        rule.onNodeWithTag("hands.pair.deny").performScrollTo().performClick()
        assertEquals(1, denied)
        assertEquals(0, approved)
    }

    @Test fun pendingRequestIgnoresScrimAndBack() {
        var closed = 0
        rule.setContent { CompanionTheme {
            PairingDialog(PairingState(pending = PendingPairing("Research workstation", "192.0.2.10")), remoteOn,
                onApprove = {}, onDeny = {}, onClose = { closed++ })
        } }
        rule.onNodeWithTag("hands.pair.scrim").performTouchInput { click(Offset(8f, 8f)) }
        backOnDialog()
        assertEquals("A stray tap or Back must not deny a pending agent", 0, closed)
        rule.onNodeWithContentDescription("Close").performClick()
        assertEquals("The explicit close button still works", 1, closed)
    }

    @Test fun scrimClosesWhenNothingIsPending() {
        var closed = 0
        rule.setContent { CompanionTheme {
            PairingDialog(PairingState(open = true, code = "12345678", expiresInSeconds = 90), remoteOn,
                onApprove = {}, onDeny = {}, onClose = { closed++ })
        } }
        rule.onNodeWithTag("hands.pair.scrim").performTouchInput { click(Offset(8f, 8f)) }
        assertEquals(1, closed)
    }

    @Test fun pairingFingerprintCopiesTheRawValue() {
        rule.setContent { CompanionTheme {
            RemotePairingPanel(PairingState(open = true, code = "12345678", expiresInSeconds = 90), remoteOn, {}, {}, {})
        } }
        rule.onNodeWithContentDescription("Copy address https://192.168.1.100:8766").assertExists()
        rule.onNodeWithContentDescription("Copy fingerprint").performScrollTo().performClick()
        val clip = rule.activity.getSystemService(ClipboardManager::class.java).primaryClip!!
        assertEquals("Fingerprint", clip.description.label)
        assertEquals("ab12cd34".repeat(8), clip.getItemAt(0).text.toString())
    }

    @Test fun stopSharingCallsItsHandler() {
        var stops = 0
        screen(tab = 3, sharing = HandsNotificationState(enabled = true, packages = setOf("app.synthetic.mail")),
            onStopSharing = { stops++ })
        rule.onNodeWithTag("hands.notifications.stop").performScrollTo().performClick()
        assertEquals(1, stops)
    }

    @Test fun controllerLineShowsWhenArmed() {
        screen(armed)
        rule.onNodeWithTag("hands.controller").assertTextEquals("Research workstation is in control.")
        rule.onNodeWithText("Agent in control").assertIsDisplayed()
        rule.onNodeWithTag("hands.private").assertDoesNotExist()
    }

    @Test fun privateEntryStillSaysWhoIsInControl() {
        screen(armed, privacy = true)
        rule.onNodeWithText("Agent in control").assertIsDisplayed()
        rule.onNodeWithTag("hands.controller").assertTextEquals("Research workstation is in control.")
        rule.onNodeWithTag("hands.private").assertTextEquals("Remote access is paused until you finish private entry.")
    }

    @Test fun remoteToggleTurnsAccessOnAndOff() {
        val calls = mutableListOf<Boolean>()
        var remote by mutableStateOf(RemoteAccessState())
        rule.setContent { CompanionTheme {
            HandsScreen(ready, ShizukuStatus(), agents, {}, {}, {}, {}, {}, {}, {}, {}, {}, {}, {}, {}, {}, {},
                remote = remote, onRemote = { calls += it }, initialTab = 1)
        } }
        rule.onNodeWithTag("hands.remote.enable").performScrollTo().assertIsOff().performClick()
        remote = remoteOn
        rule.onNodeWithTag("hands.remote.enable").performScrollTo().assertIsOn().performClick()
        assertEquals(listOf(true, false), calls)
    }

    @Test fun remoteAccessDisclosesAutoStartWhileServiceIsOff() {
        screen(HandsState(), tab = 1, remote = RemoteAccessState(autoStart = true))
        rule.onNodeWithText("Turns on when Hands starts", substring = true).performScrollTo().assertIsDisplayed()
        rule.onNodeWithText("Remote access").assertIsDisplayed()
        assertEquals("The switch is the only Remote access label", 1,
            rule.onAllNodesWithText("Remote access").fetchSemanticsNodes().size)
    }

    @Test fun shizukuRowOpensTheAppWhenConnectedAndAsksOtherwise() {
        var asked = 0
        var opened = 0
        var engine by mutableStateOf(ShizukuStatus(installed = true, running = true, permissionGranted = true, bound = true))
        rule.setContent { CompanionTheme {
            HandsScreen(ready, engine, agents, {}, {}, {}, {}, {}, {}, { asked++ }, { opened++ }, {}, {}, {}, {}, {}, {})
        } }
        rule.onNodeWithTag("hands.shizuku.status").performScrollTo().performClick()
        assertEquals("Connected opens the Shizuku app", 1 to 0, opened to asked)
        engine = ShizukuStatus(installed = true, running = true)
        rule.onNodeWithTag("hands.shizuku.status").performScrollTo().performClick()
        assertEquals("Running but not allowed asks for permission", 1 to 1, opened to asked)
        engine = ShizukuStatus()
        rule.onNodeWithTag("hands.shizuku.status").performScrollTo().performClick()
        assertEquals("Not installed opens the download", 2 to 1, opened to asked)
    }

    @Test fun allowedPermissionSaysWhatTheTapDoes() {
        screen(tab = 2, permissions = listOf(HandsPermission("contacts", "Contacts", "Names and phone numbers", true)))
        val action = rule.onNodeWithTag("hands.permission.contacts").fetchSemanticsNode().config[SemanticsActions.OnClick]
        assertEquals("Manage", action.label)
    }

    @Test @Config(qualifiers = "w320dp-h720dp-xhdpi") fun tabsAnnounceTheirPositionAtLargeText() {
        RuntimeEnvironment.setFontScale(2f)
        screen(tab = 1)
        val item = rule.onTab("Clients").fetchSemanticsNode().config[SemanticsProperties.CollectionItemInfo]
        assertEquals(1, item.columnIndex)
        val track = rule.onNodeWithTag("segmented").fetchSemanticsNode().config[SemanticsProperties.CollectionInfo]
        assertEquals(4, track.columnCount)
        assertEquals(1, track.rowCount)
    }

    @Test fun appPickerNeverShowsAZeroCount() {
        rule.setContent { CompanionTheme {
            NotificationConsentScreen(HandsNotificationState(enabled = true), agents, accessGranted = true, onSave = {}, onClose = {})
        } }
        rule.onNodeWithTag("hands.notifications.apps").performScrollTo().performClick()
        rule.onNodeWithTag("device.stream.apps.count").assertTextEquals("No apps selected")
        assertTrue(rule.onAllNodesWithText("0 apps", substring = true).fetchSemanticsNodes().isEmpty())
    }
}
