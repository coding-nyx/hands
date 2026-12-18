package app.hermes.companion.domain

import app.hermes.companion.model.DeviceArm
import app.hermes.companion.model.DeviceResult

/** Device-lane WSS: ticket in subprotocol only. Never a query param. */
object DeviceLanePolicy {
    const val PROTOCOL = "hermes-mobile-control-v1"
    const val TICKET_PREFIX = "hermes-mobile-control-ticket."
    const val TICKET_TTL_MS = 30_000L
    const val PROTOCOL_VERSION = 1
    const val IDLE_DISARM_MS = 3_600_000L
    const val MIN_HOLD_SECONDS = 30L
    const val MAX_HOLD_SECONDS = 7_200L

    val CAPABILITIES = listOf(
        "device.noop",
        "device.snapshot",
        "device.click",
        "device.type",
        "device.secure_entry",
        "device.swipe",
        "device.scroll",
        "device.press",
        "device.open_app",
        "device.apps",
        "device.wait",
        "device.screenshot",
        "device.arm",
        "device.arm.renew",
        "device.agent_screen.start",
        "device.agent_screen.status",
        "device.agent_screen.stop",
        "device.status",
        "device.display.keep_awake",
        "device.display.brightness.get",
        "device.display.brightness.set",
        "device.disarm",
        "device.notifications",
        "device.files.access",
        "device.files.enable",
        "device.files",
        "device.accessibility.status",
        "device.accessibility.enable",
        "device.accessibility.disable",
        "device.accessibility.services",
        "device.accessibility.service.set",
        "device.secure_settings.list",
        "device.secure_settings.set",
        // L0 (direct API) tools — do not require a11y and are not scoped to the foreground app.
        "device.audio.volume.get",
        "device.audio.volume.set",
        "device.audio.ringer",
        "device.media.sessions",
        "device.media.now_playing",
        "device.media.control",
        "device.clipboard.get",
        "device.clipboard.set",
        "device.device.info",
        // L0 stream/NLS controls — open the system NLS settings page, or read/toggle
        // the phone's shade-notification stream. `nls.enable` and the stream read are
        // passive; the stream write mutates sticky state so it is destructive.
        "device.notifications.nls",
        "device.notifications.nls.enable",
        "device.notifications.stream",
        "device.notifications.stream.set",
        // L0 notification actions — act on a shade notification instead of tapping its UI.
        "device.notifications.actions",
        "device.notifications.action",
        "device.notifications.reply",
        "device.notifications.dismiss",
        "device.notifications.snooze",
        // L0 messaging / call-log / contacts. Provider queries and one SmsManager call.
        "device.sms.list",
        "device.sms.send",
        "device.sms.compose",
        "device.calls.log",
        "device.calls.dial",
        "device.calls.place",
        "device.contacts.search",
        // L0 voice out. No permission, works with the screen off.
        "device.voice.speak",
        "device.voice.stop",
        "device.voice.status",
        // L2 intent handoffs and L0 read surfaces.
        "device.alarm.set",
        "device.alarm.dismiss",
        "device.alarm.show",
        "device.alarm.snooze",
        "device.timer.set",
        "device.timer.dismiss",
        "device.timer.reset",
        "device.timer.show",
        "device.media.play_search",
        "device.calendar.add",
        "device.share",
        "device.settings.open",
        "device.apps.uninstall",
        "device.apps.install",
        "device.apps.install_history",
        "device.torch",
        "device.calendar.list",
        "device.location.last",
        "device.battery",
        "device.power.state",
        "device.thermal",
        "device.apps.usage",
        "device.audio.dnd",
        "device.audio.dnd.set",
        "device.telemetry",
        "device.gates.get",
        "device.gates.set",
        "device.shell.exec",
        "device.power.wake",
        "device.keyguard.dismiss",
        "device.shizuku.connect",
        // Everything else Hands offers (see hands-mcp/tool_catalog.json). DeviceCapabilityParityTest keeps this
        // list, the host plugin allowlist and the Hands tool catalog in step; add an action here when Hands gains one.
        // Screen-driving gestures and macros (they need accessibility):
        "device.display.move_task",
        "device.double_tap",
        "device.long_press",
        "device.ocr_snapshot",
        "device.pinch",
        "device.ui.batch",
        "device.ui.scroll_until",
        "device.ui.wait_for",
        // Direct APIs (no accessibility needed; arming still required, see L0_NO_A11Y):
        "device.audio.route",
        "device.bluetooth.devices",
        "device.bluetooth.set",
        "device.bluetooth.status",
        "device.calendar.create",
        "device.calendar.delete",
        "device.calendar.update",
        "device.calls.control",
        "device.calls.state",
        "device.camera.capture",
        "device.camera.scan_qr",
        "device.contacts.create",
        "device.contacts.delete",
        "device.contacts.update",
        "device.events.list",
        "device.events.poll",
        "device.events.subscribe",
        "device.events.unsubscribe",
        "device.haptics.vibrate",
        "device.intent.launch",
        "device.location.current",
        "device.mediastore.recent",
        "device.network.control",
        "device.open_uri",
        "device.packages.inspect",
        "device.packages.manage",
        "device.recorder.audio.pull",
        "device.recorder.call_sync",
        "device.recorder.control",
        "device.recorder.status",
        "device.recorder.transcripts.ack",
        "device.recorder.transcripts.list",
        "device.recorder.transcripts.search",
        "device.scheduler.cancel",
        "device.scheduler.list",
        "device.scheduler.set",
        "device.sensors.list",
        "device.sensors.read",
        "device.webhooks.delete",
        "device.webhooks.list",
        "device.webhooks.set",
        "device.webhooks.test",
        "device.wifi.scan",
        "device.wifi.set",
        "device.wifi.status",
    )

