package app.hermes.hands

import android.app.ActivityOptions
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import app.hermes.companion.domain.DeviceLanePolicy
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest

/**
 * Deep URI/Intent launching and privileged/non-privileged package inspection & management.
 */
internal class HandsPackageIntentTools(
    private val context: Context,
    private val isProtectedPackage: (String) -> Boolean,
    private val runShell: ((String) -> JSONObject)? = null,
    /** Packages an implicit intent would open, as far as Android lets Hands see. Replaceable in tests. */
    private val resolveTargets: (Intent) -> List<String> = { intent -> LaunchGuard.resolve(context, intent) },
) {
    private fun refusedPackage(pkg: String) =
        isProtectedPackage(pkg) || pkg == context.packageName || LaunchGuard.isGuardedPackage(pkg)

    /** Refuses launches that explicitly or implicitly reach a protected app, Hands itself, Settings or the package installer. */
    private fun requireLaunchAllowed(intent: Intent) {
        if (LaunchGuard.reachesGuardedSurface(intent, ::refusedPackage, resolveTargets)) throw IllegalStateException("protected_package")
    }

    fun execute(action: String, args: JSONObject, checkAllowed: () -> Unit): JSONObject? {
        if (action !in ACTIONS) return null
        checkAllowed()
        return when (action) {
            "device.open_uri" -> openUri(args)
            "device.intent.launch" -> launchIntent(args)
            "device.packages.inspect" -> inspectPackages(args)
            "device.packages.manage" -> managePackage(args)
            else -> null
        }
    }

    private fun openUri(args: JSONObject): JSONObject {
        val uriText = args.getString("uri").trim()
        require(uriText.isNotEmpty()) { "uri is required" }
        val pkg = args.optString("package").takeIf { it.isNotBlank() }?.also {
            if (refusedPackage(it)) throw IllegalStateException("protected_package")
        }
        val mime = args.optString("mime_type").takeIf { it.isNotBlank() }
        val displayId = args.optInt("display_id", 0)
        val intent = Intent(Intent.ACTION_VIEW).apply {
            if (mime != null) setDataAndType(Uri.parse(uriText), mime) else data = Uri.parse(uriText)
            if (pkg != null) setPackage(pkg)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        requireLaunchAllowed(intent)
        if (displayId > 0) {
            val cmdFn = runShell ?: throw IllegalStateException("shizuku_required")
            val pkgFlag = if (pkg != null) " -p ${shellQuote(pkg)}" else ""
            val mimeFlag = if (mime != null) " -t ${shellQuote(mime)}" else ""
            val cmd = "am start --user 0 --display $displayId --windowingMode 1 -a android.intent.action.VIEW -d ${shellQuote(uriText)}$pkgFlag$mimeFlag"
            val res = cmdFn(cmd)
            if (res.optInt("exit_code", -1) != 0) throw IllegalStateException("uri_launch_failed")
            return JSONObject().put("opened", true).put("uri", uriText).put("display_id", displayId).put("source", "shizuku")
        }

        context.startActivity(intent)
        return JSONObject().put("opened", true).put("uri", uriText).put("display_id", 0)
    }

    private fun launchIntent(args: JSONObject): JSONObject {
        val actionName = args.optString("action").takeIf { it.isNotBlank() }
        val pkg = args.optString("package").takeIf { it.isNotBlank() }?.also {
            if (refusedPackage(it)) throw IllegalStateException("protected_package")
        }
        val className = args.optString("class_name").takeIf { it.isNotBlank() }
        val dataUri = args.optString("data_uri").takeIf { it.isNotBlank() }
        val mime = args.optString("mime_type").takeIf { it.isNotBlank() }
        val broadcast = args.optBoolean("broadcast", false)
        val displayId = args.optInt("display_id", 0)
        require(actionName != null || (pkg != null && className != null) || dataUri != null) { "invalid_intent" }

        val intent = Intent().apply {
            if (actionName != null) action = actionName
            if (pkg != null && className != null) component = ComponentName(pkg, className)
            else if (pkg != null) setPackage(pkg)
            if (dataUri != null && mime != null) setDataAndType(Uri.parse(dataUri), mime)
            else if (dataUri != null) data = Uri.parse(dataUri)
            else if (mime != null) type = mime
            val extras = args.optJSONObject("extras")
            if (extras != null) {
                extras.keys().forEach { key ->
                    when (val value = extras.get(key)) {
                        is Boolean -> putExtra(key, value)
                        is Int -> putExtra(key, value)
                        is Long -> putExtra(key, value)
                        is Double -> putExtra(key, value)
                        is String -> putExtra(key, value)
                    }
                }
            }
            if (!broadcast) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        requireLaunchAllowed(intent)

        if (broadcast) {
            context.sendBroadcast(intent)
            return JSONObject().put("sent", true).put("broadcast", true)
        }

        val options = if (displayId > 0) {
            ActivityOptions.makeBasic().apply { launchDisplayId = displayId }.toBundle()
        } else null
        context.startActivity(intent, options)
        return JSONObject()
            .put("launched", true)
            .put("action", actionName.orEmpty())
            .put("package", pkg.orEmpty())
            .put("display_id", displayId)
    }

    private fun inspectPackages(args: JSONObject): JSONObject {
        val pm = context.packageManager
        val pkg = args.optString("package").takeIf { it.isNotBlank() }
        if (pkg != null) {
            val flags = PackageManager.GET_PERMISSIONS or PackageManager.GET_ACTIVITIES or PackageManager.GET_SIGNING_CERTIFICATES
            val info: PackageInfo = try {
                if (Build.VERSION.SDK_INT >= 33) {
                    pm.getPackageInfo(pkg, PackageManager.PackageInfoFlags.of(flags.toLong()))
                } else {
                    @Suppress("DEPRECATION")
                    pm.getPackageInfo(pkg, flags)
                }
            } catch (_: PackageManager.NameNotFoundException) {
                throw IllegalStateException("package_not_found")
            }
            val appInfo = info.applicationInfo
            val perms = JSONArray()
            val req = info.requestedPermissions.orEmpty()
            val reqFlags = info.requestedPermissionsFlags
            for (i in req.indices) {
                val granted = reqFlags != null && i < reqFlags.size && (reqFlags[i] and PackageInfo.REQUESTED_PERMISSION_GRANTED) != 0
                perms.put(JSONObject().put("name", req[i]).put("granted", granted))
            }
            val sigDigest = runCatching {
                val sig = info.signingInfo?.apkContentsSigners?.firstOrNull()
                sig?.let {
                    MessageDigest.getInstance("SHA-256").digest(it.toByteArray()).joinToString("") { b -> "%02x".format(b) }
                }.orEmpty()
            }.getOrDefault("")
            val launcher = pm.getLaunchIntentForPackage(pkg)?.component?.className.orEmpty()
            return JSONObject()
                .put("package", info.packageName)
                .put("label", appInfo?.loadLabel(pm)?.toString().orEmpty())
                .put("version_name", info.versionName.orEmpty())
                .put("version_code", info.longVersionCode)
                .put("enabled", appInfo?.enabled ?: false)
                .put("system_app", ((appInfo?.flags ?: 0) and ApplicationInfo.FLAG_SYSTEM) != 0)
                .put("target_sdk", appInfo?.targetSdkVersion ?: 0)
                .put("min_sdk", appInfo?.minSdkVersion ?: 0)
                .put("launcher_activity", launcher)
                .put("first_install_time_ms", info.firstInstallTime)
                .put("last_update_time_ms", info.lastUpdateTime)
                .put("signing_sha256", sigDigest)
                .put("protected", isProtectedPackage(pkg))
                .put("permissions", perms)
        }

        val query = args.optString("query").trim().lowercase()
        val includeSystem = args.optBoolean("include_system", false)
        val limit = args.optInt("limit", 120).coerceIn(1, 500)
        val installed = if (Build.VERSION.SDK_INT >= 33) {
            pm.getInstalledPackages(PackageManager.PackageInfoFlags.of(0L))
        } else {
            @Suppress("DEPRECATION")
            pm.getInstalledPackages(0)
        }
        val items = JSONArray()
        for (info in installed) {
            val appInfo = info.applicationInfo ?: continue
            val isSystem = (appInfo.flags and ApplicationInfo.FLAG_SYSTEM) != 0
            if (!includeSystem && isSystem) continue
            val label = appInfo.loadLabel(pm).toString()
            if (query.isNotEmpty() && !info.packageName.lowercase().contains(query) && !label.lowercase().contains(query)) continue
            items.put(
                JSONObject()
                    .put("package", info.packageName)
                    .put("label", label.take(120))
                    .put("version_name", info.versionName.orEmpty())
                    .put("version_code", info.longVersionCode)
                    .put("enabled", appInfo.enabled)
                    .put("system_app", isSystem)
                    .put("protected", isProtectedPackage(info.packageName)),
            )
            if (items.length() >= limit) break
        }
        return JSONObject().put("packages", items).put("count", items.length())
    }

    private fun managePackage(args: JSONObject): JSONObject {
        val pkg = args.getString("package").trim()
        require(pkg.matches(Regex("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z0-9_]+)+"))) { "invalid_package" }
        if (refusedPackage(pkg)) throw IllegalStateException("protected_package")
        val op = args.getString("operation").lowercase()
        val cmdFn = runShell ?: throw IllegalStateException("shizuku_required")

        val shellCmd = when (op) {
            "grant", "revoke" -> {
                val perm = args.getString("permission").trim()
                require(perm.matches(Regex("[A-Za-z][A-Za-z0-9_.]*"))) { "invalid_permission" }
                "pm $op ${shellQuote(pkg)} ${shellQuote(perm)}"
            }
            "force_stop" -> "am force-stop ${shellQuote(pkg)}"
            "clear_cache" -> "rm -rf /sdcard/Android/data/${shellQuote(pkg)}/cache/* 2>/dev/null; cmd package clear --cache-only --user 0 ${shellQuote(pkg)} || pm clear --cache-only ${shellQuote(pkg)}"
            "disable" -> {
                if (pkg == context.packageName) throw IllegalStateException("cannot_disable_self")
                "pm disable-user --user 0 ${shellQuote(pkg)}"
            }
            "enable" -> "pm enable ${shellQuote(pkg)}"
            else -> throw IllegalArgumentException("unsupported_package_operation")
        }
        val res = cmdFn(shellCmd)
        val ok = res.optInt("exit_code", -1) == 0
        if (!ok) throw IllegalStateException("package_manage_failed")
        return JSONObject()
            .put("ok", true)
            .put("package", pkg)
            .put("operation", op)
            .put("stdout", res.optString("stdout").trim())
    }

    private fun shellQuote(value: String): String = "'" + value.replace("'", "'\"'\"'") + "'"

    companion object {
        val ACTIONS = setOf(
            "device.open_uri",
            "device.intent.launch",
            "device.packages.inspect",
            "device.packages.manage",
        )
    }
}

/**
 * Launch targets that stay off limits to agents whatever the owner's protected list says: Hands itself, Settings, the
 * package installer and the permission screens. They are the screens that can grant access, install or remove apps, or
 * change what Hands is allowed to do. Checked on the package, the component, the action, the data (an implicit intent can
 * reach these without naming them), the selector, and on what the intent would resolve to.
 *
 * The resolve step only sees packages Hands may query: Android 11+ hides everything else, so the manifest lists every
 * guarded package in `<queries>` (and there is deliberately no QUERY_ALL_PACKAGES). Apps on the owner's protected list
 * are caught when named (package or component) but not by resolution, because they cannot be listed in advance.
 * This guard is separate from the owner's protected apps, which the owner edits on the Control tab.
 */
internal object LaunchGuard {
    /** Also declared in the manifest `<queries>`; a test keeps the two in step. */
    val GUARDED_PACKAGES = listOf(
        "com.android.settings", "com.samsung.android.settings",
        "com.android.packageinstaller", "com.google.android.packageinstaller", "com.samsung.android.packageinstaller",
        "com.android.permissioncontroller", "com.google.android.permissioncontroller",
    )
    private val GUARDED_ACTION_PREFIXES = listOf(
        "android.settings.", "com.android.settings.",
        // Permission grants and reviews, default-app and role requests, device-admin and credential screens.
        "android.content.pm.action.", "android.permission.", "com.android.permissioncontroller.",
        "android.app.role.action.", "android.app.admin.action.",
        "android.telecom.action.CHANGE_DEFAULT", "android.provider.Telephony.ACTION_CHANGE_DEFAULT",
    )
    private val GUARDED_ACTIONS = setOf(
        Intent.ACTION_DELETE, Intent.ACTION_UNINSTALL_PACKAGE, Intent.ACTION_INSTALL_PACKAGE,
        "android.intent.action.MANAGE_APP_PERMISSIONS", "android.intent.action.MANAGE_APP_PERMISSION",
        "android.intent.action.MANAGE_PERMISSIONS", "android.intent.action.MANAGE_PERMISSION_APPS",
        "android.intent.action.REVIEW_PERMISSIONS", "android.intent.action.AUTO_REVOKE_PERMISSIONS",
        "android.intent.action.APPLICATION_PREFERENCES", "android.intent.action.MANAGE_PACKAGE_STORAGE",
        "android.intent.action.VIEW_PERMISSION_USAGE", "android.intent.action.VIEW_PERMISSION_USAGE_FOR_PERIOD",
        "android.intent.action.MANAGE_UNUSED_APPS", "android.intent.action.POWER_USAGE_SUMMARY",
        "android.intent.action.MANAGE_DEFAULT_APP", "android.intent.action.SET_DEFAULT_APP",
        "android.app.action.ADD_DEVICE_ADMIN", "android.app.action.SET_NEW_PASSWORD", "android.app.action.SET_NEW_PARENT_PROFILE_PASSWORD",
        "android.app.action.START_ENCRYPTION", "android.app.action.PROVISION_MANAGED_DEVICE", "android.app.action.CONFIRM_DEVICE_CREDENTIAL",
    )
    private const val APK_MIME = "application/vnd.android.package-archive"

    fun isGuardedPackage(pkg: String): Boolean {
        val p = pkg.trim().lowercase()
        return GUARDED_PACKAGES.any { p == it || p.startsWith("$it.") }
    }

    /** Packages no install, uninstall or launch may reach: the owner's protected apps, Hands, and the guarded system apps. */
    fun denyRules(owner: Set<String>, self: String): List<String> = (owner + self + GUARDED_PACKAGES).toList()

    /** Throws the typed `protected_package` error for an owner-protected app, Hands itself or a guarded system app. */
    fun requireAllowed(pkg: String, owner: Set<String>, self: String) {
        val p = pkg.trim()
        if (p.isEmpty()) return
        if (DeviceLanePolicy.isProtected(p, owner + self) || isGuardedPackage(p)) throw IllegalStateException("protected_package")
    }

    private fun isApkMime(type: String?) = type?.substringBefore(';')?.trim().equals(APK_MIME, ignoreCase = true)

    /** A file or content address that names an APK, whatever mime type the caller claims (or omits). */
    private fun looksLikeApk(uri: Uri?): Boolean {
        if (uri == null) return false
        val scheme = uri.scheme?.lowercase()
        if (scheme != "content" && scheme != "file") return false
        val path = (uri.path.orEmpty() + " " + uri.lastPathSegment.orEmpty()).lowercase()
        return path.split(' ').any { it.endsWith(".apk") || it.endsWith(".apks") || it.endsWith(".xapk") || it.endsWith(".apkm") }
    }

    fun reachesGuardedSurface(intent: Intent, refusedPackage: (String) -> Boolean, resolve: (Intent) -> List<String>): Boolean {
        val action = intent.action.orEmpty()
        if (action in GUARDED_ACTIONS || GUARDED_ACTION_PREFIXES.any { action.startsWith(it) }) return true
        if (isApkMime(intent.type) || looksLikeApk(intent.data) || intent.data?.scheme.equals("package", ignoreCase = true)) return true
        intent.`package`?.let { if (refusedPackage(it)) return true }
        intent.component?.packageName?.let { if (refusedPackage(it)) return true }
        // A selector replaces the intent for resolution purposes, so it is judged on its own.
        intent.selector?.let { if (reachesGuardedSurface(it, refusedPackage, resolve)) return true }
        // Links that carry a whole intent: judge the intent inside.
        val scheme = intent.data?.scheme?.lowercase()
        if (scheme == "intent" || scheme == "android-app") {
            val inner = runCatching { Intent.parseUri(intent.dataString!!, Intent.URI_INTENT_SCHEME or Intent.URI_ANDROID_APP_SCHEME) }.getOrNull()
                ?: return true
            return reachesGuardedSurface(inner, refusedPackage, resolve)
        }
        return resolve(intent).any(refusedPackage)
    }

    fun resolve(context: Context, intent: Intent): List<String> = runCatching {
        val pm = context.packageManager
        val matches = if (Build.VERSION.SDK_INT >= 33) {
            val flags = PackageManager.ResolveInfoFlags.of(PackageManager.MATCH_DEFAULT_ONLY.toLong())
            pm.queryIntentActivities(intent, flags) + pm.queryBroadcastReceivers(intent, PackageManager.ResolveInfoFlags.of(0L))
        } else {
            @Suppress("DEPRECATION")
            pm.queryIntentActivities(intent, PackageManager.MATCH_DEFAULT_ONLY) + pm.queryBroadcastReceivers(intent, 0)
        }
        matches.mapNotNull { it.activityInfo?.packageName ?: it.serviceInfo?.packageName }.distinct()
    }.getOrDefault(emptyList())
}
