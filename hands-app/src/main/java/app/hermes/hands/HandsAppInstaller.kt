package app.hermes.hands

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageInstaller
import android.os.Build
import androidx.core.content.ContextCompat
import androidx.core.content.pm.PackageInfoCompat
import app.hermes.hands.engine.ApkBundleExtractor
import app.hermes.hands.engine.ApkDownloader
import app.hermes.hands.engine.InstallFailure
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.security.MessageDigest
import java.util.Locale
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import org.json.JSONObject

/**
 * Owns private upload staging (`POST /v1/install/upload`) and non-Shizuku Android
 * `PackageInstaller.Session` installations (supporting split APKs, bundles, URL downloads,
 * and Android 12+ silent self-updates via `USER_ACTION_NOT_REQUIRED`).
 */
class HandsAppInstaller(
    private val context: Context,
    private val requirePackageAllowed: (String) -> Unit,
    private val targetIsAgent: () -> Boolean,
    private val wallClock: () -> Long = System::currentTimeMillis,
    private val inspectArchive: (File) -> ArchiveInfo? = { file -> defaultInspect(context, file) },
) {
    data class ArchiveInfo(val packageName: String, val versionName: String, val versionCode: Long)
    data class StagedUpload(val id: String, val file: File, val originalFilename: String, val bytes: Long, val sha256: String)

    private val stageRoot: File get() = File(context.cacheDir, "hands-install")
    private val uploadsDir: File get() = File(stageRoot, "uploads")

    fun sweepStaged(maxAgeMs: Long = STAGED_MAX_AGE_MS) {
        sweepDir(stageRoot, wallClock(), maxAgeMs)
    }

    private fun sweepDir(dir: File, now: Long, maxAgeMs: Long) {
        dir.listFiles()?.forEach { entry ->
            if (entry == uploadsDir) {
                sweepDir(entry, now, maxAgeMs)
            } else if (now - entry.lastModified() > maxAgeMs) {
                entry.deleteRecursively()
            }
        }
    }

    /**
     * Streams raw APK/bundle bytes directly from an authenticated HTTP upload into a private
     * app-cache file while computing SHA-256. Never buffers the full upload in memory.
     */
    fun stageUpload(
        rawFilename: String?,
        input: InputStream,
        declaredLength: Long,
        expectedSha256: String? = null,
        maxBytes: Long = MAX_UPLOAD_BYTES,
    ): StagedUpload {
        if (declaredLength <= 0L || declaredLength > maxBytes) {
            throw InstallFailure("upload_too_large", "Upload length ($declaredLength) must be between 1 and $maxBytes bytes")
        }
        val normalizedExpected = expectedSha256?.trim()?.lowercase(Locale.ROOT)?.takeIf { it.isNotEmpty() }
        if (normalizedExpected != null && !normalizedExpected.matches(Regex("[0-9a-f]{64}"))) {
            throw InstallFailure("invalid_arguments", "X-Hands-Sha256 must be a 64-character hex digest")
        }
        val safeFilename = sanitizeFilename(rawFilename)
        val ext = allowedExtension(safeFilename)
            ?: throw InstallFailure("invalid_arguments", "Unsupported upload file extension (use .apk, .apks, .xapk, .apkm, or .zip)")

        uploadsDir.mkdirs()
        sweepStaged()
        val id = UUID.randomUUID().toString()
        val dest = File(uploadsDir, "$id$ext")
        val digest = MessageDigest.getInstance("SHA-256")
        var remaining = declaredLength
        var written = 0L
        val buf = ByteArray(65_536)
        val out = FileOutputStream(dest)
        try {
            while (remaining > 0L) {
                val toRead = minOf(buf.size.toLong(), remaining).toInt()
                val read = input.read(buf, 0, toRead)
                if (read <= 0) {
                    throw InstallFailure("upload_incomplete", "Upload ended after $written of $declaredLength bytes")
                }
                digest.update(buf, 0, read)
                out.write(buf, 0, read)
                written += read
                remaining -= read
            }
            out.flush()
            out.close()
            val actualSha = digest.digest().joinToString("") { "%02x".format(it) }
            if (normalizedExpected != null && actualSha != normalizedExpected) {
                dest.delete()
                throw InstallFailure("checksum_mismatch", "Uploaded file SHA-256 ($actualSha) did not match expected $normalizedExpected")
            }
            return StagedUpload(id, dest, safeFilename, written, actualSha)
        } catch (e: Exception) {
            closeQuietly(out)
            dest.delete()
            if (e is InstallFailure) throw e
            throw InstallFailure("upload_failed", "Failed saving upload: ${e.message ?: e.javaClass.simpleName}")
        }
    }

    /** Resolves validated UUID upload IDs strictly inside [uploadsDir]. */
    fun resolveUploads(ids: List<String>): List<Pair<File, String>> {
        val out = mutableListOf<Pair<File, String>>()
        for (raw in ids) {
            val id = raw.trim()
            if (!UUID_REGEX.matches(id)) {
                throw InstallFailure("invalid_arguments", "Invalid upload_id format")
            }
            val match = ALLOWED_EXTENSIONS.firstNotNullOfOrNull { ext ->
                File(uploadsDir, "$id$ext").takeIf { it.isFile }
            } ?: throw InstallFailure("upload_not_found", "Staged upload $id was not found or expired")
            out += match to match.name
        }
        return out
    }

    fun deleteUploads(files: List<File>) {
        val canonicalUploads = runCatching { uploadsDir.canonicalPath + File.separator }.getOrNull() ?: return
        files.forEach { file ->
            runCatching {
                if (file.canonicalPath.startsWith(canonicalUploads)) file.delete()
            }
        }
    }

    /**
     * Stages local files and/or downloads remote URLs into a private directory, returning pairs
     * of `(stagedFile, originalName)` and the session working directory for cleanup.
     */
    fun preparePrivateFiles(
        localPaths: List<String>,
        urls: List<String>,
        uploadFiles: List<Pair<File, String>>,
        expectedSha256: String?,
    ): Pair<File, List<Pair<File, String>>> {
        val sessionDir = File(stageRoot, "session-${UUID.randomUUID()}").apply { mkdirs() }
        val result = mutableListOf<Pair<File, String>>()
        try {
            for ((idx, path) in localPaths.withIndex()) {
                val src = File(path)
                if (!src.isFile || !src.canRead()) {
                    throw InstallFailure("apk_unreadable", "Cannot read APK at $path")
                }
                val ext = allowedExtension(src.name) ?: ".apk"
                val dest = File(sessionDir, "local_${idx}$ext")
                src.copyTo(dest, overwrite = false)
                result += dest to src.name
            }
            for ((idx, url) in urls.withIndex()) {
                val urlName = url.substringBefore('?').substringAfterLast('/').ifBlank { "remote_$idx.apk" }
                val ext = allowedExtension(urlName) ?: ".apk"
                val dest = File(sessionDir, "download_${idx}$ext")
                ApkDownloader.download(url, dest, expectedSha256 = expectedSha256)
                result += dest to urlName
            }
            for ((file, name) in uploadFiles) {
                result += file to name
            }
            return sessionDir to result
        } catch (e: Exception) {
            sessionDir.deleteRecursively()
            throw e
        }
    }

    /**
     * Non-Shizuku install via Android's `PackageInstaller.Session` API.
     * Supports single APKs, split APKs, `.apks`/`.xapk`/`.apkm` bundles, URL downloads, and
     * Android 12+ silent updates for Hands-owned apps (`USER_ACTION_NOT_REQUIRED`).
     */
    fun installViaSession(
        stagedInputs: List<File>,
        args: JSONObject,
        sourceTag: String,
    ): JSONObject {
        if (!context.packageManager.canRequestPackageInstalls()) {
            throw InstallFailure(
                "install_permission_required",
                "Allow 'Install unknown apps' in Hands (Access tab) or connect Shizuku for silent installs",
            )
        }
        val requireSilent = args.optBoolean("require_silent", false)
        val allowPrimaryHandoff = args.optBoolean("allow_primary_handoff", false)
        val timeoutMs = args.optLong("timeout_ms", 120_000L).coerceIn(15_000L, 300_000L)
        val extractDir = File(stageRoot, "extract-${UUID.randomUUID()}").apply { mkdirs() }
        var sessionId = -1
        val packageInstaller = context.packageManager.packageInstaller
        try {
            val bundle = ApkBundleExtractor.extractInputs(stagedInputs, extractDir)
            var baseInfo: ArchiveInfo? = null
            var pkgName: String? = null
            for (apk in bundle.apkFiles) {
                val info = inspectArchive(apk)
                    ?: throw InstallFailure("apk_unreadable", "The package name inside ${apk.name} could not be read")
                val pkg = info.packageName.trim()
                if (pkg.isEmpty()) throw InstallFailure("apk_unreadable", "The package name inside ${apk.name} is empty")
                requirePackageAllowed(pkg)
                if (pkgName == null) {
                    pkgName = pkg
                    baseInfo = info
                } else if (pkgName != pkg) {
                    throw InstallFailure("invalid_bundle", "Split APKs declare conflicting packages ($pkgName vs $pkg)")
                }
                if (baseInfo != null && info.versionCode > baseInfo.versionCode) baseInfo = info
            }
            val resolvedPkg = pkgName ?: throw InstallFailure("apk_unreadable", "No package metadata found")
            val totalSize = bundle.apkFiles.sumOf { it.length() }

            val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
                setAppPackageName(resolvedPkg)
                setSize(totalSize)
                if (Build.VERSION.SDK_INT >= 31) {
                    setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
                }
            }
            sessionId = packageInstaller.createSession(params)
            val resultIntent = commitAndAwaitSession(packageInstaller, sessionId, bundle.apkFiles, timeoutMs)
            val status = resultIntent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
            val statusMsg = resultIntent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE).orEmpty()

            val outcome: JSONObject = when (status) {
                PackageInstaller.STATUS_SUCCESS -> JSONObject()
                    .put("installed", true)
                    .put("mode", "package_installer_silent")
                    .put("silent", true)
                    .put("package", resolvedPkg)
                    .put("version_name", baseInfo?.versionName.orEmpty())
                    .put("version_code", baseInfo?.versionCode ?: 0L)
                    .put("split_count", bundle.apkFiles.size)
                    .put("obb_count", 0)
                    .put("permissions_granted", false)
                    .put("source", sourceTag)
                PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                    if (requireSilent) {
                        abandonQuietly(packageInstaller, sessionId)
                        throw InstallFailure(
                            "user_interaction_required",
                            "Silent install requires Shizuku (or Hands must already own this app for silent updates)",
                        )
                    }
                    if (targetIsAgent() && !allowPrimaryHandoff) {
                        abandonQuietly(packageInstaller, sessionId)
                        throw InstallFailure(
                            "primary_handoff_required",
                            "This install requires system confirmation on the physical phone. Connect Shizuku for silent install, or set allow_primary_handoff=true.",
                        )
                    }
                    @Suppress("DEPRECATION")
                    val confirmIntent = if (Build.VERSION.SDK_INT >= 33) {
                        resultIntent.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)
                    } else {
                        resultIntent.getParcelableExtra(Intent.EXTRA_INTENT)
                    } ?: throw InstallFailure("install_failed", "PackageInstaller confirmation intent missing")
                    confirmIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    context.startActivity(confirmIntent)
                    JSONObject()
                        .put("installed", false)
                        .put("pending_user_confirmation", true)
                        .put("needs_user", true)
                        .put("mode", "package_installer_prompt")
                        .put("silent", false)
                        .put("package", resolvedPkg)
                        .put("version_name", baseInfo?.versionName.orEmpty())
                        .put("version_code", baseInfo?.versionCode ?: 0L)
                        .put("split_count", bundle.apkFiles.size)
                        .put("source", sourceTag)
                }
                else -> {
                    val detail = statusMsg.ifBlank { "PackageInstaller status=$status" }
                    throw InstallFailure("install_failed", "Installation failed: $detail")
                }
            }
            return outcome
        } catch (e: Exception) {
            if (sessionId >= 0) abandonQuietly(packageInstaller, sessionId)
            throw e
        } finally {
            extractDir.deleteRecursively()
        }
    }

    private fun commitAndAwaitSession(
        packageInstaller: PackageInstaller,
        sessionId: Int,
        apkFiles: List<File>,
        timeoutMs: Long,
    ): Intent {
        val action = "${context.packageName}.INSTALL_SESSION_${UUID.randomUUID()}"
        val latch = CountDownLatch(1)
        val callbackIntent = AtomicReference<Intent?>(null)
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context?, intent: Intent?) {
                if (intent?.getIntExtra(PackageInstaller.EXTRA_SESSION_ID, -1) == sessionId) {
                    callbackIntent.set(intent)
                    latch.countDown()
                }
            }
        }
        ContextCompat.registerReceiver(
            context,
            receiver,
            IntentFilter(action),
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
        try {
            writeAndCommitSession(packageInstaller, sessionId, apkFiles, action)
            if (!latch.await(timeoutMs, TimeUnit.MILLISECONDS)) {
                abandonQuietly(packageInstaller, sessionId)
                throw InstallFailure("install_timeout", "PackageInstaller session timed out after ${timeoutMs}ms")
            }
            return callbackIntent.get()
                ?: throw InstallFailure("install_failed", "PackageInstaller did not return a status")
        } finally {
            unregisterQuietly(receiver)
        }
    }

    private fun abandonQuietly(packageInstaller: PackageInstaller, sessionId: Int) {
        try { packageInstaller.abandonSession(sessionId) } catch (_: Throwable) {}
    }

    private fun unregisterQuietly(receiver: BroadcastReceiver) {
        try { context.unregisterReceiver(receiver) } catch (_: Throwable) {}
    }

    private fun closeQuietly(closeable: AutoCloseable?) {
        try { closeable?.close() } catch (_: Throwable) {}
    }

    private fun writeAndCommitSession(
        packageInstaller: PackageInstaller,
        sessionId: Int,
        apkFiles: List<File>,
        callbackAction: String,
    ) {
        val session = packageInstaller.openSession(sessionId)
        try {
            for ((index, apk) in apkFiles.withIndex()) {
                val splitName = "${index}_${apk.name.replace(Regex("[^A-Za-z0-9._-]"), "_")}"
                writeSplitToSession(session, splitName, apk)
            }
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
            val pending = PendingIntent.getBroadcast(
                context,
                sessionId,
                Intent(callbackAction).setPackage(context.packageName),
                flags,
            )
            session.commit(pending.intentSender)
        } finally {
            closeQuietly(session)
        }
    }

    private fun writeSplitToSession(session: PackageInstaller.Session, splitName: String, apk: File) {
        val out = session.openWrite(splitName, 0L, apk.length())
        val input = FileInputStream(apk)
        try {
            val buf = ByteArray(65_536)
            while (true) {
                val read = input.read(buf)
                if (read < 0) break
                out.write(buf, 0, read)
            }
            session.fsync(out)
        } finally {
            closeQuietly(input)
            closeQuietly(out)
        }
    }

    companion object {
        const val MAX_UPLOAD_BYTES = 512L * 1024L * 1024L // 512 MiB
        private const val STAGED_MAX_AGE_MS = 60L * 60L * 1000L
        private val UUID_REGEX = Regex("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}")
        private val ALLOWED_EXTENSIONS = listOf(".apk", ".apks", ".xapk", ".apkm", ".zip")

        internal fun sanitizeFilename(raw: String?): String {
            val base = raw.orEmpty().substringAfterLast('/').substringAfterLast('\\')
                .replace(Regex("[^A-Za-z0-9._-]"), "_")
                .take(120)
            return base.ifBlank { "upload.apk" }
        }

        internal fun allowedExtension(filename: String): String? {
            val lower = filename.lowercase(Locale.ROOT)
            return ALLOWED_EXTENSIONS.firstOrNull { lower.endsWith(it) }
        }

        private fun defaultInspect(context: Context, file: File): ArchiveInfo? = runCatching {
            context.packageManager.getPackageArchiveInfo(file.absolutePath, 0)?.let { info ->
                ArchiveInfo(
                    packageName = info.packageName.orEmpty(),
                    versionName = info.versionName.orEmpty(),
                    versionCode = PackageInfoCompat.getLongVersionCode(info),
                )
            }
        }.getOrNull()
    }
}