    /**
     * Actions that only take control or reach away from the agent. They stay allowed when Companion and Hands
     * disagree on protocol version, so a mismatch can never leave someone unable to stop things.
     * Everything else (arming, renewing, driving, reading) is blocked on a mismatch.
     */
    private val REDUCING_ACTIONS: Set<String> = setOf(
        "device.disarm",
        "device.agent_screen.stop",
        "device.accessibility.disable",
        "device.voice.stop",
        "device.webhooks.delete",
        "device.scheduler.cancel",
        "device.events.unsubscribe",
        // Turning the stream off (the catalog only allows enabled=false).
        "device.notifications.stream.set",
    )

    /** [argument] returns the string form of a command argument, or null if absent. */
    fun reducesControl(action: String, argument: (String) -> String?): Boolean = when (action) {
        in REDUCING_ACTIONS -> true
        "device.display.keep_awake" -> argument("action") == "set" && argument("enabled") == "false"
        "device.recorder.control" -> argument("action") in setOf("stop", "pause")
        "device.secure_entry" -> argument("action") == "cancel"
        else -> false
    }

    /**
     * L0 actions skip the a11y-bound gate and the protected-package gate. They are
     * short-lived, capability-scoped platform calls. Arming is still enforced for the
     * destructive subset (volume-set, ringer-set, media-control, clipboard-set) by the
     * lane policy; passive reads may also be allowed while disarmed.
     */
    val L0_NO_A11Y: Set<String> = setOf(
        "device.agent_screen.start",
        "device.agent_screen.status",
        "device.arm.renew",
        "device.status",
        "device.display.brightness.get",
        "device.display.brightness.set",
        "device.accessibility.status",
        "device.accessibility.enable",
        "device.accessibility.services",
        "device.accessibility.service.set",
        "device.secure_settings.list",
        "device.secure_settings.set",
        "device.files.access",
        "device.files.enable",
        "device.files",
        "device.audio.volume.get",
        "device.audio.volume.set",
        "device.audio.ringer",
        "device.media.sessions",
        "device.media.now_playing",
        "device.media.control",
        "device.clipboard.get",
        "device.clipboard.set",
        "device.device.info",
        "device.notifications.nls",
        "device.notifications.nls.enable",
        "device.notifications.stream",
        "device.notifications.stream.set",
        "device.notifications.actions",
        "device.notifications.action",
        "device.notifications.reply",
        "device.notifications.dismiss",
        "device.notifications.snooze",
        "device.sms.list",
        "device.sms.send",
        "device.sms.compose",
        "device.calls.log",
        "device.calls.dial",
        "device.calls.place",
        "device.contacts.search",
        "device.voice.speak",
        "device.voice.stop",
        "device.voice.status",
        "device.alarm.set",
        "device.alarm.dismiss",
        "device.alarm.show",
        "device.alarm.snooze",
        "device.timer.set",
        "device.timer.dismiss",
        "device.timer.reset",
        "device.timer.show",
        "device.media.play_search",
        "device.calendar.add",
        "device.share",
        "device.settings.open",
        "device.apps.uninstall",
        "device.apps.install",
        "device.apps.install_history",
        "device.torch",
        "device.calendar.list",
        "device.location.last",
        "device.battery",
        "device.power.state",
        "device.thermal",
        "device.apps.usage",
        "device.audio.dnd",
        "device.audio.dnd.set",
        "device.telemetry",
        "device.gates.get",
        "device.gates.set",
        "device.shell.exec",
        "device.power.wake",
        "device.keyguard.dismiss",
        "device.shizuku.connect",
        // Direct Hands APIs added with the full catalog. Not passive: each needs arming.
        "device.audio.route",
        "device.bluetooth.devices",
        "device.bluetooth.set",
        "device.bluetooth.status",
        "device.calendar.create",
        "device.calendar.delete",
        "device.calendar.update",
        "device.calls.control",
        "device.calls.state",
        "device.camera.capture",
        "device.camera.scan_qr",
        "device.contacts.create",
        "device.contacts.delete",
        "device.contacts.update",
        "device.events.list",
        "device.events.poll",
        "device.events.subscribe",
        "device.events.unsubscribe",
        "device.haptics.vibrate",
        "device.intent.launch",
        "device.location.current",
        "device.mediastore.recent",
        "device.network.control",
        "device.open_uri",
        "device.packages.inspect",
        "device.packages.manage",
        "device.recorder.audio.pull",
        "device.recorder.call_sync",
        "device.recorder.control",
        "device.recorder.status",
        "device.recorder.transcripts.ack",
        "device.recorder.transcripts.list",
        "device.recorder.transcripts.search",
        "device.scheduler.cancel",
        "device.scheduler.list",
        "device.scheduler.set",
        "device.sensors.list",
        "device.sensors.read",
        "device.webhooks.delete",
        "device.webhooks.list",
        "device.webhooks.set",
        "device.webhooks.test",
        "device.wifi.scan",
        "device.wifi.set",
        "device.wifi.status",
    )

