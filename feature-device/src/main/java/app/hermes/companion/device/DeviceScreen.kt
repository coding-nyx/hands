package app.hermes.companion.device

import app.hermes.companion.design.*

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.ui.text.font.FontWeight
import app.hermes.companion.design.LiveDot
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.sp
import app.hermes.companion.design.CompanionColor
import app.hermes.companion.design.CompanionSpace
import app.hermes.companion.design.CompanionType
import app.hermes.companion.design.HairlineField
import app.hermes.companion.design.rememberDismissKeyboard
import app.hermes.companion.model.DeviceArm
import app.hermes.companion.model.PairingPhase

@OptIn(ExperimentalLayoutApi::class, androidx.compose.material3.ExperimentalMaterial3Api::class)
@Composable
fun DeviceScreen(
    phase: PairingPhase,
    code: String,
    deviceId: String?,
    deviceLabel: String = "",
    deviceProfileId: String?,
    error: String?,
    laneOpen: Boolean = false,
    /** The agent shown in the app header; the phone's own profile row appears only when it differs. */
    chatAgentId: String? = null,
    a11yBound: Boolean = false,
    a11yListed: Boolean? = null,
    a11yOffRequested: Boolean = false,
    overlayGranted: Boolean = false,
    notifyGranted: Boolean = false,
    foregroundApp: String = "",
    lastAudit: String = "",
    arm: DeviceArm = DeviceArm.DISARMED,
    armPending: Boolean = false,
    automaticA11y: Boolean = false,
    awakeOnVoice: Boolean = false,
    lockedAccess: Boolean = false,
    biometricLock: Boolean = false,
    protectedCustom: List<String> = emptyList(),
    protectedDefaults: Int = 0,
    protectedError: String? = null,
    streamMuteDefaults: Int = 0,
    nlsBound: Boolean = false,
    notifStreamEnabled: Boolean = false,
    notifStreamOrigin: String? = null,
    notifStreamProfile: String? = null,
    notifStreamApps: Set<String> = emptySet(),
    notifStreamContent: String = "metadata",
    notifStreamCalls: Boolean = true,
    notifStreamDelivery: String = "Off",
    notifStreamRetentionMinutes: Int = 15,
    pairedHosts: List<String> = emptyList(),
    profilesForStream: List<String> = emptyList(),
    onPair: () -> Unit,
    onRepair: () -> Unit = onPair,
    onApprove: () -> Unit = {},
    onCancel: () -> Unit,
    onRevoke: () -> Unit,
    onArm: () -> Unit = {},
    onDisarm: () -> Unit = {},
    onEnableA11y: () -> Unit = {},
    onDisableA11y: () -> Unit = {},
    onEnableOverlay: () -> Unit = {},
    onEnableNotify: () -> Unit = {},
    onEnableNls: () -> Unit = {},
    onToggleAwakeOnVoice: () -> Unit = {},
    onToggleLockedAccess: () -> Unit = {},
    onToggleBiometricLock: () -> Unit = {},
    onToggleNotifStream: () -> Unit = {},
    onSetStreamApp: (String, Boolean) -> Unit = { _, _ -> },
    onSetStreamContent: (String) -> Unit = {},
    onToggleStreamCalls: () -> Unit = {},
    onSetStreamRetention: (Int) -> Unit = {},
    onPickStreamOrigin: (String) -> Unit = {},
    onPickStreamProfile: (String) -> Unit = {},
    onAddProtected: (String) -> Unit = {},
    onRemoveProtected: (String) -> Unit = {},
    onRenameDevice: (String) -> Unit = {},
    modifier: Modifier = Modifier,
    relayHealth: app.hermes.companion.model.CompanionHealth? = null,
    connectionModeBusy: Boolean = false,
    connectionModeError: String? = null,
    onConnectionMode: (String) -> Unit = {},
    relayHealthChecking: Boolean = false,
    smsReadGranted: Boolean = false,
    smsPermissionCanRequest: Boolean = true,
    smsPermissionMessage: String = "Allow SMS reading only if you want an agent in control to read your message history. This does not allow sending SMS.",
    onRequestSmsPermission: () -> Unit = {},
    onOpenSmsSettings: () -> Unit = {},
    privateEntryActive: Boolean = false,
    onOpenPrivateEntry: () -> Unit = {},
    externalHands: Boolean = false,
    externalHandsReachable: Boolean = false,
    externalHandsArmed: Boolean = false,
    externalHandsBackend: String = "",
    externalHandsTarget: String = "",
    externalHandsA11y: Boolean = false,
    externalHandsPrivacy: Boolean = false,
    externalHandsError: String? = null,
    /** Hands can't be read right now, so whether control is on is unknown (not the same as off). Implied when Hands is unreachable. */
    externalHandsControlUnknown: Boolean = false,
    /** What control was the last time Hands answered: true on, false off, null never seen. */
    externalHandsLastKnownOn: Boolean? = null,
    externalHandsLastSeenMinutes: Long? = null,
    onConnectHands: () -> Unit = {},
    onDisconnectHands: () -> Unit = {},
    onOpenHands: () -> Unit = {},
    handsInstalled: Boolean = true,
    onCheckHandsInstalled: () -> Unit = {},
    transcriptStreamEnabled: Boolean = false,
    transcriptStreamOrigin: String? = null,
    transcriptStreamProfile: String? = null,
    transcriptStreamDelivery: String = "Off",
    transcriptStreamDetail: String = "off",
    transcriptStreamIncludeCalls: Boolean = true,
    transcriptStreamRetentionHours: Int = 24,
    transcriptStreamPaused: Boolean = false,
    profilesForTranscriptStream: List<String> = profilesForStream,
    onToggleTranscriptStream: () -> Unit = {},
    onPickTranscriptOrigin: (String) -> Unit = {},
    onPickTranscriptProfile: (String) -> Unit = {},
    onOpenHandsRecorder: () -> Unit = onOpenHands,
    transcriptForwardingAvailable: Boolean = true,
 ) {
    var detail by rememberSaveable(deviceId, deviceProfileId) { mutableStateOf<String?>(null) }
    var confirmRevoke by rememberSaveable { mutableStateOf(false) }
    var confirmStream by rememberSaveable { mutableStateOf(false) }
    var confirmTranscriptStream by rememberSaveable { mutableStateOf(false) }
    var labelDraft by rememberSaveable(deviceId, deviceLabel) { mutableStateOf(deviceLabel) }
    val dismissKeyboard = rememberDismissKeyboard()
    val routeReady = externalHands && !notifStreamOrigin.isNullOrBlank() && !notifStreamProfile.isNullOrBlank()
    val transcriptRouteReady = externalHands && !transcriptStreamOrigin.isNullOrBlank() && !transcriptStreamProfile.isNullOrBlank()
    val needsHandsApp = !externalHands && !handsInstalled
    val handsUnknown = externalHandsControlUnknown || !externalHandsReachable
    Column(modifier.fillMaxSize().background(CompanionColor.Void).testTag("device.surface")
        .verticalScroll(rememberScrollState()).padding(horizontal = CompanionSpace.Page, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(20.dp)) {
        if (phase == PairingPhase.PAIRED) {
            GroupedSection("This phone") {
                PreferenceRow("Device name", value = deviceLabel.ifBlank { "Phone" },
                    onClick = { detail = "This phone" }, modifier = Modifier.testTag("device.identity"))
                // The header covers the agent in a chat; the phone's own profile is shown only when it is a different one.
                if (!deviceProfileId.isNullOrBlank() && deviceProfileId != chatAgentId)
                    PreferenceRow("Hermes profile", value = deviceProfileId, modifier = Modifier.testTag("device.profile"))
            }
        }
        // The header shows the chat connection, not this phone's device lane: say so when it drops.
        if (phase == PairingPhase.PAIRED && !laneOpen) {
            Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("device.lane"), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Phone control is reconnecting", style = CompanionType.Body, modifier = Modifier.weight(1f)
                    .semantics { liveRegion = androidx.compose.ui.semantics.LiveRegionMode.Polite })
                Action("Pair again", "device.lane.repair", onRepair)
            }
        }
        if (externalHandsArmed) {
            val bannerShape = LocalCompanionTokens.current.shapes.shape(LocalCompanionTokens.current.shapes.large)
            Row(
                Modifier.fillMaxWidth()
                    .background(CompanionColor.SignalDim, bannerShape)
                    .border(CompanionSpace.Hairline, CompanionColor.Signal, bannerShape)
                    .padding(horizontal = CompanionSpace.Lg, vertical = CompanionSpace.Md)
                    .testTag("device.control.active"),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(CompanionSpace.Md),
            ) {
                MaterialSymbol("pan_tool", color = CompanionColor.Signal)
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text("An agent can control this phone", style = CompanionType.RowTitle, color = CompanionColor.Signal)
                    Text("Hands is active. Turn off control anytime.", style = CompanionType.Caption, color = CompanionColor.TextDim)
                }
            }
        }
        GroupedSection("Phone control", padded = true) {
            Text("Hands", style = CompanionType.RowTitle, modifier = Modifier.testTag("device.hands.owner"))
            Text("Hands is a separate app that lets Hermes tap, type and read the screen on this phone, only while you allow it.",
                style = CompanionType.Body)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                MaterialSymbol(when {
                    externalHandsArmed -> "warning"
                    externalHands && handsUnknown -> "help"
                    externalHands && externalHandsReachable && !externalHandsPrivacy -> "check_circle"
                    else -> "help"
                }, color = when {
                    externalHandsArmed -> CompanionColor.Signal
                    externalHands && externalHandsReachable && !externalHandsPrivacy -> CompanionColor.Success
                    else -> CompanionColor.Text
                })
                Text(when {
                needsHandsApp -> "Hands isn't installed on this phone"
                !externalHands -> "Connect Hands to let Hermes use this phone"
                externalHandsPrivacy -> "Paused while you enter something private"
                // The cause and what to do sit in the strip below (from the link), so this says only what is known.
                handsUnknown -> "Control status unknown"
                externalHandsArmed -> "Control is on in Hands"
                else -> "Connected · control is off"
            }, style = CompanionType.RowTitle, color = if (externalHandsArmed) CompanionColor.Signal else CompanionColor.Text,
                modifier = Modifier.weight(1f).testTag("device.hands.status").semantics {
                    stateDescription = when {
                        externalHands && handsUnknown -> "Control status unknown"
                        externalHandsArmed -> "Control on"
                        else -> "Control off"
                    }
                })
            }
            if (externalHands && handsUnknown && !externalHandsPrivacy) {
                Text(lastSeenText(externalHandsLastKnownOn, externalHandsLastSeenMinutes), style = CompanionType.Caption,
                    modifier = Modifier.testTag("device.hands.lastseen"))
            }
            if (externalHands) handsMethodLabel(externalHandsBackend, externalHandsTarget)?.let { Text(it, style = CompanionType.Caption) }
            if (needsHandsApp) {
                Text("To get Hands, ask whoever set up your Hermes for the Hands app and install it on this phone. Then come back here and tap “I've installed Hands” to connect it.",
                    style = CompanionType.Caption, modifier = Modifier.testTag("device.hands.get"))
            }
            externalHandsError?.let { StatusStrip(it, tone = CompanionColor.Warn) }
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (needsHandsApp) {
                    Action("I've installed Hands", "device.hands.check", onCheckHandsInstalled, ActionKind.PRIMARY)
                } else {
                    if (!externalHands) Action("Connect Hands", "device.hands.connect", onConnectHands, ActionKind.PRIMARY)
                    Action("Open Hands", "device.hands.launch", onOpenHands)
                }
                if (externalHandsArmed) Action("Turn off control", "device.hands.disarm", onDisarm, ActionKind.DANGER)
                if (externalHands) Action("Disconnect", "device.hands.disconnect", onDisconnectHands, ActionKind.DANGER)
            }
        }
        when (phase) {
            PairingPhase.IDLE -> GroupedSection("Connect to Hermes", padded = true) {
                Text("Not paired yet", style = CompanionType.RowTitle, modifier = Modifier.testTag("device.status"))
                Text("Pair this phone with your Hermes so it can send phone requests to Hands.", style = CompanionType.Body)
                Action("Pair this phone", "device.pair", onPair, ActionKind.PRIMARY)
            }
            PairingPhase.WAITING -> GroupedSection("Pairing", padded = true) {
                Text(code, style = CompanionType.Mono, modifier = Modifier.testTag("device.pair.code"))
                Text("Check that this code matches the one on your Hermes, then approve.", style = CompanionType.Body)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Action("Approve", "device.pair.approve", onApprove, ActionKind.PRIMARY)
                    Action("Cancel", "device.pair.cancel", onCancel)
                }
            }
            PairingPhase.PAIRED -> {
                GroupedSection("Notification forwarding") {
                    PreferenceToggle("Forward from Hands", notifStreamEnabled,
                        { if (notifStreamEnabled) onToggleNotifStream() else confirmStream = true },
                        enabled = notifStreamEnabled || routeReady,
                        summary = "Only the notifications you approved for Hermes Deck in Hands are sent.",
                        modifier = Modifier.testTag("device.stream"))
                    PreferenceRow("Send to", "${notifStreamOrigin ?: "Choose a Hermes host"}\n${notifStreamProfile ?: "Choose a profile"}",
                        value = "Change", onClick = { detail = "Notification destination" }, modifier = Modifier.testTag("device.stream.route"))
                    PreferenceRow("Delivery", notifStreamDelivery, modifier = Modifier.testTag("device.stream.delivery"))
                    PreferenceRow("Approved in Hands", "${when (notifStreamApps.size) { 0 -> "No apps yet"; 1 -> "1 app"; else -> "${notifStreamApps.size} apps" }} · ${notifStreamContent.replace('_', ' ')} · kept $notifStreamRetentionMinutes minutes",
                        value = "Hands", onClick = onOpenHands, modifier = Modifier.testTag("device.stream.open"))
                    Text("Forwarded notifications wait in an inbox. They never wake an agent or add messages to a chat.", style = CompanionType.Caption)
                }
                if (transcriptForwardingAvailable) GroupedSection("On-device transcripts") {
                    PreferenceToggle("Forward transcripts from Hands", transcriptStreamEnabled,
                        { if (transcriptStreamEnabled) onToggleTranscriptStream() else confirmTranscriptStream = true },
                        enabled = transcriptStreamEnabled || transcriptRouteReady,
                        summary = "Only completed transcripts you approved for Hermes Deck in Hands are forwarded.",
                        modifier = Modifier.testTag("device.transcripts"))
                    PreferenceRow("Send transcripts to", "${transcriptStreamOrigin ?: "Choose a Hermes host"}\n${transcriptStreamProfile ?: "Choose a profile"}",
                        value = "Change", onClick = { detail = "Transcript destination" }, modifier = Modifier.testTag("device.transcripts.route"))
                    PreferenceRow("Transcript delivery", transcriptStreamDelivery, modifier = Modifier.testTag("device.transcripts.delivery"))
                    val scopeSummary = if (transcriptStreamDetail == "off") {
                        "Transcript sharing is off in Hands"
                    } else {
                        buildString {
                            append(transcriptStreamDetail.replace('_', ' '))
                            if (transcriptStreamIncludeCalls) append(" · includes calls")
                            append(" · ${transcriptStreamRetentionHours}h window")
                            if (transcriptStreamPaused) append(" · paused")
                        }
                    }
                    PreferenceRow("Transcripts viewer", scopeSummary,
                        value = "Open in Hands", onClick = onOpenHandsRecorder, modifier = Modifier.testTag("device.transcripts.open"))
                    Text("Transcripts are recorded and read only in Hands. Forwarded copies wait passively in Hermes and never wake an agent.", style = CompanionType.Caption)
                }
                GroupedSection("Deck preferences") {
                    PreferenceToggle("Keep awake during voice", awakeOnVoice, onToggleAwakeOnVoice,
                        summary = "Only during Hermes Deck voice conversations", modifier = Modifier.testTag("device.awake.voice"))
                    PreferenceToggle("Biometric app lock", biometricLock, onToggleBiometricLock,
                        summary = "Unlock with your fingerprint or face before opening Hermes Deck", modifier = Modifier.testTag("device.biometric.lock"))
                }
            }
        }
        error?.takeIf { it.isNotBlank() }?.let { StatusStrip(it, modifier = Modifier.testTag("device.error")) }
    }
    if (detail != null && phase == PairingPhase.PAIRED) app.hermes.companion.design.CompanionSheet(
        onDismissRequest = { detail = null }, sheetState = androidx.compose.material3.rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState())
            .padding(horizontal = CompanionSpace.Page).padding(bottom = CompanionSpace.Xl), verticalArrangement = Arrangement.spacedBy(CompanionSpace.Tight)) {
            SheetHeading(checkNotNull(detail), { detail = null }, closeModifier = Modifier.testTag("device.details.close"))
            if (detail == "This phone") {
                GroupedSection("Identity", padded = true) {
                    HairlineField(labelDraft, { labelDraft = it }, placeholder = "Device name", keyboardType = KeyboardType.Text,
                        onDone = { onRenameDevice(labelDraft); dismissKeyboard() }, modifier = Modifier.testTag("device.label"))
                    ActionButton("Save name", { onRenameDevice(labelDraft); dismissKeyboard() }, Modifier.testTag("device.label.save"))
                    deviceId?.let { Text(it, style = CompanionType.Caption, modifier = Modifier.testTag("device.id")) }
                }
                GroupedSection("Pairing", padded = true) {
                    Text(if (laneOpen) "Connected to Hermes" else "Reconnecting to Hermes…", style = CompanionType.Body)
                    if (!laneOpen) Action("Pair again", "device.repair", onRepair)
                    Action("Remove pairing", "device.revoke", { confirmRevoke = true }, ActionKind.DANGER)
                }
            } else if (detail == "Transcript destination") {
                Text("Only this Hermes host and profile receive the transcripts you approved in Hands. Changing where they go pauses forwarding.", style = CompanionType.Body)
                GroupedSection("Hermes host") {
                    pairedHosts.forEach { host -> PreferenceRow(host, selected = host == transcriptStreamOrigin,
                        value = if (host == transcriptStreamOrigin) "Selected" else null, onClick = { onPickTranscriptOrigin(host) },
                        modifier = Modifier.testTag("device.transcripts.origin")) }
                }
                GroupedSection("Profile") {
                    profilesForTranscriptStream.forEach { profile -> PreferenceRow(profile, selected = profile == transcriptStreamProfile,
                        value = if (profile == transcriptStreamProfile) "Selected" else null, onClick = { onPickTranscriptProfile(profile) },
                        modifier = Modifier.testTag("device.transcripts.profile")) }
                }
            } else {
                Text("Only this Hermes host and profile receive the notifications you approved in Hands. Changing where they go pauses forwarding.", style = CompanionType.Body)
                GroupedSection("Hermes host") {
                    pairedHosts.forEach { host -> PreferenceRow(host, selected = host == notifStreamOrigin,
                        value = if (host == notifStreamOrigin) "Selected" else null, onClick = { onPickStreamOrigin(host) },
                        modifier = Modifier.testTag("device.stream.origin")) }
                }
                GroupedSection("Profile") {
                    profilesForStream.forEach { profile -> PreferenceRow(profile, selected = profile == notifStreamProfile,
                        value = if (profile == notifStreamProfile) "Selected" else null, onClick = { onPickStreamProfile(profile) },
                        modifier = Modifier.testTag("device.stream.profile")) }
                }
            }
        }
    }
    if (confirmStream) androidx.compose.material3.AlertDialog(onDismissRequest = { confirmStream = false },
        containerColor = CompanionColor.VoidElevated, titleContentColor = CompanionColor.Text, textContentColor = CompanionColor.TextDim,
        title = { Text("Forward notifications from Hands?") },
        text = { Text("Host: ${notifStreamOrigin.orEmpty()}\nProfile: ${notifStreamProfile.orEmpty()}\nOnly notifications you approved for Hermes Deck in Hands are sent. This does not turn on phone control.") },
        confirmButton = { ActionButton("Start forwarding", { confirmStream = false; onToggleNotifStream() },
            Modifier.testTag("device.stream.confirm"), ActionKind.PRIMARY, enabled = routeReady) },
        dismissButton = { ActionButton("Cancel", { confirmStream = false }, kind = ActionKind.TERTIARY) })
    if (confirmTranscriptStream) androidx.compose.material3.AlertDialog(onDismissRequest = { confirmTranscriptStream = false },
        containerColor = CompanionColor.VoidElevated, titleContentColor = CompanionColor.Text, textContentColor = CompanionColor.TextDim,
        title = { Text("Forward transcripts from Hands?") },
        text = { Text("Host: ${transcriptStreamOrigin.orEmpty()}\nProfile: ${transcriptStreamProfile.orEmpty()}\nOnly transcripts you approved for Hermes Deck in Hands are forwarded. Transcript viewing stays in Hands.") },
        confirmButton = { ActionButton("Start forwarding", { confirmTranscriptStream = false; onToggleTranscriptStream() },
            Modifier.testTag("device.transcripts.confirm"), ActionKind.PRIMARY, enabled = transcriptRouteReady) },
        dismissButton = { ActionButton("Cancel", { confirmTranscriptStream = false }, kind = ActionKind.TERTIARY) })
    if (confirmRevoke) androidx.compose.material3.AlertDialog(onDismissRequest = { confirmRevoke = false },
        containerColor = CompanionColor.VoidElevated, titleContentColor = CompanionColor.Text, textContentColor = CompanionColor.TextDim,
        title = { Text("Remove this phone's pairing?") },
        text = { Text("Hermes won't be able to reach Hands on this phone until you pair again.") },
        confirmButton = { ActionButton("Remove pairing", { confirmRevoke = false; detail = null; onRevoke() }, Modifier.testTag("device.revoke.confirm"), ActionKind.DANGER_CONFIRM) },
        dismissButton = { ActionButton("Cancel", { confirmRevoke = false }, kind = ActionKind.TERTIARY) })
}

