package app.hermes.hands

import android.app.Application
import android.content.Context
import app.hermes.hands.engine.ShizukuController
import java.io.File
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements

/** The running HandsRuntime's open_app, install and uninstall guard, including how an APK is read and copied. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, instrumentedPackages = ["app.hermes.hands"],
    shadows = [HandsRuntimePackageGuardTest.NoCredentials::class])
class HandsRuntimePackageGuardTest {
    @Implements(ClientTokens::class, isInAndroidSdk = false)
    class NoCredentials {
        @Implementation fun __constructor__(context: Context) = Unit
        @Implementation fun clients(): List<ClientTokens.Client> = emptyList()
    }

    private val ctx: Context get() = RuntimeEnvironment.getApplication()
    private lateinit var runtime: HandsRuntime
    private lateinit var dir: File

    @Before fun setUp() {
        ctx.getSharedPreferences("hands.settings", Context.MODE_PRIVATE).edit().clear().commit()
        runtime = HandsRuntime(ctx, ShizukuController(ctx))
        // The "APK" is a text file whose content is the package name inside it.
        runtime.archivePackageName = { path -> File(path).takeIf { it.isFile }?.readText()?.trim()?.takeIf { it.isNotEmpty() } }
        dir = File(ctx.cacheDir, "test-apks").also { it.deleteRecursively(); it.mkdirs() }
    }

    private fun apk(inside: String?): File = File(dir, "app-${System.nanoTime()}.apk").also { if (inside != null) it.writeText(inside) else it.writeText("") }
    private fun guard(action: String, args: JSONObject, bound: Boolean = false, serviceGuards: Boolean = true): Result<JSONObject> =
        runCatching { runtime.guardPackageAction(action, args, bound) { serviceGuards } }
    private fun code(result: Result<*>) = result.exceptionOrNull()?.message
    private fun stagedFiles() = File(ctx.cacheDir, "hands-install").listFiles().orEmpty().toList()

    @Test fun openAppRefusesGuardedHandsAndOwnerProtectedPackages() {
        runtime.protect(setOf("com.bank.app"))
        for (pkg in listOf("com.android.settings", "com.android.packageinstaller", "com.google.android.permissioncontroller", ctx.packageName, "com.bank.app"))
            assertEquals(pkg, "protected_package", code(guard("device.open_app", JSONObject().put("package", pkg))))
        assertTrue(guard("device.open_app", JSONObject().put("package", "com.example.notes")).isSuccess)
    }

    @Test fun uninstallRefusesTheSameTargetsOnBothPaths() {
        runtime.protect(setOf("com.bank.app"))
        for (pkg in listOf("com.android.settings", "com.google.android.packageinstaller", ctx.packageName, "com.bank.app")) {
            assertEquals(pkg, "protected_package", code(guard("device.apps.uninstall", JSONObject().put("package", pkg))))
            assertEquals(pkg, "protected_package", code(guard("device.apps.uninstall", JSONObject().put("package", pkg).put("silent", true), bound = true)))
        }
    }

    @Test fun aSilentUninstallNeedsAServiceThatEnforcesTheListAndGetsTheOwnListNotTheAgents() {
        val args = JSONObject().put("package", "com.example.old").put("silent", true).put("deny_packages", JSONArray())
        assertEquals("guard_unavailable", code(guard("device.apps.uninstall", args, bound = true, serviceGuards = false)))
        val sent = guard("device.apps.uninstall", args, bound = true).getOrThrow()
        val rules = (0 until sent.getJSONArray("deny_packages").length()).map { sent.getJSONArray("deny_packages").getString(it) }
        assertTrue("the agent's empty list was replaced", rules.containsAll(LaunchGuard.GUARDED_PACKAGES + ctx.packageName))
        assertEquals("the original arguments are untouched", 0, args.getJSONArray("deny_packages").length())
    }

    @Test fun anInstallFromAFileChecksTheNameInsideTheApk() {
        for (inside in listOf("com.android.settings", "com.android.packageinstaller", "com.google.android.permissioncontroller", ctx.packageName)) {
            assertEquals(inside, "protected_package", code(guard("device.apps.install", JSONObject().put("path", apk(inside).path))))
        }
        assertEquals("an APK whose name cannot be read is refused", "apk_unreadable", code(guard("device.apps.install", JSONObject().put("path", apk(null).path))))
        assertEquals("a missing file too", "apk_unreadable", code(guard("device.apps.install", JSONObject().put("path", File(dir, "missing.apk").path))))
        assertEquals("protected_package", code(guard("device.apps.install", JSONObject().put("package", "com.android.settings"))))
        assertTrue("nothing is left behind after a refusal", stagedFiles().isEmpty())
    }

    @Test fun anAllowedInstallIsDoneFromAPrivateCopyThatLaterChangesToTheOriginalCannotAffect() {
        val original = apk("com.example.app")
        val forwarded = guard("device.apps.install", JSONObject().put("path", original.path)).getOrThrow()
        val staged = File(forwarded.getString("path"))
        assertNotEquals("the installer is given the copy, not the original", original.path, staged.path)
        assertEquals(File(ctx.cacheDir, "hands-install").path, staged.parentFile!!.path)
        assertEquals("com.example.app", staged.readText())
        original.writeText("com.android.settings") // swapped after the check
        assertEquals("the copy is unchanged", "com.example.app", staged.readText())
        assertEquals("com.example.app", runtime.archivePackageName(staged.path))
    }

    @Test fun eachInstallGetsItsOwnCopyAndAnotherInstallNeverRemovesOne() {
        val first = File(guard("device.apps.install", JSONObject().put("path", apk("com.example.one").path)).getOrThrow().getString("path"))
        val second = File(guard("device.apps.install", JSONObject().put("path", apk("com.example.two").path)).getOrThrow().getString("path"))
        assertNotEquals(first.path, second.path)
        assertTrue("the first install may still be waiting for the person to tap Install", first.exists() && second.exists())
    }

    @Test fun onlyCopiesOlderThanAnHourAreSweptAndOnlyByThatRule() {
        var now = 10L * 3_600_000
        runtime.wallClock = { now }
        val fresh = File(guard("device.apps.install", JSONObject().put("path", apk("com.example.fresh").path)).getOrThrow().getString("path"))
        val old = File(guard("device.apps.install", JSONObject().put("path", apk("com.example.old").path)).getOrThrow().getString("path"))
        fresh.setLastModified(now - 59 * 60_000); old.setLastModified(now - 61 * 60_000)
        runtime.sweepStagedApks()
        assertTrue("59 minutes old stays", fresh.exists()); assertFalse("61 minutes old goes", old.exists())
        now += 2 * 3_600_000L
        guard("device.apps.install", JSONObject().put("path", apk("com.example.next").path)).getOrThrow() // staging sweeps too
        assertFalse(fresh.exists())
    }

    @Test fun aRefusedInstallLeavesNoCopy() {
        guard("device.apps.install", JSONObject().put("path", apk("com.android.settings").path))
        assertTrue(stagedFiles().isEmpty())
    }

    @Test fun anInstallThroughShizukuNeedsAGuardCapableServiceAndGetsTheDenyList() {
        val args = JSONObject().put("path", apk("com.example.app").path).put("deny_packages", JSONArray().put("nothing"))
        assertEquals("guard_unavailable", code(guard("device.apps.install", args, bound = true, serviceGuards = false)))
        val sent = guard("device.apps.install", args, bound = true).getOrThrow()
        val rules = (0 until sent.getJSONArray("deny_packages").length()).map { sent.getJSONArray("deny_packages").getString(it) }
        assertTrue(rules.containsAll(LaunchGuard.GUARDED_PACKAGES + ctx.packageName)); assertFalse("nothing" in rules)
        assertEquals("the service reads the original path itself", args.getString("path"), sent.getString("path"))
    }

    @Test fun throughShizukuANameHandsCanReadIsStillCheckedHereFirstAndAnUnreadablePathIsLeftToTheService() {
        assertEquals("protected_package", code(guard("device.apps.install", JSONObject().put("path", apk("com.android.settings").path), bound = true)))
        // Hands may not be able to read a file the shell user can; the service checks it on its own copy.
        val unreadable = JSONObject().put("path", "/data/local/tmp/other.apk")
        assertEquals("/data/local/tmp/other.apk", guard("device.apps.install", unreadable, bound = true).getOrThrow().getString("path"))
        assertEquals("protected_package", code(guard("device.apps.install", JSONObject().put("package", "com.android.settings"), bound = true)))
        assertTrue(guard("device.apps.install", JSONObject().put("url", "https://example.com/a.apk"), bound = true).getOrThrow().has("deny_packages"))
    }

    @Test fun otherActionsPassThroughUntouched() {
        val args = JSONObject().put("x", 1)
        assertSame(args, guard("device.click", args).getOrThrow())
    }

    private val viaShizukuCalls = mutableListOf<JSONObject>()
    private val viaInstallerCalls = mutableListOf<JSONObject>()
    private fun run(action: String, args: JSONObject, bound: () -> Boolean): Result<JSONObject> = runCatching {
        runtime.runPackageAction(action, args, bound, { true },
            { viaShizukuCalls += it; JSONObject().put("ok", true).put("via", "shizuku") }, { viaInstallerCalls += it; JSONObject().put("ok", true).put("via", "installer") })
    }

    @Test fun shizukuDroppingAfterTheGuardRefusesTheInstallInsteadOfUsingTheUnstagedPath() {
        val original = apk("com.example.app")
        val reads = java.util.concurrent.atomic.AtomicInteger()
        // Bound when the guard looks, gone by the time of dispatch.
        val result = run("device.apps.install", JSONObject().put("path", original.path)) { reads.incrementAndGet() == 1 }
        assertEquals("guard_unavailable", code(result))
        assertTrue("nothing was dispatched on either path", viaShizukuCalls.isEmpty() && viaInstallerCalls.isEmpty())
        assertTrue("and no staged copy was left for an install that did not happen", stagedFiles().isEmpty())
    }

    @Test fun shizukuAppearingAfterTheGuardAlsoRefuses() {
        val reads = java.util.concurrent.atomic.AtomicInteger()
        val result = run("device.apps.install", JSONObject().put("path", apk("com.example.app").path)) { reads.incrementAndGet() > 1 }
        assertEquals("guard_unavailable", code(result)); assertTrue(viaShizukuCalls.isEmpty() && viaInstallerCalls.isEmpty())
        assertTrue("the copy staged for the installer path is removed again", stagedFiles().isEmpty())
    }

    @Test fun aSteadyStateGoesDownTheMatchingPathWithTheCheckedArguments() {
        val unbound = run("device.apps.install", JSONObject().put("path", apk("com.example.app").path)) { false }.getOrThrow()
        assertEquals("installer", unbound.getString("via"))
        assertTrue("the installer got the staged copy", viaInstallerCalls.single().getString("path").startsWith(File(ctx.cacheDir, "hands-install").path))
        val bound = run("device.apps.install", JSONObject().put("path", apk("com.example.app").path)) { true }.getOrThrow()
        assertEquals("shizuku", bound.getString("via")); assertTrue(viaShizukuCalls.single().has("deny_packages"))
    }

    @Test fun uninstallFollowsTheSameRule() {
        val flips = java.util.concurrent.atomic.AtomicInteger()
        assertEquals("guard_unavailable", code(run("device.apps.uninstall", JSONObject().put("package", "com.example.old").put("silent", true)) { flips.incrementAndGet() == 1 }))
        assertTrue(viaShizukuCalls.isEmpty() && viaInstallerCalls.isEmpty())
        assertEquals("shizuku", run("device.apps.uninstall", JSONObject().put("package", "com.example.old").put("silent", true)) { true }.getOrThrow().getString("via"))
        assertEquals("installer", run("device.apps.uninstall", JSONObject().put("package", "com.example.old")) { true }.getOrThrow().getString("via"))
        assertEquals("protected_package", code(run("device.apps.uninstall", JSONObject().put("package", "com.android.settings")) { true }))
    }
}
