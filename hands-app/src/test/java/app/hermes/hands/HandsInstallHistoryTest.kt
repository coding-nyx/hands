package app.hermes.hands

import android.app.Application
import java.io.File
import java.nio.file.Files
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class HandsInstallHistoryTest {
    private lateinit var tempDir: File

    @Before fun setUp() {
        tempDir = Files.createTempDirectory("install-history-test").toFile()
    }

    @After fun tearDown() {
        tempDir.deleteRecursively()
    }

    @Test fun persistsAndCapsEntriesMostRecentFirst() {
        val file = File(tempDir, "history.json")
        val history = HandsInstallHistory(file, maxEntries = 3)
        for (i in 1..5) {
            history.record(
                InstallHistoryEntry(
                    id = "id-$i",
                    timestampMs = i * 1000L,
                    packageName = "com.example.app$i",
                    appLabel = "App $i",
                    versionName = "1.0.$i",
                    versionCode = i.toLong(),
                    source = "upload",
                    mode = "shizuku_session",
                    clientLabel = "Laptop MCP",
                    success = true,
                    silent = true,
                    splitCount = 2,
                ),
            )
        }
        assertEquals(listOf("com.example.app5", "com.example.app4", "com.example.app3"), history.entries().map { it.packageName })

        // Reload from disk and confirm persistence.
        val reloaded = HandsInstallHistory(file, maxEntries = 3)
        assertEquals(3, reloaded.entries().size)
        assertEquals("com.example.app5", reloaded.entries().first().packageName)
        assertEquals(2, reloaded.entries().first().splitCount)
        assertEquals(2, reloaded.toJsonArray(limit = 2).length())

        reloaded.clear()
        assertTrue(reloaded.entries().isEmpty())
        assertFalse(file.exists())
    }
}
