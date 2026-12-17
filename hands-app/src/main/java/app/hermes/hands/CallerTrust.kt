package app.hermes.hands

import android.content.pm.PackageManager

/**
 * Who is asking to connect, judged by something the calling app cannot choose. The approval title shows the app's label,
 * which any app can set to "Hermes Companion"; the signature cannot be copied. Verified means the caller is a Companion
 * package signed with the same key as this Hands (both apps are built and signed together).
 */
internal object CallerTrust {
    enum class Verdict {
        /** The Companion package, signed with the same key as Hands. */
        VERIFIED_COMPANION,
        /**
         * Uses the Hermes name (or the Companion package) without the proof. This is the same warning whether it is an
         * impostor or a genuine Companion signed with another key (a test build beside a release build): Hands cannot
         * tell the two apart, because an impostor can be installed under the Companion's own package name when the real
         * one is absent. Hands does not know a debug signature of the real Companion, so it does not special-case one.
         */
        UNVERIFIED_LOOKALIKE,
        OTHER,
    }

    val COMPANION_PACKAGES = setOf("app.hermes.companion", "app.hermes.companion.preview")

    fun evaluate(callerPackage: String, label: String, sameSigner: Boolean): Verdict = when {
        callerPackage in COMPANION_PACKAGES && sameSigner -> Verdict.VERIFIED_COMPANION
        callerPackage in COMPANION_PACKAGES || label.contains("hermes", ignoreCase = true) -> Verdict.UNVERIFIED_LOOKALIKE
        else -> Verdict.OTHER
    }

    @Suppress("DEPRECATION")
    fun sameSigner(pm: PackageManager, hands: String, caller: String): Boolean =
        runCatching { pm.checkSignatures(hands, caller) == PackageManager.SIGNATURE_MATCH }.getOrDefault(false)
}
