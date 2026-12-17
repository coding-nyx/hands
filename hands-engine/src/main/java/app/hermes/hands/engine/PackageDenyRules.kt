package app.hermes.hands.engine

/**
 * Packages the privileged service must never install over, uninstall or replace. The list arrives with the command from
 * Hands (the owner's protected apps, Hands itself and the guarded system apps) and is re-checked here, against the
 * package name inside the APK the service is about to install, because Hands cannot always read that file itself.
 * A rule matches the package and anything below it (`com.android.settings` also covers `com.android.settings.intelligence`);
 * a rule ending in `.*` is a prefix.
 */
object PackageDenyRules {
    /**
     * Reported by the service in `status()`. Hands refuses to send an install or silent uninstall to a service that does
     * not report it (an older service would ignore the deny list and act on the command).
     */
    const val GUARD_VERSION = 1

    fun matches(pkg: String, rules: Collection<String>): Boolean {
        val p = pkg.trim().lowercase()
        if (p.isEmpty()) return false
        return rules.any { raw ->
            val rule = raw.trim().lowercase()
            when {
                rule.isEmpty() -> false
                rule.endsWith(".*") -> p.startsWith(rule.removeSuffix("*")) || p == rule.removeSuffix(".*")
                else -> p == rule || p.startsWith("$rule.")
            }
        }
    }

    /**
     * The list from the wire, or null when it is absent **or empty**: Hands always sends at least itself and the guarded
     * system apps, so an empty list means something dropped it and the privileged service must refuse rather than act
     * with no protection.
     */
    fun fromJson(array: org.json.JSONArray?): List<String>? =
        array?.let { a -> (0 until a.length()).mapNotNull { a.optString(it).takeIf(String::isNotBlank) } }?.takeIf { it.isNotEmpty() }
}