    /**
     * Read-only/passive L0 actions that are allowed even when the lane is DISARMED
     * (e.g. health checks, listing sessions). Destructive ones still require ARM.
     */
    val L0_PASSIVE: Set<String> = setOf(
        "device.agent_screen.status",
        "device.status",
        "device.display.brightness.get",
        "device.accessibility.status",
        "device.files.access",
        "device.audio.volume.get",
        "device.media.sessions",
        "device.media.now_playing",
        "device.device.info",
        "device.notifications.nls",
        "device.notifications.nls.enable",
        "device.notifications.stream",
        // Listing a notification's buttons is a read; firing one is not.
        "device.notifications.actions",
        // Reading whether a TTS engine exists is harmless; speaking out loud is not.
        "device.voice.status",
        // Health telemetry about the phone itself: no personal data, and an agent needs it to
        // judge whether the phone is even worth driving (screen off, thermally throttled, flat).
        "device.battery",
        "device.power.state",
        "device.thermal",
        "device.audio.dnd",
        "device.telemetry",
        "device.gates.get",
        "device.power.wake",
        "device.keyguard.dismiss",
        "device.shizuku.connect",
        "device.apps.install_history",
        // NOTE: calendar.list, location.last and apps.usage are reads but are deliberately NOT
        // passive — they are personal data, so they sit behind arming exactly like sms.list.
        // NOTE: sms.list, calls.log and contacts.search are reads but are deliberately NOT
        // passive. Arming is the user's consent, and one sms.list hands an agent the whole
        // message history — a disclosure that should not happen on an unarmed phone.
        // NOTE: clipboard.get is not passive either: clipboards routinely hold passwords and
        // one-time codes the user just copied.
    )

