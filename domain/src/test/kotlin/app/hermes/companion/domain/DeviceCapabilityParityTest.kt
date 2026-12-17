package app.hermes.companion.domain

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/**
 * Keeps the phone-control capability list from drifting between Hands' tool catalog, the host plugin's allowlist
 * and Companion's lane list ([DeviceLanePolicy.CAPABILITIES], the single list Companion registers with the host).
 *
 * Drift here is silent in production: a missing entry just means the agent never sees that tool.
 */
class DeviceCapabilityParityTest {
    private val root: File = generateSequence(File(System.getProperty("user.dir") ?: ".").absoluteFile) { it.parentFile }
        .first { File(it, "hands-mcp/tool_catalog.json").isFile }

    private fun catalogActions(): Set<String> {
        // Each tool has `"action": "device.x"`; excluded host tools carry none.
        val text = File(root, "hands-mcp/tool_catalog.json").readText()
        return Regex("\"action\"\\s*:\\s*\"(device\\.[a-z0-9_.]+)\"").findAll(text).map { it.groupValues[1] }.toSet()
    }

    private val brokerSource: String by lazy {
        // Comments may mention actions; only quoted names count.
        File(root, "hermes-plugin/broker.py").readLines().joinToString("\n") { it.substringBefore('#') }
    }

    /** The quoted `device.*` names inside `NAME = frozenset( ... )`, whatever the whitespace or bracket style. */
    private fun pluginSet(name: String): Set<String> {
        assumeTrue(File(root, "hermes-plugin/broker.py").isFile)
        val start = Regex("(?m)^$name\\s*=\\s*frozenset\\s*\\(").find(brokerSource)
        assertTrue("could not find $name in broker.py", start != null)
        var depth = 1
        var i = start!!.range.last + 1
        val from = i
        while (i < brokerSource.length && depth > 0) {
            when (brokerSource[i]) { '(' -> depth++; ')' -> depth-- }
            i++
        }
        assertTrue("unbalanced $name in broker.py", depth == 0)
        val names = Regex("[\"'](device\\.[a-z0-9_.]+)[\"']").findAll(brokerSource.substring(from, i - 1)).map { it.groupValues[1] }.toSet()
        assertTrue("$name parsed as empty", names.isNotEmpty())
        return names
    }

    private fun pluginAllowlist() = pluginSet("ALLOWLIST")

    @Test fun `lane list has no duplicates`() {
        val dupes = DeviceLanePolicy.CAPABILITIES.groupBy { it }.filterValues { it.size > 1 }.keys
        assertTrue("duplicate capabilities: $dupes", dupes.isEmpty())
    }

    @Test fun `every Hands catalog action reaches the host through the lane`() {
        val missing = catalogActions() - DeviceLanePolicy.CAPABILITIES.toSet() - CATALOG_NOT_ON_LANE
        assertTrue("catalog actions missing from DeviceLanePolicy.CAPABILITIES: ${missing.sorted()}", missing.isEmpty())
    }

    @Test fun `every host plugin allowlisted action is registered by Companion`() {
        val missing = pluginAllowlist() - DeviceLanePolicy.CAPABILITIES.toSet()
        assertTrue("plugin ALLOWLIST actions Companion never registers: ${missing.sorted()}", missing.isEmpty())
    }

    @Test fun `everything Companion registers is allowed by the host plugin or documented`() {
        // The other direction: a lane action the plugin refuses is advertised but can never be called.
        val dead = DeviceLanePolicy.CAPABILITIES.toSet() - pluginAllowlist() - LANE_NOT_ALLOWLISTED
        assertTrue("lane actions missing from the plugin ALLOWLIST: ${dead.sorted()}", dead.isEmpty())
    }

    @Test fun `the no-accessibility set is the same on the phone and in the plugin`() {
        assertEquals(DeviceLanePolicy.L0_NO_A11Y, pluginSet("L0_NO_A11Y"))
    }

