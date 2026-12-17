package app.hermes.hands

import android.Manifest
import android.app.Application
import android.app.NotificationManager
import android.content.Intent
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.core.app.ApplicationProvider
import app.hermes.companion.design.CompanionTheme
import app.hermes.hands.engine.ShizukuStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class HandsAlwaysOnTest {

    @Test fun alwaysOnStartsHostOnBootWhenEnabledAndNeverAutoArms() {
        val ctx = ApplicationProvider.getApplicationContext<Application>()
        shadowOf(ctx).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        shadowOf(ctx.getSystemService(NotificationManager::class.java)).setNotificationsEnabled(true)

        HandsAlwaysOn.setEnabled(ctx, true)
        assertTrue(HandsAlwaysOn.isEnabled(ctx))
        assertFalse(HandsAlwaysOn.isManuallyStopped(ctx))

        HandsBootReceiver().onReceive(ctx, Intent(Intent.ACTION_BOOT_COMPLETED))
        val started = shadowOf(ctx).nextStartedService
        assertNotNull("Always-on boot should start HandsHostService", started)
        assertEquals(HandsHostService::class.java.name, started?.component?.className)
    }

    @Test fun manualStopSuppressesBootAutoRestartUntilReenabled() {
        val ctx = ApplicationProvider.getApplicationContext<Application>()
        shadowOf(ctx).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        shadowOf(ctx.getSystemService(NotificationManager::class.java)).setNotificationsEnabled(true)

        HandsAlwaysOn.setEnabled(ctx, true)
        HandsAlwaysOn.setManuallyStopped(ctx, true)

        HandsBootReceiver().onReceive(ctx, Intent(Intent.ACTION_MY_PACKAGE_REPLACED))
        assertNull("Manual Stop should stay stopped across update/boot", shadowOf(ctx).nextStartedService)

        HandsAlwaysOn.setEnabled(ctx, true)
        assertFalse(HandsAlwaysOn.isManuallyStopped(ctx))
        HandsBootReceiver().onReceive(ctx, Intent(Intent.ACTION_MY_PACKAGE_REPLACED))
        assertNotNull(shadowOf(ctx).nextStartedService)
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w360dp-h800dp-night-xhdpi", application = Application::class)
class HandsAlwaysOnUiTest {
    @get:Rule val rule = createAndroidComposeRule<androidx.activity.ComponentActivity>()

    @Test fun sessionDisplaysAlwaysOnSwitchAndBatteryExemptionAction() {
        var toggledTo: Boolean? = null
        var batteryClicks = 0
        rule.setContent {
            CompanionTheme {
                HandsScreen(
                    state = HandsState(serving = true, alwaysOn = true, batteryUnrestricted = false),
                    engine = ShizukuStatus(),
                    clients = emptyList(),
                    onStart = {},
                    onStopService = {},
                    onAllow = {},
                    onDisarm = {},
                    onBackend = {},
                    onTarget = {},
                    onShizuku = {},
                    onOpenShizuku = {},
                    onAccessibility = {},
                    onOverlay = {},
                    onStartScreen = {},
                    onCreateToken = {},
                    onRevoke = {},
                    onProtect = {},
                    onAlwaysOn = { toggledTo = it },
                    onBatteryOptimization = { batteryClicks++ },
                )
            }
        }
        rule.onNodeWithTag("hands.always_on.toggle").performScrollTo().assertIsDisplayed().performClick()
        assertEquals(false, toggledTo)
        rule.onNodeWithTag("hands.always_on.battery").performScrollTo().assertIsDisplayed().performClick()
        assertEquals(1, batteryClicks)
        rule.onTab("Recorder").assertDoesNotExist()
    }
}
