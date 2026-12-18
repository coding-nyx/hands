package app.hermes.hands.engine

import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.security.MessageDigest
import java.util.Locale
import java.util.zip.ZipFile

/** Typed installation failure shared across engine and app layers. */
class InstallFailure(val code: String, override val message: String) : RuntimeException(message)

/**
 * Inspects and extracts single APKs or split-APK archive bundles (.apks, .xapk, .apkm, .zip)
 * into a private staging directory with zip-slip, entry-count, and uncompressed-size limits.
 */
object ApkBundleExtractor {
    const val MAX_ARCHIVE_ENTRIES = 64
    const val MAX_UNCOMPRESSED_BYTES = 1024L * 1024L * 1024L // 1 GiB

    data class ExtractedObb(val file: File, val relativePath: String)
    data class ExtractedBundle(val apkFiles: List<File>, val obbFiles: List<ExtractedObb>)

    private val knownAbiTokens = linkedMapOf(
        "arm64-v8a" to listOf("arm64_v8a", "arm64-v8a", "arm64"),
        "armeabi-v7a" to listOf("armeabi_v7a", "armeabi-v7a", "armeabi"),
        "x86_64" to listOf("x86_64", "x86-64"),
        "x86" to listOf("x86"),
    )

    /**
     * Resolves a list of staged input files (each either a standalone `.apk` or a bundle archive
     * such as `.apks`, `.xapk`, `.apkm`, `.zip`) into flat APK files and optional OBB files inside
     * [extractDir].
     */
    fun extractInputs(
        inputs: List<File>,
        extractDir: File,
        supportedAbis: List<String> = defaultAbis(),
        maxEntries: Int = MAX_ARCHIVE_ENTRIES,
        maxUncompressedBytes: Long = MAX_UNCOMPRESSED_BYTES,
    ): ExtractedBundle {
        if (inputs.isEmpty()) throw InstallFailure("invalid_arguments", "No APK or bundle inputs supplied")
        extractDir.mkdirs()
        val apks = mutableListOf<File>()
        val obbs = mutableListOf<ExtractedObb>()
        var totalBytes = 0L
        var extractedCount = 0

        for ((inputIndex, input) in inputs.withIndex()) {
            if (!input.exists() || !input.isFile) {
                throw InstallFailure("file_not_found", "APK file does not exist at ${input.absolutePath}")
            }
            val kind = classifyArchive(input)
            when (kind) {
                ArchiveKind.SINGLE_APK -> apks += input
                ArchiveKind.BUNDLE -> {
                    val bundleRoot = File(extractDir, "bundle_$inputIndex").apply { mkdirs() }
                    val canonicalRoot = bundleRoot.canonicalPath + File.separator
                    ZipFile(input).use { zip ->
                        val entries = zip.entries().toList().filterNot { it.isDirectory }
                        val apkEntries = entries.filter { it.name.lowercase(Locale.ROOT).endsWith(".apk") }
                        val obbEntries = entries.filter { it.name.lowercase(Locale.ROOT).endsWith(".obb") }
                        if (apkEntries.isEmpty()) {
                            throw InstallFailure("invalid_bundle", "Archive ${input.name} contains no APK files")
                        }
                        val selectedApks = selectCompatibleApkEntries(apkEntries.map { it.name }, supportedAbis).toSet()
                        val toExtract = apkEntries.filter { it.name in selectedApks } + obbEntries
                        if (extractedCount + toExtract.size > maxEntries) {
                            throw InstallFailure("invalid_bundle", "Bundle exceeds the maximum of $maxEntries entries")
                        }
                        for (entry in toExtract) {
                            val normalized = normalizeEntryPath(entry.name)
                                ?: throw InstallFailure("invalid_bundle", "Archive contains an unsafe path: ${entry.name}")
                            val outFile = File(bundleRoot, normalized)
                            if (!outFile.canonicalPath.startsWith(canonicalRoot)) {
                                throw InstallFailure("invalid_bundle", "Archive path escapes staging directory: ${entry.name}")
                            }
                            outFile.parentFile?.mkdirs()
                            val written = copyBounded(
                                zip.getInputStream(entry),
                                outFile,
                                maxUncompressedBytes - totalBytes,
                            )
                            totalBytes += written
                            extractedCount += 1
                            if (normalized.lowercase(Locale.ROOT).endsWith(".apk")) {
                                apks += outFile
                            } else if (normalized.lowercase(Locale.ROOT).endsWith(".obb")) {
                                obbs += ExtractedObb(outFile, normalized)
                            }
                        }
                    }
                }
                ArchiveKind.NOT_ZIP -> {
                    // Preserve raw non-ZIP files so the downstream package-name parser rejects them as apk_unreadable.
                    apks += input
                }
            }
        }
        if (apks.isEmpty()) throw InstallFailure("invalid_bundle", "No installable APK files found")
        // Ensure base.apk is written first when present.
        val sortedApks = apks.sortedWith(compareBy<File> { !isBaseApkName(it.name) }.thenBy { it.name })
        return ExtractedBundle(sortedApks, obbs)
    }