    /**
     * Built-in denylist is empty by design. Protection is user-managed via [isProtected]
     * `extra` (StickyStore custom rules synced to the host). Exact id or `prefix.*`.
     */
    val PROTECTED_PACKAGES: Set<String> = emptySet()

    private val PACKAGE_RE = Regex("^[a-zA-Z_][a-zA-Z0-9_]*(\\.[a-zA-Z0-9_]+)+$")

    /** Trim/lowercase a user-typed package (optionally `prefix.*`). Null if it is not a package id. */
    fun normalizePackage(raw: String): String? {
        val p = raw.trim().lowercase()
        if (p.isBlank()) return null
        val wild = p.endsWith("*")
        val body = if (wild) p.removeSuffix("*").removeSuffix(".") else p
        if (!PACKAGE_RE.matches(body)) return null
        return if (wild) "$body.*" else body
    }

    fun matchesRule(pkg: String, rule: String): Boolean {
        if (rule.endsWith("*")) {
            val prefix = rule.removeSuffix("*")
            return pkg.startsWith(prefix) || pkg == prefix.removeSuffix(".")
        }
        return pkg == rule
    }

    fun isProtected(pkg: String, extra: Set<String> = emptySet()): Boolean {
        val p = pkg.trim().lowercase()
        if (p.isBlank()) return false
        return PROTECTED_PACKAGES.any { matchesRule(p, it) } || extra.any { matchesRule(p, it) }
    }

    fun ticketSubprotocol(ticket: String): String = TICKET_PREFIX + ticket.trim()

    fun subprotocols(ticket: String): List<String> = listOf(PROTOCOL, ticketSubprotocol(ticket))

    fun protocolHeader(ticket: String): String = subprotocols(ticket).joinToString(", ")

    fun parseTicket(header: String): String? {
        val parts = header.split(',').map { it.trim() }.filter { it.isNotBlank() }
        return parts.firstOrNull { it.startsWith(TICKET_PREFIX) }?.removePrefix(TICKET_PREFIX)
            ?.takeIf { it.isNotBlank() }
    }

    fun hasV1(header: String): Boolean =
        header.split(',').map { it.trim() }.contains(PROTOCOL)

    fun filterCapabilities(requested: List<String>): List<String> =
        requested.map { it.trim() }.filter { it in CAPABILITIES }.distinct()

    fun wsUrl(origin: String): String {
        val base = origin.trim().trimEnd('/')
            .replace(Regex("^http://"), "ws://")
            .replace(Regex("^https://"), "wss://")
        return "$base/companion/device/ws"
    }

    fun registerJson(
        deviceId: String,
        profileId: String,
        credential: String,
        capabilities: List<String> = CAPABILITIES,
        deviceName: String = "",
        model: String = "",
        manufacturer: String = "",
        osVersion: String = "",
        protectedPackages: Collection<String> = emptyList(),
        wakeTopic: String = "",
    ): String {
        val caps = filterCapabilities(capabilities).joinToString(",") { "\"$it\"" }
        val protected = protectedPackages.map { it.trim().lowercase() }.filter { it.isNotBlank() }
            .distinct().joinToString(",") { q(it) }
        return buildString {
            append("""{"protocol_version":$PROTOCOL_VERSION,"device_id":${q(deviceId)},"profile":${q(profileId)},"credential":${q(credential)},"capabilities":[$caps]""")
            if (deviceName.isNotBlank()) append(""","device_name":${q(deviceName)}""")
            if (model.isNotBlank()) append(""","model":${q(model)}""")
            if (manufacturer.isNotBlank()) append(""","manufacturer":${q(manufacturer)}""")
            if (osVersion.isNotBlank()) append(""","os_version":${q(osVersion)}""")
            if (protected.isNotEmpty()) append(""","protected_packages":[$protected]""")
            if (wakeTopic.isNotBlank()) append(""","wake_topic":${q(wakeTopic)}""")
            append("}")
        }
    }

