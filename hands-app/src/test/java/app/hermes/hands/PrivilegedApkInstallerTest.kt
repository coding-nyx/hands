package app.hermes.hands

import android.app.Application
import app.hermes.hands.engine.InstallFailure
import app.hermes.hands.engine.PrivilegedApkInstaller
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class PrivilegedApkInstallerTest {
    private lateinit var tempDir: File
    private lateinit var stageDir: File
    private lateinit var obbDir: File

    @Before fun setUp() {
        tempDir = Files.createTempDirectory("priv-installer-test").toFile()
        stageDir = File(tempDir, "stage").apply { mkdirs() }
        obbDir = File(tempDir, "obb").apply { mkdirs() }
    }

    @After fun tearDown() {
        tempDir.deleteRecursively()
    }

    private fun makeApk(name: String, pkg: String): File {
        val file = File(tempDir, name)
        ZipOutputStream(FileOutputStream(file)).use { zos ->
            zos.putNextEntry(ZipEntry("AndroidManifest.xml"))
            zos.write(pkg.toByteArray())
            zos.closeEntry()
        }
        return file
    }

    private fun inspector(mapping: Map<String, PrivilegedApkInstaller.ArchiveMetadata>): (File) -> PrivilegedApkInstaller.ArchiveMetadata? = { file ->
        mapping.entries.firstOrNull { file.name.contains(it.key) }?.value
    }

    private fun baseArgs(vararg pairs: Pair<String, Any>): JSONObject = JSONObject().apply {
        put("deny_packages", JSONArray(listOf("app.hermes.hands", "com.android.settings", "com.bank.*")))
        pairs.forEach { (k, v) -> put(k, v) }
    }

    @Test fun multiSplitInstallCreatesWritesStreamsAndCommitsWithAllFlags() {
        val baseApk = makeApk("base.apk", "com.example.demo")
        val splitApk = makeApk("split_arm64.apk", "com.example.demo")
        val recorded = mutableListOf<Pair<List<String>, File?>>()
        val runner = object : PrivilegedApkInstaller.ProcessRunner {
            override fun run(argv: List<String>, timeoutMs: Long, stdinFile: File?): PrivilegedApkInstaller.ProcessResult {
                recorded += argv to stdinFile
                return when (argv[1]) {
                    "install-create" -> PrivilegedApkInstaller.ProcessResult(0, "Success: created install session [4242]\n", "")
                    "install-write" -> PrivilegedApkInstaller.ProcessResult(0, "Success: streamed ${stdinFile?.length()} bytes\n", "")
                    "install-commit" -> PrivilegedApkInstaller.ProcessResult(0, "Success\n", "")
                    else -> PrivilegedApkInstaller.ProcessResult(0, "", "")
                }
            }
        }
        val meta = PrivilegedApkInstaller.ArchiveMetadata("com.example.demo", "2.1.0", 210L)
        val installer = PrivilegedApkInstaller(
            inspectArchive = { meta },
            runner = runner,
            stageRoot = stageDir,
            obbRoot = obbDir,
            sdkInt = 35,
            supportedAbis = listOf("arm64-v8a"),
        )
        val res = installer.installFromArgs(
            baseArgs(
                "paths" to JSONArray(listOf(baseApk.absolutePath, splitApk.absolutePath)),
                "installer_package" to "com.android.vending",
            ),
        )
        assertTrue(res.getBoolean("installed"))
        assertTrue(res.getBoolean("silent"))
        assertEquals("shizuku_session", res.getString("mode"))
        assertEquals("com.example.demo", res.getString("package"))
        assertEquals("2.1.0", res.getString("version_name"))
        assertEquals(210L, res.getLong("version_code"))
        assertEquals(2, res.getInt("split_count"))

        val createCmd = recorded[0].first
        assertTrue(createCmd.containsAll(listOf("/system/bin/pm", "install-create", "-r", "-d", "-g", "-t", "--bypass-low-target-sdk-block", "--user", "0", "-i", "com.android.vending")))
        assertEquals("install-write", recorded[1].first[1])
        assertEquals("4242", recorded[1].first[4])
        assertNotNull(recorded[1].second)
        assertEquals("install-write", recorded[2].first[1])
        assertEquals(listOf("/system/bin/pm", "install-commit", "4242"), recorded[3].first)
        assertTrue("Staging directory is cleaned up", stageDir.listFiles().orEmpty().isEmpty())
    }

    @Test fun mixedPackageSplitsAreRefusedBeforeCreatingPmSession() {
        val apkA = makeApk("alpha.apk", "com.example.a")
        val apkB = makeApk("beta.apk", "com.example.b")
        var pmInvoked = false
        val runner = object : PrivilegedApkInstaller.ProcessRunner {
            override fun run(argv: List<String>, timeoutMs: Long, stdinFile: File?): PrivilegedApkInstaller.ProcessResult {
                pmInvoked = true
                return PrivilegedApkInstaller.ProcessResult(0, "Success", "")
            }
        }
        val installer = PrivilegedApkInstaller(
            inspectArchive = inspector(
                mapOf(
                    "input_0" to PrivilegedApkInstaller.ArchiveMetadata("com.example.a", "1.0", 1),
                    "input_1" to PrivilegedApkInstaller.ArchiveMetadata("com.example.b", "1.0", 1),
                ),
            ),
            runner = runner,
            stageRoot = stageDir,
            obbRoot = obbDir,
        )
        val err = runCatching {
            installer.installFromArgs(baseArgs("paths" to JSONArray(listOf(apkA.absolutePath, apkB.absolutePath))))
        }.exceptionOrNull()
        assertTrue(err is InstallFailure)
        assertEquals("invalid_bundle", (err as InstallFailure).code)
        assertFalse("pm must never be invoked on mixed-package bundles", pmInvoked)
    }

    @Test fun protectedPackageInAnySplitIsRefused() {
        val apk = makeApk("bank.apk", "com.bank.wallet")
        val installer = PrivilegedApkInstaller(
            inspectArchive = { PrivilegedApkInstaller.ArchiveMetadata("com.bank.wallet", "1.0", 1) },
            runner = object : PrivilegedApkInstaller.ProcessRunner {
                override fun run(argv: List<String>, timeoutMs: Long, stdinFile: File?): PrivilegedApkInstaller.ProcessResult {
                    throw AssertionError("pm should not run")
                }
            },
            stageRoot = stageDir,
            obbRoot = obbDir,
        )
        val err = runCatching {
            installer.installFromArgs(baseArgs("path" to apk.absolutePath))
        }.exceptionOrNull()
        assertTrue(err is InstallFailure)
        assertEquals("protected_package", (err as InstallFailure).code)
    }

    @Test fun failedCommitAbandonsSessionAndExtractsFailureReason() {
        val apk = makeApk("broken.apk", "com.example.broken")
        val cmds = mutableListOf<List<String>>()
        val runner = object : PrivilegedApkInstaller.ProcessRunner {
            override fun run(argv: List<String>, timeoutMs: Long, stdinFile: File?): PrivilegedApkInstaller.ProcessResult {
                cmds += argv
                return when (argv[1]) {
                    "install-create" -> PrivilegedApkInstaller.ProcessResult(0, "Success: created install session [99]", "")
                    "install-write" -> PrivilegedApkInstaller.ProcessResult(0, "Success: streamed", "")
                    "install-commit" -> PrivilegedApkInstaller.ProcessResult(1, "Failure [INSTALL_FAILED_UPDATE_INCOMPATIBLE: signatures do not match]", "")
                    else -> PrivilegedApkInstaller.ProcessResult(0, "Success", "")
                }
            }
        }
        val installer = PrivilegedApkInstaller(
            inspectArchive = { PrivilegedApkInstaller.ArchiveMetadata("com.example.broken", "1.0", 1) },
            runner = runner,
            stageRoot = stageDir,
            obbRoot = obbDir,
        )
        val err = runCatching {
            installer.installFromArgs(baseArgs("path" to apk.absolutePath))
        }.exceptionOrNull() as InstallFailure
        assertEquals("install_failed", err.code)
        assertTrue(err.message.contains("INSTALL_FAILED_UPDATE_INCOMPATIBLE"))
        assertEquals(listOf("/system/bin/pm", "install-abandon", "99"), cmds.last())
    }
}
