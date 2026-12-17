package app.hermes.hands

import app.hermes.hands.engine.PackageDenyRules
import org.json.JSONArray
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** open_app, install and uninstall share one rule: never the owner's protected apps, Hands, Settings, installers or permission screens. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
class HandsPackageActionGuardTest {
    private val owner = setOf("com.bank.app", "com.vault.*")
    private val self = "app.hermes.hands"

    private fun refused(pkg: String) = runCatching { LaunchGuard.requireAllowed(pkg, owner, self) }.exceptionOrNull()?.message == "protected_package"

    @Test fun refusesEveryKindOfProtectedTarget() {
        for (pkg in listOf("com.bank.app", "com.vault.mobile", self, "com.android.settings", "com.android.settings.intelligence", "COM.ANDROID.SETTINGS",
            "com.android.packageinstaller", "com.google.android.packageinstaller", "com.samsung.android.packageinstaller",
            "com.android.permissioncontroller", "com.google.android.permissioncontroller", "com.samsung.android.settings"))
            assertTrue(pkg, refused(pkg))
    }

    @Test fun allowsOrdinaryAppsAndLookAlikeNames() {
        for (pkg in listOf("com.example.notes", "com.android.settingsfake", "com.android.chrome", "org.telegram.messenger", ""))
            assertFalse(pkg, refused(pkg))
    }

    @Test fun theDenyListSentToTheInstallerServiceHasAllThreeSources() {
        val rules = LaunchGuard.denyRules(owner, self)
        assertTrue(rules.containsAll(owner + self + LaunchGuard.GUARDED_PACKAGES))
    }

    @Test fun theServiceMatchesThePackageInsideAnApkAgainstThoseRules() {
        val rules = LaunchGuard.denyRules(owner, self)
        for (inside in listOf("app.hermes.hands", "com.android.settings", "com.android.packageinstaller", "com.bank.app", "com.vault.x", "com.android.permissioncontroller.x"))
            assertTrue(inside, PackageDenyRules.matches(inside, rules))
        for (inside in listOf("com.example.app", "com.android.settingsfake", ""))
            assertFalse(inside, PackageDenyRules.matches(inside, rules))
    }

    @Test fun theListSurvivesJsonAndAnAbsentListMeansNoCheckRequested() {
        val json = JSONArray(LaunchGuard.denyRules(owner, self))
        assertEquals(LaunchGuard.denyRules(owner, self).toSet(), PackageDenyRules.fromJson(json)!!.toSet())
        assertNull(PackageDenyRules.fromJson(null))
        assertNull("an empty list is a missing list: the service must refuse, not act unprotected", PackageDenyRules.fromJson(JSONArray()))
        assertNull(PackageDenyRules.fromJson(JSONArray().put("").put("  ")))
        assertNotNull(PackageDenyRules.fromJson(JSONArray().put("app.hermes.hands")))
    }
}