@Composable
private fun Action(label: String, tag: String, onClick: () -> Unit, kind: ActionKind = ActionKind.SECONDARY) {
    ActionButton(label, onClick, modifier = Modifier.testTag(tag), kind = kind)
}

internal data class NotificationStreamStatus(val label: String, val hint: String)

/** Enabled is not equivalent to working: the Android listener must also be available. */
internal fun notificationStreamStatus(enabled: Boolean, accessGranted: Boolean): NotificationStreamStatus = when {
    !enabled -> NotificationStreamStatus("Off", "Notifications are not being shared.")
    !accessGranted -> NotificationStreamStatus("Needs access", "Allow Android notification access to start sharing.")
    else -> NotificationStreamStatus("Enabled", "Allowed notifications are routed to the destination below.")
}

@Composable
private fun PermissionAccessRow(label: String, purpose: String, granted: Boolean, onClick: () -> Unit, tag: String) {
    val status = if (granted) "Allowed" else "Not allowed"
    PreferenceRow(label, purpose, value = status, selected = granted, onClick = onClick,
        modifier = Modifier.testTag(tag).semantics { stateDescription = status })
}

/** "Uses Accessibility · Works on a background screen", or null when Hands has not said. Unknown methods stay unnamed. */
internal fun handsMethodLabel(backend: String, target: String): String? {
    val method = when (backend.lowercase()) {
        "hybrid", "auto", "automatic" -> "Automatic control"
        "accessibility", "a11y" -> "Uses Accessibility"
        "shizuku" -> "Uses Shizuku"
        "root" -> "Uses root access"
        else -> null
    }
    val screen = when (target.lowercase()) {
        "", "auto" -> null
        "virtual", "virtual_display", "background" -> "Works on a background screen"
        "main", "display", "foreground" -> "Works on your screen"
        else -> null
    }
    return listOfNotNull(method, screen).joinToString(" · ").ifBlank { null }
}

/** "Last seen with control on, 5 min ago." Says so plainly when Hands has never answered. */
internal fun lastSeenText(controlOn: Boolean?, minutes: Long?): String {
    if (controlOn == null || minutes == null) return "Hands hasn't answered yet."
    val ago = when {
        minutes < 1 -> "less than a minute ago"
        minutes < 60 -> "$minutes min ago"
        minutes < 48 * 60 -> "${minutes / 60} h ago"
        else -> "${minutes / (24 * 60)} days ago"
    }
    return "Last seen with control ${if (controlOn) "on" else "off"}, $ago."
}
