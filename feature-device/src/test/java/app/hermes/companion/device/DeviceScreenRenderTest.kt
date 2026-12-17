package app.hermes.companion.device

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.*
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.unit.dp
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import app.hermes.companion.design.CompanionTheme
import app.hermes.companion.model.DeviceArm
import app.hermes.companion.model.PairingPhase
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [31], qualifiers = "w360dp-h720dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class DeviceScreenRenderTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    private fun assertNoLocalControls() {
        listOf("device.arm.go", "device.a11y.enable", "device.notify.enable", "device.permission.a11y",
            "device.permission.overlay", "device.sms.open", "device.nls.enable").forEach {
            rule.onNodeWithTag(it).assertDoesNotExist()
        }
    }

    @Test fun unconnectedOffersHandsWithoutResurrectingLegacyControl() {
        var connections = 0; var opens = 0; var legacy = 0
        rule.setContent { CompanionTheme {
            DeviceScreen(PairingPhase.PAIRED, "", "phone", deviceProfileId = "coder", error = null,
                arm = DeviceArm.ARMED, armPending = true, a11yBound = true, notifyGranted = true, overlayGranted = true,
                onPair = {}, onCancel = {}, onRevoke = {}, onArm = { legacy++ }, onEnableA11y = { legacy++ },
                onEnableNls = { legacy++ }, onConnectHands = { connections++ }, onOpenHands = { opens++ })
        } }
        rule.onNodeWithTag("device.hands.status").assertTextContains("Connect Hands to let Hermes use this phone")
        assertNoLocalControls()
        rule.onNodeWithTag("device.hands.disarm").assertDoesNotExist()
        rule.onNodeWithTag("device.hands.connect").performScrollTo().performClick()
        rule.onNodeWithTag("device.hands.launch").performScrollTo().performClick()
        assertEquals(1, connections); assertEquals(1, opens); assertEquals(0, legacy)
        capture("device-hands-unconnected-light")
    }

    @Test fun connectedAndUnavailableStatusNeverOffersLocalFallback() {
        val reachable = mutableStateOf(true)
        var opens = 0; var arms = 0
        rule.setContent { CompanionTheme {
            DeviceScreen(PairingPhase.PAIRED, "", "phone", deviceProfileId = "coder", error = null,
                externalHands = true, externalHandsReachable = reachable.value,
                externalHandsBackend = "shizuku", externalHandsTarget = "agent",
                onPair = {}, onCancel = {}, onRevoke = {}, onArm = { arms++ }, onOpenHands = { opens++ })
        } }
        rule.onNodeWithTag("device.hands.status").assertTextContains("Connected · control is off")
        rule.onNodeWithTag("device.hands.launch").performScrollTo().performClick()
        rule.runOnIdle { reachable.value = false }
        rule.onNodeWithTag("device.hands.status").assertTextContains("Control status unknown")
        rule.onNodeWithTag("device.hands.lastseen").assertTextContains("Hands hasn't answered yet.")
        rule.onNodeWithTag("device.hands.connect").assertDoesNotExist()
        assertNoLocalControls(); assertEquals(1, opens); assertEquals(0, arms)
    }

    @Test fun anUnreadableHandsIsUnknownNotOffAndTheCauseIsShownOnce() {
        val cause = "Companion can't reach Hands. Open Hands to start it."
        rule.setContent { CompanionTheme {
            DeviceScreen(PairingPhase.PAIRED, "", "phone", deviceProfileId = "coder", error = null,
                externalHands = true, externalHandsReachable = false, externalHandsError = cause,
                externalHandsControlUnknown = true, externalHandsLastKnownOn = true, externalHandsLastSeenMinutes = 5,
                onPair = {}, onCancel = {}, onRevoke = {})
        } }
        val status = rule.onNodeWithTag("device.hands.status")
        status.assertTextContains("Control status unknown")
        status.assert(androidx.compose.ui.test.SemanticsMatcher.expectValue(
            androidx.compose.ui.semantics.SemanticsProperties.StateDescription, "Control status unknown"))
        rule.onNodeWithTag("device.hands.lastseen").assertTextContains("Last seen with control on, 5 min ago.")
        rule.onAllNodesWithText(cause, substring = true).assertCountEquals(1)
        rule.onAllNodesWithText("Can't reach Hands", substring = true, ignoreCase = true).assertCountEquals(1)
        rule.onNodeWithText("Control off", substring = true).assertDoesNotExist()
        rule.onNodeWithTag("device.hands.disarm").assertDoesNotExist()
        capture("device-hands-unknown-light")
    }

    @Test fun lastSeenReadsInPlainUnits() {
        assertEquals("Hands hasn't answered yet.", lastSeenText(null, null))
        assertEquals("Last seen with control off, less than a minute ago.", lastSeenText(false, 0))
        assertEquals("Last seen with control on, 59 min ago.", lastSeenText(true, 59))
        assertEquals("Last seen with control on, 3 h ago.", lastSeenText(true, 190))
        assertEquals("Last seen with control off, 3 days ago.", lastSeenText(false, 3 * 24 * 60 + 5))
    }

    @Test fun actualHandsArmOffersStopAndPrivacyPauseRemainsVisible() {
        val privacy = mutableStateOf(false)
        var stops = 0
        rule.setContent { CompanionTheme {
            DeviceScreen(PairingPhase.PAIRED, "", "phone", deviceProfileId = "coder", error = null,
                externalHands = true, externalHandsReachable = true, externalHandsArmed = true,
                externalHandsPrivacy = privacy.value, externalHandsA11y = false,
                onPair = {}, onCancel = {}, onRevoke = {}, onDisarm = { stops++ })
        } }
        rule.onNodeWithTag("device.hands.status").assertTextContains("Control is on in Hands")
        rule.onNodeWithTag("device.hands.disarm").performScrollTo().performClick()
        assertEquals(1, stops)
        rule.runOnIdle { privacy.value = true }
        rule.onNodeWithTag("device.hands.status").assertTextContains("Paused while you enter something private")
        assertNoLocalControls()
    }

    @Test fun gatewayPairingNeedsExplicitApprovalAndDoesNotGrantControl() {
        var approves = 0; var cancels = 0; var arms = 0
        rule.setContent { CompanionTheme {
            DeviceScreen(PairingPhase.WAITING, "123456", null, deviceProfileId = null, error = null,
                onPair = {}, onCancel = { cancels++ }, onRevoke = {}, onApprove = { approves++ }, onArm = { arms++ })
        } }
        rule.onNodeWithTag("device.pair.code").performScrollTo().assertTextContains("123456")
        assertEquals(0, approves)
        rule.onNodeWithTag("device.pair.approve").performScrollTo().performClick()
        rule.onNodeWithTag("device.pair.cancel").performScrollTo().performClick()
        assertEquals(1, approves); assertEquals(1, cancels); assertEquals(0, arms)
    }

    @Test fun gatewayIdentityRenameAndRepairRemainTransportOnly() {
        var name: String? = null; var repairs = 0; var arms = 0
        rule.setContent { CompanionTheme {
            DeviceScreen(PairingPhase.PAIRED, "", "phone", deviceLabel = "Old name", deviceProfileId = "coder", error = null,
                onPair = {}, onCancel = {}, onRevoke = {}, onRenameDevice = { name = it },
                onRepair = { repairs++ }, onArm = { arms++ })
        } }
        rule.onNodeWithTag("device.identity").performScrollTo().performClick()
        rule.onNodeWithTag("device.label").performScrollTo().performTextReplacement("My phone")
        rule.onNodeWithTag("device.label.save").performScrollTo().performClick()
        assertEquals("My phone", name)
        rule.onNodeWithTag("device.repair").performScrollTo().performClick()
        assertEquals(1, repairs); assertEquals(0, arms)
        rule.onNodeWithTag("device.id").performScrollTo().assertTextContains("phone")
    }

    @Test fun aDroppedPhoneLaneSaysSoAndOffersPairAgain() {
        var repairs = 0
        var laneOpen by mutableStateOf(false)
        rule.setContent { CompanionTheme {
            DeviceScreen(PairingPhase.PAIRED, "", "phone", deviceProfileId = "coder", error = null, laneOpen = laneOpen,
                onPair = {}, onCancel = {}, onRevoke = {}, onRepair = { repairs++ })
        } }
        rule.onNodeWithTag("device.lane").assertIsDisplayed()
        rule.onNodeWithText("Phone control is reconnecting").assertIsDisplayed()
        rule.onNodeWithTag("device.lane.repair").assertHeightIsAtLeast(48.dp).performClick()
        assertEquals(1, repairs)
        // Once the lane is open again the line goes away.
        laneOpen = true
        rule.waitForIdle()
        rule.onNodeWithTag("device.lane").assertDoesNotExist()
    }

    @Test fun noLaneLineBeforePairingOrWhileConnected() {
        rule.setContent { CompanionTheme {
            DeviceScreen(PairingPhase.IDLE, "", null, deviceProfileId = null, error = null, laneOpen = false,
                onPair = {}, onCancel = {}, onRevoke = {})
        } }
        rule.onNodeWithTag("device.lane").assertDoesNotExist()
    }

    @Test fun phoneProfileRowAppearsOnlyWhenItDiffersFromTheChatAgent() {
        var chatAgent by mutableStateOf<String?>("coder")
        rule.setContent { CompanionTheme {
            DeviceScreen(PairingPhase.PAIRED, "", "phone", deviceProfileId = "coder", error = null, laneOpen = true, chatAgentId = chatAgent,
                onPair = {}, onCancel = {}, onRevoke = {})
        } }
        // Same agent as the header: nothing repeated.
        rule.onNodeWithTag("device.profile").assertDoesNotExist()
        chatAgent = "research"
        rule.waitForIdle()
        rule.onNodeWithTag("device.profile").assertIsDisplayed()
        rule.onNodeWithText("Hermes profile").assertIsDisplayed()
        rule.onNodeWithText("coder").assertIsDisplayed()
    }

    @Test fun pairingRemovalRequiresConfirmationAndCancelPreservesPairing() {
        var revoked = 0
        rule.setContent { CompanionTheme {
            DeviceScreen(PairingPhase.PAIRED, "", "phone", deviceProfileId = "coder", error = null,
                onPair = {}, onCancel = {}, onRevoke = { revoked++ })
        } }
        rule.onNodeWithTag("device.identity").performScrollTo().performClick()
        rule.onNodeWithTag("device.revoke").performScrollTo().performClick()
        assertEquals(0, revoked)
        rule.onNodeWithText("Cancel").performClick()
        rule.onNodeWithTag("device.revoke").performScrollTo().performClick()
        rule.onNodeWithTag("device.revoke.confirm").performClick()
        assertEquals(1, revoked)
    }

    @Test fun notificationDestinationUsesExplicitGatewayAndProfileChoices() {
        var host: String? = null; var profile: String? = null; var opened = 0
        rule.setContent { CompanionTheme {
            DeviceScreen(PairingPhase.PAIRED, "", "phone", deviceProfileId = "coder", error = null,
                externalHands = true, notifStreamOrigin = "https://lab.example", notifStreamProfile = "assistant",
                pairedHosts = listOf("https://lab.example", "https://raj.example"), profilesForStream = listOf("assistant", "coder"),
                onPair = {}, onCancel = {}, onRevoke = {}, onPickStreamOrigin = { host = it },
                onPickStreamProfile = { profile = it }, onOpenHands = { opened++ })
        } }
        rule.onNodeWithTag("device.stream.route").performScrollTo().assertTextContains("https://lab.example\nassistant").performClick()
        rule.onNodeWithText("https://raj.example").performScrollTo().performClick()
        rule.onAllNodesWithTag("device.stream.profile").filterToOne(hasText("coder")).performScrollTo().performClick()
        assertEquals("https://raj.example", host); assertEquals("coder", profile)
        rule.onNodeWithTag("device.details.close").performClick()
        rule.onNodeWithTag("device.stream.open").performScrollTo().performClick()
        assertEquals(1, opened); assertNoLocalControls()
    }

    @Test fun notificationForwardingCannotStartWithoutHandsAndDestination() {
        rule.setContent { CompanionTheme {
            DeviceScreen(PairingPhase.PAIRED, "", "phone", deviceProfileId = "coder", error = null,
                onPair = {}, onCancel = {}, onRevoke = {})
        } }
        rule.onNodeWithTag("device.stream").performScrollTo().assertIsNotEnabled()
        rule.onNodeWithTag("device.stream.confirm").assertDoesNotExist()
    }

    @Test @Config(qualifiers = "w360dp-h720dp-notnight-xhdpi")
    fun lightDeviceGolden() = deviceGolden("device-light")

    @Test @Config(qualifiers = "w360dp-h720dp-night-xhdpi")
    fun darkDeviceGolden() = deviceGolden("device-dark")

    @Test @Config(qualifiers = "w360dp-h720dp-notnight-xhdpi")
    fun largeTextDeviceGolden() {
        org.robolectric.RuntimeEnvironment.setFontScale(1.5f)
        try { deviceGolden("device-large-light", 1.5f) } finally { org.robolectric.RuntimeEnvironment.setFontScale(1f) }
    }

    @Test fun handsNotInstalledExplainsHowToGetIt() {
        var checks = 0
        rule.setContent { CompanionTheme {
            DeviceScreen(PairingPhase.PAIRED, "", "phone", deviceProfileId = "coder", error = null,
                handsInstalled = false, onCheckHandsInstalled = { checks++ },
                onPair = {}, onCancel = {}, onRevoke = {})
        } }
        rule.onNodeWithTag("device.hands.status").assertTextContains("Hands isn't installed on this phone")
        rule.onNodeWithTag("device.hands.get").performScrollTo().assertIsDisplayed()
        rule.onNodeWithTag("device.hands.connect").assertDoesNotExist()
        rule.onNodeWithTag("device.hands.check").performScrollTo().performClick()
        assertEquals(1, checks)
        capture("device-hands-missing-light")
    }

    private fun deviceGolden(name: String, scale: Float = 1f) {
        rule.activity.actionBar?.hide()
        rule.setContent { CompanionTheme {
            androidx.compose.runtime.CompositionLocalProvider(androidx.compose.ui.platform.LocalDensity provides androidx.compose.ui.unit.Density(2f, scale)) {
            DeviceScreen(PairingPhase.PAIRED, "", "phone", deviceProfileId = "coder", error = null,
                externalHands = true, externalHandsReachable = true,
                onPair = {}, onCancel = {}, onRevoke = {})
            }
        } }
        rule.onNodeWithTag("device.hands.status").assertTextContains("Connected", substring = true)
        capture(name)
    }

    private fun capture(name: String) {
        rule.waitForIdle()
        val view = rule.activity.window.decorView
        val bitmap = android.graphics.Bitmap.createBitmap(view.width, view.height, android.graphics.Bitmap.Config.ARGB_8888)
        rule.runOnIdle { view.draw(android.graphics.Canvas(bitmap)) }
        val file = java.io.File("build/reports/device-render/$name.png")
        file.parentFile?.mkdirs()
        file.outputStream().use { bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }
        if (name in setOf("device-light", "device-dark", "device-large-light")) assertPixelGolden(name, bitmap)
        bitmap.recycle()
    }
}