    internal enum class ArchiveKind { SINGLE_APK, BUNDLE, NOT_ZIP }

    internal fun classifyArchive(file: File): ArchiveKind {
        return try {
            ZipFile(file).use { zip ->
                var hasManifest = false
                var hasNestedApk = false
                val entries = zip.entries()
                while (entries.hasMoreElements()) {
                    val name = entries.nextElement().name
                    if (name == "AndroidManifest.xml") hasManifest = true
                    if (name.lowercase(Locale.ROOT).endsWith(".apk")) hasNestedApk = true
                }
                when {
                    hasManifest -> ArchiveKind.SINGLE_APK
                    hasNestedApk -> ArchiveKind.BUNDLE
                    else -> ArchiveKind.NOT_ZIP
                }
            }
        } catch (_: Exception) {
            ArchiveKind.NOT_ZIP
        }
    }

    /**
     * Filters multi-ABI split APKs inside a bundle to keep the base APK, all non-ABI splits,
     * and only the ABI splits matching the highest-priority device ABI present in the bundle.
     */
    internal fun selectCompatibleApkEntries(entryNames: List<String>, supportedAbis: List<String>): List<String> {
        val abiByEntry = entryNames.associateWith { detectAbiTag(it) }
        val abiEntries = abiByEntry.filterValues { it != null }
        if (abiEntries.isEmpty()) return entryNames

        val availableAbis = abiEntries.values.filterNotNull().toSet()
        val preferredAbi = supportedAbis.firstOrNull { it in availableAbis }
            ?: return entryNames // No match found; let pm report NO_MATCHING_ABIS honestly.

        return entryNames.filter { name ->
            val abi = abiByEntry[name]
            abi == null || abi == preferredAbi
        }
    }

    internal fun detectAbiTag(entryName: String): String? {
        val base = entryName.substringAfterLast('/').lowercase(Locale.ROOT).removeSuffix(".apk")
        // Only treat split/config APK names as ABI-specific so a base APK named e.g. "app-arm64.apk"
        // in a single-ABI bundle isn't dropped unless another ABI split is also present.
        val isSplit = base.contains("config.") || base.contains("split_") || base.contains("split.") ||
            base.startsWith("abi_") || base.endsWith("_arm64_v8a") || base.endsWith("-arm64-v8a") ||
            base.endsWith("_armeabi_v7a") || base.endsWith("-armeabi-v7a") ||
            base.endsWith("_x86_64") || base.endsWith("-x86_64") ||
            base.endsWith("_x86") || base.endsWith("-x86")
        if (!isSplit) return null
        for ((canonical, tokens) in knownAbiTokens) {
            for (token in tokens) {
                // Match x86 carefully so x86_64 isn't mistaken for x86.
                if (canonical == "x86" && (base.contains("x86_64") || base.contains("x86-64"))) continue
                if (base.contains(token)) return canonical
            }
        }
        return null
    }

    private fun isBaseApkName(name: String): Boolean {
        val lower = name.lowercase(Locale.ROOT)
        return lower == "base.apk" || lower == "base-master.apk" || !lower.contains("split") && !lower.contains("config.")
    }

    private fun normalizeEntryPath(raw: String): String? {
        val cleaned = raw.replace('\\', '/').trimStart('/')
        if (cleaned.isEmpty() || cleaned.contains('\u0000')) return null
        val segments = cleaned.split('/')
        if (segments.any { it.isEmpty() || it == "." || it == ".." }) return null
        return segments.joinToString("/")
    }

    private fun copyBounded(input: InputStream, dest: File, remainingLimit: Long): Long {
        if (remainingLimit < 0) throw InstallFailure("bundle_too_large", "Extracted bundle exceeds size limit")
        var total = 0L
        val buffer = ByteArray(65_536)
        input.use { src ->
            FileOutputStream(dest).use { out ->
                while (true) {
                    val read = src.read(buffer)
                    if (read < 0) break
                    total += read
                    if (total > remainingLimit) {
                        throw InstallFailure("bundle_too_large", "Extracted bundle exceeds size limit")
                    }
                    out.write(buffer, 0, read)
                }
            }
        }
        return total
    }

    private fun defaultAbis(): List<String> = runCatching {
        android.os.Build.SUPPORTED_ABIS?.toList().orEmpty()
    }.getOrDefault(emptyList())
}

/**
 * Hardened HTTP/HTTPS downloader shared by Shizuku engine and Hands app:
 * - Allows only http/https schemes.
 * - Handles cross-scheme redirects (http -> https) manually up to [MAX_REDIRECTS].
 * - Enforces [maxBytes] and optional SHA-256 verification while streaming.
 */
