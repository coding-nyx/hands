package app.hermes.hands

import android.os.Build
import app.hermes.hands.engine.ApkDownloader
import app.hermes.hands.engine.InstallFailure
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.util.Locale
import org.json.JSONObject

/**
 * Resolves higher-level app sources (F-Droid repositories, GitHub Releases) into concrete
 * downloadable APK/bundle URLs and metadata before staging and installation.
 */
class AppSourceResolver(
    private val fetchJson: (String) -> JSONObject = ::defaultFetchJson,
    private val supportedAbis: List<String> = defaultSupportedAbis(),
) {
    private data class ReleaseCandidate(val name: String, val url: String, val score: Int)
    data class ResolvedDownload(
        val url: String,
        val filename: String,
        val source: String,
        val expectedSha256: String? = null,
        val resolvedPackage: String? = null,
        val resolvedVersion: String? = null,
    )

    /**
     * Resolves an F-Droid package via `<repoBase>/api/v1/packages/<pkg>` into a signed APK URL.
     */
    fun resolveFdroid(
        packageName: String,
        repoUrl: String? = null,
        versionCode: Long? = null,
    ): ResolvedDownload {
        val pkg = packageName.trim()
        if (!PACKAGE_REGEX.matches(pkg)) {
            throw InstallFailure("invalid_arguments", "Invalid F-Droid package name: $packageName")
        }
        val base = normalizeRepoBase(repoUrl)
        val apiUrl = "$base/api/v1/packages/$pkg"
        val meta = fetchJson(apiUrl)
        val packagesArr = meta.optJSONArray("packages")
        val suggested = versionCode ?: meta.optLong("suggestedVersionCode", -1L).takeIf { it > 0L }
            ?: run {
                var best = -1L
                if (packagesArr != null) {
                    for (i in 0 until packagesArr.length()) {
                        val vc = packagesArr.optJSONObject(i)?.optLong("versionCode", -1L) ?: -1L
                        if (vc > best) best = vc
                    }
                }
                best
            }
        if (suggested <= 0L) {
            throw InstallFailure("resolve_failed", "F-Droid repository did not return a downloadable version for $pkg")
        }
        var expectedSha: String? = null
        var versionName: String? = null
        if (packagesArr != null) {
            for (i in 0 until packagesArr.length()) {
                val entry = packagesArr.optJSONObject(i) ?: continue
                if (entry.optLong("versionCode", -1L) == suggested) {
                    expectedSha = entry.optString("hash").takeIf { it.matches(Regex("[0-9a-fA-F]{64}")) }?.lowercase(Locale.ROOT)
                    versionName = entry.optString("versionName").takeIf { it.isNotBlank() }
                    break
                }
            }
        }
        val filename = "${pkg}_$suggested.apk"
        val apkUrl = "$base/repo/$filename"
        return ResolvedDownload(
            url = apkUrl,
            filename = filename,
            source = "fdroid",
            expectedSha256 = expectedSha,
            resolvedPackage = pkg,
            resolvedVersion = versionName ?: suggested.toString(),
        )
    }

    /**
     * Resolves a GitHub Release (`owner/repo`, latest or explicit tag) to the best matching APK/bundle asset.
     */
    fun resolveGithubRelease(
        repo: String,
        releaseTag: String? = null,
        assetPattern: String? = null,
    ): ResolvedDownload {
        val cleanRepo = repo.trim().removePrefix("https://github.com/").removePrefix("http://github.com/").trim('/')
        if (!GITHUB_REPO_REGEX.matches(cleanRepo)) {
            throw InstallFailure("invalid_arguments", "github_repo must be in owner/repo format")
        }
        val tag = releaseTag?.trim()?.takeIf { it.isNotEmpty() }
        if (tag != null && !TAG_REGEX.matches(tag)) {
            throw InstallFailure("invalid_arguments", "Invalid release_tag")
        }
        val apiUrl = if (tag != null) {
            "https://api.github.com/repos/$cleanRepo/releases/tags/$tag"
        } else {
            "https://api.github.com/repos/$cleanRepo/releases/latest"
        }
        val release = fetchJson(apiUrl)
        val assets = release.optJSONArray("assets")
            ?: throw InstallFailure("resolve_failed", "GitHub release for $cleanRepo contains no assets")
        val candidates = mutableListOf<ReleaseCandidate>()
        val pattern = assetPattern?.trim()?.lowercase(Locale.ROOT)?.takeIf { it.isNotEmpty() }
        for (i in 0 until assets.length()) {
            val asset = assets.optJSONObject(i) ?: continue
            val name = asset.optString("name").trim()
            val url = asset.optString("browser_download_url").trim()
            if (name.isEmpty() || url.isEmpty()) continue
            val lower = name.lowercase(Locale.ROOT)
            if (!SUPPORTED_EXTS.any { lower.endsWith(it) }) continue
            if (pattern != null && !matchesPattern(lower, pattern)) continue
            candidates += ReleaseCandidate(name, url, scoreAsset(lower, supportedAbis))
        }
        val best = candidates.maxByOrNull { it.score }
            ?: throw InstallFailure(
                "resolve_failed",
                "No matching Android APK/bundle asset found in GitHub release for $cleanRepo",
            )
        val resolvedTag = release.optString("tag_name").takeIf { it.isNotBlank() } ?: tag
        return ResolvedDownload(
            url = best.url,
            filename = best.name,
            source = "github",
            resolvedVersion = resolvedTag,
        )
    }

    internal fun scoreAsset(lowerName: String, abis: List<String>): Int {
        var score = 0
        // Prefer direct .apk over bundle archives when equally compatible.
        score += when {
            lowerName.endsWith(".apk") -> 40
            lowerName.endsWith(".apks") -> 30
            lowerName.endsWith(".xapk") -> 25
            lowerName.endsWith(".apkm") -> 20
            else -> 0
        }
        // Avoid debug / unsigned / Wear / TV builds unless explicitly matched.
        if (lowerName.contains("debug")) score -= 25
        if (lowerName.contains("unsigned")) score -= 40
        if (lowerName.contains("wear") || lowerName.contains("tv")) score -= 15

        val primaryAbi = abis.firstOrNull()?.lowercase(Locale.ROOT)
        val abiMatchIndex = abis.indexOfFirst { abi -> abiTokensFor(abi).any { lowerName.contains(it) } }
        val mentionsAnyAbi = ALL_ABI_TOKENS.any { token ->
            if (token == "x86" && (lowerName.contains("x86_64") || lowerName.contains("x86-64"))) false
            else lowerName.contains(token)
        }
        score += when {
            primaryAbi != null && abiTokensFor(primaryAbi).any { lowerName.contains(it) } -> 100
            abiMatchIndex >= 0 -> 80 - abiMatchIndex * 10
            lowerName.contains("universal") || lowerName.contains("noarch") -> 70
            !mentionsAnyAbi -> 60
            else -> -50 // Explicitly built for an incompatible ABI.
        }
        return score
    }

    private fun matchesPattern(lowerName: String, lowerPattern: String): Boolean {
        if (!lowerPattern.contains('*')) return lowerName.contains(lowerPattern)
        val regex = Regex(lowerPattern.split('*').joinToString(".*") { Regex.escape(it) })
        return regex.containsMatchIn(lowerName)
    }

    private fun normalizeRepoBase(raw: String?): String {
        val candidate = raw?.trim()?.takeIf { it.isNotEmpty() } ?: DEFAULT_FDROID_BASE
        val trimmed = candidate.trimEnd('/').removeSuffix("/repo")
        val uri = runCatching { URI(trimmed) }.getOrNull()
            ?: throw InstallFailure("invalid_arguments", "Invalid F-Droid repo_url: $raw")
        if (uri.scheme?.lowercase(Locale.ROOT) != "https" && uri.scheme?.lowercase(Locale.ROOT) != "http") {
            throw InstallFailure("invalid_arguments", "repo_url must use http or https")
        }
        if (uri.host.isNullOrBlank()) throw InstallFailure("invalid_arguments", "repo_url must include a host")
        return trimmed
    }

    private fun abiTokensFor(abi: String): List<String> = when (abi.lowercase(Locale.ROOT)) {
        "arm64-v8a" -> listOf("arm64-v8a", "arm64_v8a", "arm64", "aarch64")
        "armeabi-v7a" -> listOf("armeabi-v7a", "armeabi_v7a", "armv7")
        "x86_64" -> listOf("x86_64", "x86-64", "amd64")
        "x86" -> listOf("x86")
        else -> listOf(abi.lowercase(Locale.ROOT))
    }

    companion object {
        const val DEFAULT_FDROID_BASE = "https://f-droid.org"
        private val PACKAGE_REGEX = Regex("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z0-9_]+)+")
        private val GITHUB_REPO_REGEX = Regex("[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+")
        private val TAG_REGEX = Regex("[A-Za-z0-9_./+-]{1,128}")
        private val SUPPORTED_EXTS = listOf(".apk", ".apks", ".xapk", ".apkm")
        private val ALL_ABI_TOKENS = listOf(
            "arm64-v8a", "arm64_v8a", "arm64", "aarch64",
            "armeabi-v7a", "armeabi_v7a", "armv7",
            "x86_64", "x86-64", "amd64", "x86",
        )

        private fun defaultSupportedAbis(): List<String> = try {
            Build.SUPPORTED_ABIS?.toList().orEmpty()
        } catch (_: Throwable) {
            emptyList()
        }

        fun defaultFetchJson(urlStr: String): JSONObject {
            var current = ApkDownloader.validateHttpUrl(urlStr)
            for (hop in 0..ApkDownloader.MAX_REDIRECTS) {
                val (redirectLocation, json) = fetchJsonHop(current)
                if (json != null) return json
                if (hop >= ApkDownloader.MAX_REDIRECTS) {
                    throw InstallFailure("resolve_failed", "Too many redirects resolving $urlStr")
                }
                val location = redirectLocation
                    ?: throw InstallFailure("resolve_failed", "Redirect missing Location header")
                current = ApkDownloader.validateHttpUrl(URI(current).resolve(location).toString())
            }
            throw InstallFailure("resolve_failed", "Too many redirects resolving $urlStr")
        }

        private fun fetchJsonHop(urlStr: String): Pair<String?, JSONObject?> {
            val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = false
                connectTimeout = 15_000
                readTimeout = 20_000
                requestMethod = "GET"
                setRequestProperty("User-Agent", ApkDownloader.USER_AGENT)
                setRequestProperty("Accept", "application/json")
            }
            try {
                conn.connect()
                val code = conn.responseCode
                if (code in setOf(301, 302, 303, 307, 308)) {
                    return conn.getHeaderField("Location")?.takeIf { it.isNotBlank() } to null
                }
                if (code == 404) {
                    throw InstallFailure("not_found", "Remote app metadata not found at $urlStr")
                }
                if (code !in 200..299) {
                    throw InstallFailure("resolve_failed", "HTTP $code while querying $urlStr")
                }
                val reader = BufferedReader(InputStreamReader(conn.inputStream, Charsets.UTF_8))
                val text = try {
                    val sb = StringBuilder()
                    val buf = CharArray(4096)
                    while (true) {
                        val n = reader.read(buf)
                        if (n < 0) break
                        if (sb.length + n > 1_048_576) {
                            throw InstallFailure("resolve_failed", "Remote metadata response exceeded 1MB limit")
                        }
                        sb.append(buf, 0, n)
                    }
                    sb.toString()
                } finally {
                    reader.close()
                }
                return null to JSONObject(text)
            } finally {
                conn.disconnect()
            }
        }
    }
}
