package app.hermes.companion.domain

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DeviceReducingActionsTest {
    private fun reduces(action: String, vararg args: Pair<String, String>) =
        DeviceLanePolicy.reducesControl(action) { args.toMap()[it] }

    @Test fun `stop and release verbs always go through`() {
        listOf("device.disarm", "device.agent_screen.stop", "device.accessibility.disable", "device.voice.stop",
            "device.webhooks.delete", "device.scheduler.cancel", "device.events.unsubscribe", "device.notifications.stream.set")
            .forEach { assertTrue(it, reduces(it)) }
    }

    @Test fun `argument-dependent actions only reduce when they turn something off`() {
        assertTrue(reduces("device.display.keep_awake", "action" to "set", "enabled" to "false"))
        assertFalse(reduces("device.display.keep_awake", "action" to "set", "enabled" to "true"))
        assertFalse(reduces("device.display.keep_awake", "action" to "status"))
        assertTrue(reduces("device.recorder.control", "action" to "stop"))
        assertTrue(reduces("device.recorder.control", "action" to "pause"))
        assertFalse(reduces("device.recorder.control", "action" to "start"))
        assertTrue(reduces("device.secure_entry", "action" to "cancel"))
        assertFalse(reduces("device.secure_entry", "action" to "request"))
    }

    @Test fun `arming, renewing, driving and reading are never treated as reducing`() {
        listOf("device.arm", "device.arm.renew", "device.click", "device.snapshot", "device.sms.list", "device.shell.exec",
            "device.webhooks.set", "device.scheduler.set", "device.events.subscribe", "device.camera.capture", "device.nothing")
            .forEach { assertFalse(it, reduces(it)) }
    }

    @Test fun `every reducing action is a registered capability`() {
        listOf("device.disarm", "device.agent_screen.stop", "device.accessibility.disable", "device.voice.stop",
            "device.webhooks.delete", "device.scheduler.cancel", "device.events.unsubscribe", "device.notifications.stream.set",
            "device.display.keep_awake", "device.recorder.control", "device.secure_entry")
            .forEach { assertTrue(it, it in DeviceLanePolicy.CAPABILITIES) }
    }
}