    @Test fun `the disarmed-read set differs from the plugin only in the documented ways`() {
        // The phone is stricter: Hands needs a lease for every action in the plugin's extra list, so the phone
        // refuses them while disarmed instead of passing them through. Do not copy them across (see the backlog doc).
        val plugin = pluginSet("L0_PASSIVE")
        assertEquals(PLUGIN_PASSIVE_ONLY, plugin - DeviceLanePolicy.L0_PASSIVE)
        assertEquals(PHONE_PASSIVE_ONLY, DeviceLanePolicy.L0_PASSIVE - plugin)
    }

    @Test fun `screen-driving actions never skip the accessibility and protected-app checks`() {
        val leaked = SCREEN_DRIVING.filter { it in DeviceLanePolicy.L0_NO_A11Y }
        assertTrue("screen-driving actions in L0_NO_A11Y: $leaked", leaked.isEmpty())
        val inPlugin = SCREEN_DRIVING.filter { it in pluginSet("L0_NO_A11Y") }
        assertTrue("screen-driving actions in the plugin's L0_NO_A11Y: $inPlugin", inPlugin.isEmpty())
        assertTrue(SCREEN_DRIVING.all { it in DeviceLanePolicy.CAPABILITIES })
    }

    @Test fun `Companion registers nothing Hands does not offer`() {
        val unknown = DeviceLanePolicy.CAPABILITIES.toSet() - catalogActions() - COMPANION_ONLY
        assertTrue("lane actions not in the Hands catalog: ${unknown.sorted()}", unknown.isEmpty())
    }

    @Test fun `documented exceptions stay real`() {
        // An exception that no longer applies should be deleted, not left to hide a future gap.
        assertTrue(CATALOG_NOT_ON_LANE.all { it in catalogActions() })
        assertTrue(CATALOG_NOT_ON_LANE.none { it in DeviceLanePolicy.CAPABILITIES })
        assertTrue(COMPANION_ONLY.all { it in DeviceLanePolicy.CAPABILITIES })
        assertTrue(COMPANION_ONLY.none { it in catalogActions() })
    }

    @Test fun `filterCapabilities keeps only registered actions`() {
        assertEquals(listOf("device.audio.route"), DeviceLanePolicy.filterCapabilities(listOf("device.audio.route", "device.root")))
    }

    private companion object {
        /** In the lane list but not in the plugin ALLOWLIST: Companion answers it itself (the notification stream controls). */
        val LANE_NOT_ALLOWLISTED = setOf("device.notifications")

        /** The plugin lets these through while disarmed; Hands needs a lease for them, so the phone says "disarmed" first. */
        val PLUGIN_PASSIVE_ONLY = setOf(
            "device.bluetooth.status", "device.calls.state", "device.events.list", "device.events.poll",
            "device.packages.inspect", "device.recorder.status", "device.recorder.transcripts.ack",
            "device.recorder.transcripts.list", "device.recorder.transcripts.search", "device.scheduler.list",
            "device.sensors.list", "device.webhooks.list", "device.wifi.status",
        )
        val PHONE_PASSIVE_ONLY = setOf("device.notifications.nls.enable")

        /** Drive or read the screen: they need accessibility and the protected-app check. */
        val SCREEN_DRIVING = setOf(
            "device.snapshot", "device.screenshot", "device.click", "device.long_press", "device.double_tap", "device.pinch",
            "device.swipe", "device.scroll", "device.type", "device.press", "device.open_app", "device.apps",
            "device.ocr_snapshot", "device.ui.batch", "device.ui.scroll_until", "device.ui.wait_for", "device.display.move_task",
        )

        /** In the Hands catalog, but the host plugin does not allow them: Companion drives notifications locally and live streaming is direct MCP opt-in. */
        val CATALOG_NOT_ON_LANE = setOf(
            "device.notifications.ack", "device.notifications.clear", "device.notifications.list",
            "device.touch", "device.stream.status", "device.stream.start", "device.stream.stop",
        )

        /** Registered by Companion, answered without a Hands catalog tool of their own. */
        val COMPANION_ONLY = setOf("device.noop", "device.arm.renew", "device.notifications")
    }
}
