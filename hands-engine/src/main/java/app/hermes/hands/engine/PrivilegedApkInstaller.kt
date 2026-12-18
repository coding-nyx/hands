package app.hermes.hands.engine

import android.content.Context
import android.os.Build
import android.os.ParcelFileDescriptor
import androidx.core.content.pm.PackageInfoCompat
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.util.Locale
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import org.json.JSONArray
import org.json.JSONObject

/**
 * Privileged (Shizuku UID 2000) atomic multi-APK session installer using
 * `pm install-create` -> `pm install-write` (stdin streaming) -> `pm install-commit`.
 */
class PrivilegedApkInstaller(
    private val inspectArchive: (File) -> ArchiveMetadata?,
    private val runner: ProcessRunner = DefaultProcessRunner(),
    private val stageRoot: File = File("/data/local/tmp"),
    private val obbRoot: File = File("/sdcard/Android/obb"),
    private val sdkInt: Int = Build.VERSION.SDK_INT,
    private val supportedAbis: List<String> = defaultSupportedAbis(),
    private val downloader: (String, File, String?) -> ApkDownloader.DownloadResult = { url, dest, sha ->
        ApkDownloader.download(url, dest, expectedSha256 = sha)
    },
) {
    data class ArchiveMetadata(val packageName: String, val versionName: String, val versionCode: Long)
    data class ProcessResult(val exitCode: Int, val stdout: String, val stderr: String)

    interface ProcessRunner {
        fun run(argv: List<String>, timeoutMs: Long, stdinFile: File? = null): ProcessResult
    }

    class DefaultProcessRunner(
        private val onProcessChanged: (Process?) -> Unit = {},
    ) : ProcessRunner {
        override fun run(argv: List<String>, timeoutMs: Long, stdinFile: File?): ProcessResult {
            val process = ProcessBuilder(argv).start()
            onProcessChanged(process)
            val readers = Executors.newFixedThreadPool(if (stdinFile != null) 3 else 2)
            val tooLarge = AtomicBoolean(false)
            fun drain(stream: InputStream) = readers.submit<String> {
                val out = ByteArrayOutputStream()
                stream.use { input ->
                    val bytes = ByteArray(8192)
                    while (true) {
                        val n = input.read(bytes)
                        if (n < 0) break
                        if (out.size() + n > 262_144) {
                            tooLarge.set(true)
                            process.destroyForcibly()
                            break
                        }
                        out.write(bytes, 0, n)
                    }
                }
                out.toString(Charsets.UTF_8.name())
            }
            val writer = stdinFile?.let { file ->
                readers.submit {
                    FileInputStream(file).use { input ->
                        process.outputStream.use { out ->
                            val buf = ByteArray(65_536)
                            while (true) {
                                val read = input.read(buf)
                                if (read < 0) break
                                out.write(buf, 0, read)
                            }
                            out.flush()
                        }
                    }
                }
            }
            val stdoutFuture = drain(process.inputStream)
            val stderrFuture = drain(process.errorStream)
            return try {
                val completed = process.waitFor(timeoutMs, TimeUnit.MILLISECONDS)
                if (!completed) {
                    process.destroyForcibly()
                    throw InstallFailure("install_timeout", "Package install timed out after ${timeoutMs}ms")
                }
                runCatching { writer?.get(2, TimeUnit.SECONDS) }
                if (tooLarge.get()) throw InstallFailure("output_limit", "pm output exceeded 256KB")
                val stdout = stdoutFuture.get(2, TimeUnit.SECONDS)
                val stderr = stderrFuture.get(2, TimeUnit.SECONDS)
                ProcessResult(process.exitValue(), stdout, stderr)
            } finally {
                process.destroy()
                onProcessChanged(null)
                readers.shutdownNow()
            }
        }
    }

    /** Installs from on-device path(s) or remote URL(s) inside `args`. */
    fun installFromArgs(args: JSONObject): JSONObject {
        val deny = requireDenyRules(args)
        val rawPaths = collectStrings(args, "path", "paths")
        val rawUrls = collectStrings(args, "url", "urls")
        if (rawPaths.isEmpty() && rawUrls.isEmpty()) {
            throw InstallFailure("invalid_arguments", "Supply path, paths, url, or urls to install")
        }
        val expectedSha = args.optString("sha256").takeIf { it.isNotBlank() }
        if (expectedSha != null && (rawUrls.size + rawPaths.size) > 1) {
            throw InstallFailure("invalid_arguments", "sha256 applies to a single APK or bundle file")
        }

        val sessionDir = File(stageRoot, "hands-install-${UUID.randomUUID()}").apply { mkdirs() }
        try {
            val stagedInputs = mutableListOf<File>()
            for ((idx, rawPath) in rawPaths.withIndex()) {
                val source = File(rawPath)
                if (!source.exists() || !source.isFile) {
                    throw InstallFailure("file_not_found", "APK file does not exist at ${source.absolutePath}")
                }
                val ext = extensionFor(source.name)
                val copy = File(sessionDir, "input_${idx}$ext")
                source.copyTo(copy, overwrite = false)
                stagedInputs += copy
            }
            for ((idx, url) in rawUrls.withIndex()) {
                val ext = extensionFor(url.substringBefore('?').substringAfterLast('/'))
                val dest = File(sessionDir, "download_${idx}$ext")
                downloader(url, dest, expectedSha)
                stagedInputs += dest
            }
            val sourceTag = args.optString("source").takeIf { it.isNotBlank() }
                ?: if (rawUrls.isNotEmpty()) "url" else "path"
            return installStagedInputs(stagedInputs, sessionDir, deny, args, sourceTag)
        } finally {
            sessionDir.deleteRecursively()
        }
    }

    /** Installs from Binder ParcelFileDescriptors streamed from Hands app cache. */
    fun installFromFds(fds: Array<ParcelFileDescriptor>, names: Array<String>, args: JSONObject): JSONObject {
        val deny = requireDenyRules(args)
        if (fds.isEmpty()) throw InstallFailure("invalid_arguments", "No APK descriptors supplied")
        val sessionDir = File(stageRoot, "hands-install-${UUID.randomUUID()}").apply { mkdirs() }
        try {
            val stagedInputs = mutableListOf<File>()
            for (i in fds.indices) {
                val safeName = sanitizeName(names.getOrNull(i) ?: "part_$i.apk", i)
                val copy = File(sessionDir, safeName)
                ParcelFileDescriptor.AutoCloseInputStream(fds[i]).use { input ->
                    FileOutputStream(copy).use { out ->
                        val buf = ByteArray(65_536)
                        while (true) {
                            val read = input.read(buf)
                            if (read < 0) break
                            out.write(buf, 0, read)
                        }
                    }
                }
                stagedInputs += copy
            }
            val sourceTag = args.optString("source").takeIf { it.isNotBlank() } ?: "upload"
            return installStagedInputs(stagedInputs, sessionDir, deny, args, sourceTag)
        } finally {
            sessionDir.deleteRecursively()
        }
    }

    private fun installStagedInputs(
        stagedInputs: List<File>,
        sessionDir: File,
        deny: List<String>,
        args: JSONObject,
        sourceTag: String,
    ): JSONObject {
        val extractDir = File(sessionDir, "extracted")
        val bundle = ApkBundleExtractor.extractInputs(stagedInputs, extractDir, supportedAbis = supportedAbis)

        // Inspect EVERY APK in the bundle before creating a pm session.
        var baseMeta: ArchiveMetadata? = null
        var packageName: String? = null
        for (apk in bundle.apkFiles) {
            val meta = inspectArchive(apk)
                ?: throw InstallFailure("apk_unreadable", "The package name inside ${apk.name} could not be read")
            val pkg = meta.packageName.trim()
            if (pkg.isEmpty()) {
                throw InstallFailure("apk_unreadable", "The package name inside ${apk.name} is empty")
            }
            if (PackageDenyRules.matches(pkg, deny)) {
                throw InstallFailure("protected_package", "The APK would replace a protected app ($pkg)")
            }
            if (packageName == null) {
                packageName = pkg
                baseMeta = meta
            } else if (packageName != pkg) {
                throw InstallFailure(
                    "invalid_bundle",
                    "Split APKs declare conflicting packages ($packageName vs $pkg)",
                )
            }
            // Prefer metadata from the APK that reports a version name / highest version code.
            if (baseMeta != null && meta.versionCode > baseMeta.versionCode) {
                baseMeta = meta
            }
        }

        val resolvedPackage = packageName ?: throw InstallFailure("apk_unreadable", "No package metadata found")
        val timeoutMs = args.optLong("timeout_ms", DEFAULT_TIMEOUT_MS).coerceIn(MIN_TIMEOUT_MS, MAX_TIMEOUT_MS)
        val totalSize = bundle.apkFiles.sumOf { it.length() }

        val createCmd = buildCreateCommand(args, totalSize)
        val createRes = runner.run(createCmd, timeoutMs = minOf(timeoutMs, 30_000L))
        val sessionId = parseSessionId(createRes.stdout + "\n" + createRes.stderr)
            ?: throw InstallFailure(
                "install_failed",
                "Failed to create install session: ${(createRes.stdout + " " + createRes.stderr).trim()}",
            )

        var committed = false
        try {
            for ((index, apk) in bundle.apkFiles.withIndex()) {
                val splitName = "${index}_${sanitizeSplitName(apk.name)}"
                val writeCmd = listOf(
                    "/system/bin/pm",
                    "install-write",
                    "-S",
                    apk.length().toString(),
                    sessionId,
                    splitName,
                    "-",
                )
                val writeRes = runner.run(writeCmd, timeoutMs = timeoutMs, stdinFile = apk)
                val combined = (writeRes.stdout + "\n" + writeRes.stderr).trim()
                if (writeRes.exitCode != 0 || !combined.contains("Success")) {
                    throw InstallFailure("install_failed", "Failed writing split ${apk.name}: $combined")
                }
            }

            val commitRes = runner.run(listOf("/system/bin/pm", "install-commit", sessionId), timeoutMs = timeoutMs)
            val commitOut = (commitRes.stdout + "\n" + commitRes.stderr).trim()
            if (commitRes.exitCode != 0 || !commitOut.contains("Success")) {
                val reason = extractFailureReason(commitOut)
                throw InstallFailure("install_failed", "Installation failed ($reason): $commitOut")
            }
            committed = true

            var installedObbs = 0
            if (bundle.obbFiles.isNotEmpty()) {
                val targetObbDir = File(obbRoot, resolvedPackage)
                targetObbDir.mkdirs()
                for (obb in bundle.obbFiles) {
                    val dest = File(targetObbDir, obb.file.name)
                    obb.file.copyTo(dest, overwrite = true)
                    installedObbs += 1
                }
            }

            return JSONObject()
                .put("installed", true)
                .put("mode", "shizuku_session")
                .put("silent", true)
                .put("package", resolvedPackage)
                .put("version_name", baseMeta?.versionName.orEmpty())
                .put("version_code", baseMeta?.versionCode ?: 0L)
                .put("split_count", bundle.apkFiles.size)
                .put("obb_count", installedObbs)
                .put("permissions_granted", args.optBoolean("grant_permissions", true))
                .put("source", sourceTag)
                .put("output", commitOut)
        } finally {
            if (!committed) {
                runCatching { runner.run(listOf("/system/bin/pm", "install-abandon", sessionId), timeoutMs = 10_000L) }
            }
        }
    }

    internal fun buildCreateCommand(args: JSONObject, totalBytes: Long): List<String> {
        val reinstall = args.optBoolean("reinstall", true)
        val downgrade = args.optBoolean("allow_downgrade", true)
        val grant = args.optBoolean("grant_permissions", true)
        val allowTest = args.optBoolean("allow_test_packages", true)
        val bypassLowSdk = args.optBoolean("bypass_low_target_sdk", true)
        val installerPkg = args.optString("installer_package").trim().takeIf { it.isNotEmpty() }
        if (installerPkg != null && !installerPkg.matches(Regex("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z0-9_]+)+"))) {
            throw InstallFailure("invalid_arguments", "Invalid installer_package name")
        }
        return buildList {
            add("/system/bin/pm")
            add("install-create")
            if (reinstall) add("-r")
            if (downgrade) add("-d")
            if (grant) add("-g")
            if (allowTest) add("-t")
            if (bypassLowSdk && sdkInt >= 34) add("--bypass-low-target-sdk-block")
            add("--user")
            add("0")
            if (installerPkg != null) {
                add("-i")
                add(installerPkg)
            }
            add("-S")
            add(totalBytes.toString())
        }
    }

    private fun requireDenyRules(args: JSONObject): List<String> =
        PackageDenyRules.fromJson(args.optJSONArray("deny_packages"))
            ?: throw InstallFailure("guard_required", "The install was refused because the protected-app list is missing")

    private fun collectStrings(args: JSONObject, singleKey: String, arrayKey: String): List<String> {
        val out = mutableListOf<String>()
        args.optString(singleKey).takeIf { it.isNotBlank() }?.let { out += it.trim() }
        val arr: JSONArray? = args.optJSONArray(arrayKey)
        if (arr != null) {
            for (i in 0 until arr.length()) {
                arr.optString(i).takeIf { it.isNotBlank() }?.let { out += it.trim() }
            }
        }
        return out
    }

    private fun extensionFor(name: String): String {
        val lower = name.lowercase(Locale.ROOT)
        return when {
            lower.endsWith(".apks") -> ".apks"
            lower.endsWith(".xapk") -> ".xapk"
            lower.endsWith(".apkm") -> ".apkm"
            lower.endsWith(".zip") -> ".zip"
            else -> ".apk"
        }
    }

    private fun sanitizeName(raw: String, index: Int): String {
        val base = raw.substringAfterLast('/').substringAfterLast('\\')
            .replace(Regex("[^A-Za-z0-9._-]"), "_")
            .take(80)
            .ifBlank { "part_$index.apk" }
        return "${index}_$base"
    }

    private fun sanitizeSplitName(raw: String): String {
        val cleaned = raw.replace(Regex("[^A-Za-z0-9._-]"), "_").take(64).ifBlank { "split.apk" }
        return if (cleaned.lowercase(Locale.ROOT).endsWith(".apk")) cleaned else "$cleaned.apk"
    }

    companion object {
        const val DEFAULT_TIMEOUT_MS = 180_000L
        const val MIN_TIMEOUT_MS = 15_000L
        const val MAX_TIMEOUT_MS = 300_000L

        private val SESSION_ID_REGEX = Regex("\\[(\\d+)]")
        private val FAILURE_CODE_REGEX = Regex("(INSTALL_FAILED_[A-Z0-9_]+|INSTALL_PARSE_FAILED_[A-Z0-9_]+)")

        internal fun parseSessionId(output: String): String? = SESSION_ID_REGEX.find(output)?.groupValues?.getOrNull(1)

        internal fun extractFailureReason(output: String): String =
            FAILURE_CODE_REGEX.find(output)?.groupValues?.getOrNull(1) ?: "UNKNOWN"

        private fun defaultSupportedAbis(): List<String> = try {
            Build.SUPPORTED_ABIS?.toList().orEmpty()
        } catch (_: Throwable) {
            emptyList()
        }

        fun defaultInspector(context: Context): (File) -> ArchiveMetadata? = { file ->
            runCatching {
                context.packageManager.getPackageArchiveInfo(file.absolutePath, 0)?.let { info ->
                    ArchiveMetadata(
                        packageName = info.packageName.orEmpty(),
                        versionName = info.versionName.orEmpty(),
                        versionCode = PackageInfoCompat.getLongVersionCode(info),
                    )
                }
            }.getOrNull()
        }
    }
}