    fun reject(
        arm: DeviceArm,
        a11yBound: Boolean,
        action: String,
        foregroundApp: String = "",
        ref: String? = null,
        lastRefs: Set<String> = emptySet(),
        targetPackage: String? = null,
        extraProtected: Set<String> = emptySet(),
        privateEntryActive: Boolean = false,
        secureEntryAction: String? = null,
        keepAwakeReadOrStop: Boolean = false,
    ): String? {
        if (action !in CAPABILITIES) return "capability_denied"
        if (action == "device.disarm" || action == "device.accessibility.disable" || action == "device.agent_screen.stop") return null
        val secureMetadata = action == "device.secure_entry" && secureEntryAction in setOf("status", "cancel")
        if (privateEntryActive && !secureMetadata && action != "device.status" && action != "device.agent_screen.status" && !keepAwakeReadOrStop) return "privacy_active"
        if (secureMetadata) return null
        // Arming never depends on accessibility: an L0-only session is legitimate. Per-action
        // capability checks below still refuse the L1 lane with `a11y_unavailable`.
        if (action == "device.arm" || action == "device.display.keep_awake") return null
        val l0 = action in L0_NO_A11Y
        if (l0) {
            // L0 actions don't need a11y and don't check the foreground app — they're
            // scoped to a stream/package handle, not to whatever UI is on screen.
            // Passive ones are even allowed while disarmed; destructive ones still need ARM.
            if (!l0Passive(action) && arm == DeviceArm.DISARMED) return "disarmed"
            if (!ref.isNullOrBlank() && action in REF_ACTIONS && ref !in lastRefs) return "stale_ref"
            return null
        }
        if (arm == DeviceArm.DISARMED) return "disarmed"
        if (!a11yBound) return "a11y_unavailable"
        val pkg = targetPackage?.takeIf { it.isNotBlank() } ?: foregroundApp
        if (isProtected(pkg, extraProtected)) return "protected_package"
        if (!ref.isNullOrBlank() && action in REF_ACTIONS && ref !in lastRefs) return "stale_ref"
        return null
    }

    private fun l0Passive(action: String): Boolean = action in L0_PASSIVE

    fun fail(commandId: String, code: String, message: String = code): DeviceResult =
        DeviceResult(commandId = commandId, ok = false, errorCode = code, errorMessage = message)

    fun ok(commandId: String, resultJson: String = "{}"): DeviceResult =
        DeviceResult(commandId = commandId, ok = true, resultJson = resultJson)

    /** Android grants belong to the exact package/class, not a service-name suffix.
     * A preview application ID may differ from its unchanged Kotlin class namespace. */
    fun componentEnabled(enabledList: String?, packageName: String, className: String): Boolean {
        if (packageName.isBlank() || className.isBlank()) return false
        val expectedClass = if (className.startsWith('.')) packageName + className else className
        return enabledList.orEmpty().split(':').any { entry ->
            val component = entry.trim()
            val separator = component.indexOf('/')
            if (separator <= 0 || component.indexOf('/', separator + 1) >= 0) return@any false
            val owner = component.substring(0, separator)
            val name = component.substring(separator + 1)
            val qualified = if (name.startsWith('.')) owner + name else name
            owner == packageName && qualified == expectedClass
        }
    }

    private val REF_ACTIONS = setOf("device.click", "device.type", "device.swipe", "device.scroll", "device.secure_entry")

    private fun q(value: String): String = buildString {
        append('"')
        for (ch in value) {
            when (ch) {
                '\\' -> append("\\\\")
                '"' -> append("\\\"")
                else -> append(ch)
            }
        }
        append('"')
    }
}
