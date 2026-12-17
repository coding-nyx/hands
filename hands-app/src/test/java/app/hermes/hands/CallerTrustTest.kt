package app.hermes.hands

import android.app.Application
import android.content.pm.PackageInfo
import android.content.pm.Signature
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import app.hermes.hands.CallerTrust.Verdict

/** The approval screen never trusts an app's label: only the package and the signing key count. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class CallerTrustTest {
    @Test fun theRealCompanionSignedWithTheSameKeyIsVerified() {
        assertEquals(Verdict.VERIFIED_COMPANION, CallerTrust.evaluate("app.hermes.companion", "Hermes Companion", sameSigner = true))
        assertEquals(Verdict.VERIFIED_COMPANION, CallerTrust.evaluate("app.hermes.companion.preview", "Hermes Companion Preview", sameSigner = true))
    }

    @Test fun anAppThatOnlyCopiesTheLabelIsNeverVerified() {
        assertEquals(Verdict.UNVERIFIED_LOOKALIKE, CallerTrust.evaluate("com.evil.app", "Hermes Companion", sameSigner = false))
        // Even if it somehow shared the key, a different package is not the Companion app.
        assertEquals(Verdict.UNVERIFIED_LOOKALIKE, CallerTrust.evaluate("com.evil.app", "Hermes Companion", sameSigner = true))
        assertEquals(Verdict.UNVERIFIED_LOOKALIKE, CallerTrust.evaluate("com.evil.app", "HERMES companion", sameSigner = false))
    }

    @Test fun theCompanionPackageWithAnotherKeyGetsTheSameWarningBecauseAnImpostorCanTakeThatPackageName() {
        // With the real Companion absent, any app can be installed as app.hermes.companion under its own key.
        for (pkg in listOf("app.hermes.companion", "app.hermes.companion.preview"))
            for (label in listOf("Companion", "Hermes Companion"))
                assertEquals("$pkg / $label", Verdict.UNVERIFIED_LOOKALIKE, CallerTrust.evaluate(pkg, label, sameSigner = false))
    }

    @Test fun otherAppsGetNoBadgeAndNoWarning() {
        assertEquals(Verdict.OTHER, CallerTrust.evaluate("com.example.notes", "Notes", sameSigner = true))
        assertEquals(Verdict.OTHER, CallerTrust.evaluate("com.example.notes", "Notes", sameSigner = false))
    }

    @Test fun signatureMatchComesFromAndroidNotFromTheCaller() {
        val pm = RuntimeEnvironment.getApplication().packageManager
        fun install(pkg: String, key: String) = shadowOf(pm).installPackage(PackageInfo().apply {
            packageName = pkg; signatures = arrayOf(Signature(key.toByteArray()))
        })
        install("app.hermes.hands", "aa11"); install("app.hermes.companion", "aa11"); install("com.evil.app", "bb22")
        assertTrue(CallerTrust.sameSigner(pm, "app.hermes.hands", "app.hermes.companion"))
        assertFalse(CallerTrust.sameSigner(pm, "app.hermes.hands", "com.evil.app"))
        assertFalse("an unknown package never matches", CallerTrust.sameSigner(pm, "app.hermes.hands", "not.installed"))
    }
}
