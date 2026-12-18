package app.hermes.hands.engine

import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.Assert.*
import org.junit.After
import org.junit.Before
import org.junit.Test

class ApkBundleExtractorTest {
    private lateinit var tempDir: File

    @Before fun setUp() {
        tempDir = Files.createTempDirectory("apk-bundle-test").toFile()
    }

    @After fun tearDown() {
        tempDir.deleteRecursively()
    }

    private fun makeZip(name: String, entries: Map<String, ByteArray>): File {
        val file = File(tempDir, name)
        ZipOutputStream(FileOutputStream(file)).use { zos ->
            for ((entryName, bytes) in entries) {
                zos.putNextEntry(ZipEntry(entryName))
                zos.write(bytes)
                zos.closeEntry()
            }
        }
        return file
    }

    private fun fakeApkBytes(tag: String): ByteArray {
        val f = makeZip("tmp-$tag-${System.nanoTime()}.apk", mapOf("AndroidManifest.xml" to tag.toByteArray()))
        return f.readBytes().also { f.delete() }
    }

    @Test fun singleApkIsRecognizedDirectlyWithoutExtractingInnerEntries() {
        val apk = makeZip("app.apk", mapOf("AndroidManifest.xml" to "manifest".toByteArray(), "classes.dex" to "dex".toByteArray()))
        val extracted = ApkBundleExtractor.extractInputs(listOf(apk), File(tempDir, "out"))
        assertEquals(1, extracted.apkFiles.size)
        assertEquals(apk.absolutePath, extracted.apkFiles.single().absolutePath)
        assertTrue(extracted.obbFiles.isEmpty())
    }

    @Test fun splitBundleFiltersIncompatibleAbisAndExtractsObb() {
        val bundle = makeZip(
            "game.xapk",
            mapOf(
                "manifest.json" to """{"package_name":"com.example.game"}""".toByteArray(),
                "base.apk" to fakeApkBytes("base"),
                "split_config.arm64_v8a.apk" to fakeApkBytes("arm64"),
                "split_config.armeabi_v7a.apk" to fakeApkBytes("armv7"),
                "split_config.x86_64.apk" to fakeApkBytes("x86_64"),
                "split_config.xxhdpi.apk" to fakeApkBytes("dpi"),
                "Android/obb/com.example.game/main.1.com.example.game.obb" to "obb-payload".toByteArray(),
            ),
        )
        val extracted = ApkBundleExtractor.extractInputs(
            inputs = listOf(bundle),
            extractDir = File(tempDir, "out"),
            supportedAbis = listOf("arm64-v8a", "armeabi-v7a"),
        )
        val names = extracted.apkFiles.map { it.name }
        assertEquals("base.apk", names.first())
        assertTrue(names.contains("split_config.arm64_v8a.apk"))
        assertTrue(names.contains("split_config.xxhdpi.apk"))
        assertFalse(names.contains("split_config.armeabi_v7a.apk"))
        assertFalse(names.contains("split_config.x86_64.apk"))
        assertEquals(1, extracted.obbFiles.size)
        assertEquals("main.1.com.example.game.obb", extracted.obbFiles.single().file.name)
    }

    @Test fun zipSlipPathTraversalIsRejected() {
        val evil = makeZip("evil.apks", mapOf("../escape.apk" to fakeApkBytes("bad")))
        val failure = runCatching {
            ApkBundleExtractor.extractInputs(listOf(evil), File(tempDir, "out"))
        }.exceptionOrNull()
        assertTrue(failure is InstallFailure)
        assertEquals("invalid_bundle", (failure as InstallFailure).code)
    }

    @Test fun uncompressedSizeCapIsEnforced() {
        val large = makeZip("big.apks", mapOf("base.apk" to ByteArray(4096) { 0x42 }))
        val failure = runCatching {
            ApkBundleExtractor.extractInputs(listOf(large), File(tempDir, "out"), maxUncompressedBytes = 1024)
        }.exceptionOrNull()
        assertTrue(failure is InstallFailure)
        assertEquals("bundle_too_large", (failure as InstallFailure).code)
    }

    @Test fun entryCountCapIsEnforced() {
        val entries = (1..5).associate { "split_$it.apk" to fakeApkBytes("s$it") }
        val bundle = makeZip("many.apks", entries)
        val failure = runCatching {
            ApkBundleExtractor.extractInputs(listOf(bundle), File(tempDir, "out"), maxEntries = 3)
        }.exceptionOrNull()
        assertTrue(failure is InstallFailure)
        assertEquals("invalid_bundle", (failure as InstallFailure).code)
    }
}