object ApkDownloader {
    const val MAX_REDIRECTS = 8
    const val DEFAULT_MAX_BYTES = 512L * 1024L * 1024L // 512 MiB
    const val USER_AGENT = "Hands-Installer/1.0 (Android)"

    data class DownloadResult(val file: File, val bytes: Long, val sha256: String, val finalUrl: String)

    fun download(
        urlStr: String,
        dest: File,
        expectedSha256: String? = null,
        maxBytes: Long = DEFAULT_MAX_BYTES,
        connectTimeoutMs: Int = 15_000,
        readTimeoutMs: Int = 120_000,
    ): DownloadResult {
        val normalizedExpected = expectedSha256?.trim()?.lowercase(Locale.ROOT)?.takeIf { it.isNotEmpty() }
        if (normalizedExpected != null && !normalizedExpected.matches(Regex("[0-9a-f]{64}"))) {
            throw InstallFailure("invalid_arguments", "sha256 must be a 64-character hex string")
        }

        var currentUrl = validateHttpUrl(urlStr)
        for (hop in 0..MAX_REDIRECTS) {
            val (redirectLocation, result) = downloadHop(
                currentUrl = currentUrl,
                dest = dest,
                normalizedExpected = normalizedExpected,
                maxBytes = maxBytes,
                connectTimeoutMs = connectTimeoutMs,
                readTimeoutMs = readTimeoutMs,
            )
            if (result != null) return result
            if (hop >= MAX_REDIRECTS) {
                throw InstallFailure("download_failed", "Too many HTTP redirects while downloading $urlStr")
            }
            val location = redirectLocation
                ?: throw InstallFailure("download_failed", "HTTP redirect missing Location header")
            currentUrl = validateHttpUrl(URI(currentUrl).resolve(location).toString())
        }
        throw InstallFailure("download_failed", "Too many HTTP redirects while downloading $urlStr")
    }

    private fun downloadHop(
        currentUrl: String,
        dest: File,
        normalizedExpected: String?,
        maxBytes: Long,
        connectTimeoutMs: Int,
        readTimeoutMs: Int,
    ): Pair<String?, DownloadResult?> {
        val conn = (URL(currentUrl).openConnection() as HttpURLConnection).apply {
            instanceFollowRedirects = false
            connectTimeout = connectTimeoutMs
            readTimeout = readTimeoutMs
            requestMethod = "GET"
            setRequestProperty("User-Agent", USER_AGENT)
            setRequestProperty("Accept", "*/*")
        }
        try {
            conn.connect()
            val code = conn.responseCode
            if (code in setOf(301, 302, 303, 307, 308)) {
                return conn.getHeaderField("Location")?.takeIf { it.isNotBlank() } to null
            }
            if (code !in 200..299) {
                throw InstallFailure("download_failed", "HTTP $code while downloading $currentUrl")
            }
            val declaredLength = conn.contentLengthLong
            if (declaredLength > maxBytes) {
                throw InstallFailure("download_too_large", "Remote file ($declaredLength bytes) exceeds $maxBytes byte limit")
            }
            dest.parentFile?.mkdirs()
            val digest = MessageDigest.getInstance("SHA-256")
            var total = 0L
            val buffer = ByteArray(65_536)
            conn.inputStream.use { input ->
                FileOutputStream(dest).use { out ->
                    while (true) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        total += read
                        if (total > maxBytes) {
                            throw InstallFailure("download_too_large", "Remote file exceeded $maxBytes byte limit")
                        }
                        digest.update(buffer, 0, read)
                        out.write(buffer, 0, read)
                    }
                }
            }
            val actualSha = digest.digest().joinToString("") { "%02x".format(it) }
            if (normalizedExpected != null && actualSha != normalizedExpected) {
                dest.delete()
                throw InstallFailure("checksum_mismatch", "Downloaded APK SHA-256 ($actualSha) did not match expected $normalizedExpected")
            }
            return null to DownloadResult(dest, total, actualSha, currentUrl)
        } catch (e: InstallFailure) {
            dest.delete()
            throw e
        } catch (e: Exception) {
            dest.delete()
            throw InstallFailure("download_failed", "Failed downloading $currentUrl: ${e.message ?: e.javaClass.simpleName}")
        } finally {
            conn.disconnect()
        }
    }

    fun validateHttpUrl(raw: String): String {
        val trimmed = raw.trim()
        val uri = runCatching { URI(trimmed) }.getOrNull()
            ?: throw InstallFailure("invalid_arguments", "Invalid download URL: $raw")
        val scheme = uri.scheme?.lowercase(Locale.ROOT)
        if (scheme != "http" && scheme != "https") {
            throw InstallFailure("invalid_arguments", "Only http and https URLs are supported")
        }
        if (uri.host.isNullOrBlank()) {
            throw InstallFailure("invalid_arguments", "Download URL must include a host")
        }
        return trimmed
    }
}
