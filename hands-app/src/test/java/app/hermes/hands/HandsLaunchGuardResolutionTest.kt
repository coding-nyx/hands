package app.hermes.hands

import android.app.Application
import android.content.Context
import android.content.pm.ActivityInfo
import android.content.pm.ResolveInfo
import android.content.Intent
import android.net.Uri
import java.io.File
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * The resolve net with Android's own resolver (nothing injected), and the manifest entries it depends on: without
 * `<queries>` for the guarded packages Android 11+ hides them and resolution finds nothing.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class HandsLaunchGuardResolutionTest {
    private val ctx: Context get() = RuntimeEnvironment.getApplication()
    private fun tools() = HandsPackageIntentTools(ctx, isProtectedPackage = { it == ctx.packageName }, runShell = null)

    private fun resolvesTo(intent: Intent, pkg: String) {
        shadowOf(ctx.packageManager).addResolveInfoForIntent(intent, ResolveInfo().apply {
            activityInfo = ActivityInfo().apply { packageName = pkg; name = "$pkg.Main" }
        })
    }

    @Test fun anImplicitLinkThatAndroidResolvesToSettingsOrTheInstallerIsRefused() {
        for ((index, pkg) in LaunchGuard.GUARDED_PACKAGES.withIndex()) {
            val uri = "https://example.com/page$index"
            resolvesTo(Intent(Intent.ACTION_VIEW, Uri.parse(uri)), pkg)
            val failure = runCatching { tools().execute("device.open_uri", JSONObject().put("uri", uri)) {} }.exceptionOrNull()
            assertEquals("resolving to $pkg", "protected_package", failure?.message)
            assertNull(shadowOf(ctx as Application).nextStartedActivity)
        }
    }

    @Test fun anIntentWhoseOnlyResolutionIsHandsItselfIsRefused() {
        val intent = Intent("com.example.PRIVATE_ACTION")
        resolvesTo(intent, ctx.packageName)
        val failure = runCatching { tools().execute("device.intent.launch", JSONObject().put("action", "com.example.PRIVATE_ACTION")) {} }.exceptionOrNull()
        assertEquals("protected_package", failure?.message)
    }

    @Test fun anOrdinaryResolutionStillLaunches() {
        val uri = "https://example.com/ok"
        resolvesTo(Intent(Intent.ACTION_VIEW, Uri.parse(uri)), "com.example.browser")
        assertTrue(tools().execute("device.open_uri", JSONObject().put("uri", uri)) {}!!.getBoolean("opened"))
    }

    @Test fun theManifestDeclaresEveryGuardedPackageForQueriesAndNeverQueryAllPackages() {
        val manifest = File("src/main/AndroidManifest.xml").readText()
        for (pkg in LaunchGuard.GUARDED_PACKAGES) assertTrue("$pkg missing from <queries>", manifest.contains("<package android:name=\"$pkg\""))
        assertFalse("QUERY_ALL_PACKAGES must not be requested", manifest.contains("QUERY_ALL_PACKAGES"))
    }
}
