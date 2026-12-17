package app.hermes.hands

import android.app.Application
import app.hermes.companion.domain.DeviceLanePolicy
import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Hands' own capability set against the tool catalog and the list Companion registers with the host. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class HandsCapabilityParityTest {
    private val root: File = generateSequence(File(System.getProperty("user.dir") ?: ".").absoluteFile) { it.parentFile }
        .first { File(it, "hands-mcp/tool_catalog.json").isFile }

    private val catalog: Set<String> = Regex("\"action\"\\s*:\\s*\"(device\\.[a-z0-9_.]+)\"")
        .findAll(File(root, "hands-mcp/tool_catalog.json").readText()).map { it.groupValues[1] }.toSet()

    @Test fun `Hands implements every action in its own tool catalog`() {
        val missing = catalog - HandsRuntime.CAPABILITIES
        assertTrue("catalog actions Hands does not implement: ${missing.sorted()}", missing.isEmpty())
    }

    @Test fun `Hands implements every action Companion registers except Companion-only ones`() {
        val missing = DeviceLanePolicy.CAPABILITIES.toSet() - HandsRuntime.CAPABILITIES - COMPANION_ANSWERED
        assertTrue("lane actions Hands does not implement: ${missing.sorted()}", missing.isEmpty())
    }

    private companion object {
        /** Answered by Companion itself without asking Hands. */
        val COMPANION_ANSWERED = setOf("device.notifications")
    }
}
