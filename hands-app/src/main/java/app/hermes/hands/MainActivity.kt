package app.hermes.hands

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import app.hermes.companion.design.ActionButton
import app.hermes.companion.design.ActionKind
import app.hermes.companion.design.CompanionColor
import app.hermes.companion.design.CompanionSpace
import app.hermes.companion.design.CompanionType
import app.hermes.companion.design.GroupSurface
import app.hermes.companion.design.GroupedSection
import app.hermes.companion.design.IdentityAvatar
import app.hermes.companion.design.LocalCompanionTokens
import app.hermes.companion.design.LocalGroupRowInset
import app.hermes.companion.design.MaterialSymbol
import app.hermes.companion.design.PageToolbar
import app.hermes.companion.design.PreferenceRow
import app.hermes.companion.design.PreferenceToggle
import app.hermes.companion.design.SegmentedControl
import app.hermes.companion.design.SheetHeading
import app.hermes.companion.design.StatusChip
import app.hermes.companion.design.StatusTone
import app.hermes.companion.design.TopScrollEdge
import app.hermes.companion.device.DevicePrivacy
import app.hermes.hands.engine.ShizukuStatus
import app.hermes.hands.ui.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val SECURE_SETTINGS_GRANT_COMMAND =
    "adb shell pm grant app.hermes.hands android.permission.WRITE_SECURE_SETTINGS"

fun buildAgentPairingInstruction(code: String, endpoints: List<String>, fingerprint: String): String {
    val endpoint = endpoints.firstOrNull() ?: "https://<PHONE_IP>:8766"
    return """
Connect to my phone via Hands:
- Endpoint: $endpoint
- TLS Fingerprint (SHA-256): $fingerprint
- Pairing Code: $code

Please initiate pairing with your client_name using the pairing endpoint (POST /v1/pair) or your Hands pairing tool. I will approve your authentication on my phone.
""".trimIndent()
}

class MainActivity : ComponentActivity() {
    private val runtime get() = (application as HandsApplication).runtime
    @Volatile private var manualApprovalId: String? = null
    @Volatile private var manualClientId: String? = null
    private val preparingToken = java.util.concurrent.atomic.AtomicBoolean(false)
    private lateinit var permissions: HandsPermissionController
    private val requestedTab = MutableStateFlow(0)
    private val notification = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) startHost() else runtime.message("Allow Hands notifications so the Stop control stays available.")
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        permissions = HandsPermissionController(this, runtime)
        requestedTab.value = when (intent.getStringExtra("hands_page")) {
            "access" -> 2
            "alerts" -> 3
            else -> 0
        }
        enableEdgeToEdge()
        setContent {
            val state by runtime.state.collectAsStateWithLifecycle()
            val engine by runtime.shizuku.status.collectAsStateWithLifecycle()
            val remote by runtime.remoteAccess.collectAsStateWithLifecycle()
            val pairing by runtime.remotePairing.state.collectAsStateWithLifecycle()
            val authorization by runtime.localAuthorization.collectAsStateWithLifecycle()
            val grants by permissions.state.collectAsStateWithLifecycle()
            val notificationSharing by runtime.notifications.state.collectAsStateWithLifecycle()
            val privacyActive by DevicePrivacy.activeFlow.collectAsStateWithLifecycle()
            val webhookDestinations by runtime.webhookDestinations.collectAsStateWithLifecycle()
            val installHistory by runtime.installHistory.state.collectAsStateWithLifecycle()
            val destination by requestedTab.collectAsStateWithLifecycle()
            var token by remember { mutableStateOf<Pair<String, String>?>(null) }
            LaunchedEffect(authorization) {
                if (token != null && token?.first != authorization) { finishManualToken(false); token = null }
            }
            val clientVersion by runtime.tokens.revision.collectAsStateWithLifecycle()
            val clients = remember(clientVersion) { runtime.tokens.clients() }

            HandsTheme {
                HandsScreen(
                    state = state,
                    engine = engine,
                    clients = clients,
                    onStart = {
                        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED)
                            notification.launch(Manifest.permission.POST_NOTIFICATIONS) else startHost()
                    },
                    onStopService = { startService(Intent(this, HandsHostService::class.java).setAction(HandsHostService.STOP)) },
                    onUnattendedRearm = runtime::setAllowUnattendedRearm,
                    onAlwaysOn = { enabled ->
                        runtime.setAlwaysOn(enabled)
                        if (enabled) {
                            if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
                                notification.launch(Manifest.permission.POST_NOTIFICATIONS)
                            } else {
                                startHost()
                            }
                            if (!HandsAlwaysOn.isBatteryUnrestricted(this)) {
                                runtime.message("Always-on is enabled. Allow unrestricted battery so Android does not sleep Hands.")
                            }
                        }
                    },
                    onBatteryOptimization = { permissions.request("battery_unrestricted") },
                    onAllow = {
                        act {
                            if (!Settings.canDrawOverlays(this)) {
                                overlaySettings()
                                runtime.message("Allow Display over other apps, then return to Hands.")
                            } else runtime.approve()
                        }
                    },
                    onDisarm = runtime::disarm,
                    onBackend = { runtime.configure(backend = it) },
                    onTarget = { runtime.configure(target = it) },
                    onShizuku = {
                        act {
                            if (engine.permissionGranted) runtime.shizuku.requestPermission()
                            else permissions.external { runtime.shizuku.requestPermission() }
                        }
                    },
                    onOpenShizuku = {
                        act {
                            startActivity(
                                packageManager.getLaunchIntentForPackage("moe.shizuku.privileged.api")
                                    ?: Intent(Intent.ACTION_VIEW, Uri.parse("https://shizuku.rikka.app/download/"))
                            )
                        }
                    },
                    onAccessibility = { permissions.request("accessibility") },
                    onAccessibilityToggle = permissions::toggleAccessibility,
                    onOverlay = { permissions.request("overlay") },
                    onStartScreen = {
                        lifecycleScope.launch {
                            actSuspend {
                                check(state.serving) { "Start the service before opening the agent screen." }
                                withContext(Dispatchers.IO) { runtime.openPreview() }
                            }
                        }
                    },
                    onCreateToken = {
                        if (preparingToken.compareAndSet(false, true)) lifecycleScope.launch {
                            actSuspend {
                                try {
                                    val issued = withContext(Dispatchers.IO) {
                                        val id = runtime.beginLocalAuthorization().also { manualApprovalId = it }
                                        runtime.issueLocalClient("Local agent", id).also { manualClientId = it.first.id }
                                    }
                                    if (runtime.localAuthorization.value == manualApprovalId) token = checkNotNull(manualApprovalId) to issued.second
                                    else finishManualToken(false)
                                } catch (failure: Exception) {
                                    finishManualToken(false)
                                    throw failure
                                } finally { preparingToken.set(false) }
                            }
                        }
                    },
                    onRevoke = { runtime.disarm(); runtime.tokens.revokeAll() },
                    onProtect = { value -> act { runtime.protect(value) } },
                    onNotifications = { permissions.request("service_notifications") },
                    remote = remote,
                    onRemote = { enabled ->
                        lifecycleScope.launch {
                            actSuspend {
                                withContext(Dispatchers.IO) { if (enabled) runtime.enableRemote() else runtime.disableRemote() }
                            }
                        }
                    },
                    onPair = { lifecycleScope.launch { actSuspend { withContext(Dispatchers.IO) { runtime.openRemotePairing() } } } },
                    onCopyFingerprint = {
                        getSystemService(ClipboardManager::class.java)
                            .setPrimaryClip(ClipData.newPlainText("Fingerprint", remote.fingerprint))
                    },
                    onRevokeClient = runtime::revokeClient,
                    permissions = grants,
                    onPermission = permissions::request,
                    onRefreshPermissions = permissions::refresh,
                    onCopySecureGrant = {
                        getSystemService(ClipboardManager::class.java).setPrimaryClip(
                            ClipData.newPlainText("Hands secure settings setup", SECURE_SETTINGS_GRANT_COMMAND),
                        )
                    },
                    notificationSharing = notificationSharing,
                    onNotificationSharing = { startActivity(Intent(this, NotificationSettingsActivity::class.java)) },
                    onStopSharing = { runtime.notifications.close() },
                    privacyActive = privacyActive,
                    onPrivateEntry = runtime.secureEntry::open,
                    initialTab = destination,
                    webhooks = webhookDestinations,
                    onAllowWebhook = { destination -> act { runtime.allowWebhookDestination(destination) } },
                    onRemoveWebhook = { destination -> act { runtime.removeWebhookDestination(destination) } },
                    onStopStream = runtime::stopStream,
                    installHistory = installHistory,
                    onInstallPermission = { permissions.request("install_packages") },
                    onClearInstallHistory = { runtime.installHistory.clear() },
                    onOpenInstalledApp = { pkg ->
                        act {
                            val launch = packageManager.getLaunchIntentForPackage(pkg)
                                ?: throw IllegalStateException("App $pkg cannot be launched.")
                            startActivity(launch)
                        }
                    },
                    onUninstallApp = { pkg ->
                        act {
                            startActivity(Intent(Intent.ACTION_DELETE, Uri.parse("package:$pkg")))
                        }
                    },
                )

                if (pairing.open || pairing.pending != null) {
                    PairingDialog(
                        pairing = pairing,
                        remote = remote,
                        onApprove = runtime.remotePairing::approve,
                        onDeny = runtime.remotePairing::deny,
                        onClose = runtime::closePairingDialog,
                        onShare = ::sharePrompt,
                        onCopyPrompt = ::copyPrompt,
                    )
                }

                token?.let { (_, secret) ->
                    AlertDialog(
                        onDismissRequest = { finishManualToken(false); token = null },
                        shape = LocalCompanionTokens.current.shapes.shape(LocalCompanionTokens.current.shapes.large),
                        containerColor = CompanionColor.SurfaceElevated,
                        titleContentColor = CompanionColor.Text,
                        textContentColor = CompanionColor.TextDim,
                        title = { Text("Local token", style = CompanionType.TitleSmall) },
                        text = {
                            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                                Text(
                                    "Copy this token into the agent's private settings. Closing without copying removes it. Control still needs your approval on this phone.",
                                    style = CompanionType.Body,
                                )
                                InsetWell {
                                    SelectionContainer {
                                        Text(secret, style = CompanionType.Mono)
                                    }
                                }
                            }
                        },
                        confirmButton = {
                            ActionButton(
                                "Copy token",
                                onClick = {
                                    val clip = ClipData.newPlainText("Hands token", secret)
                                    clip.description.extras = android.os.PersistableBundle().apply { putBoolean("android.content.extra.IS_SENSITIVE", true) }
                                    getSystemService(ClipboardManager::class.java).setPrimaryClip(clip)
                                    finishManualToken(true)
                                    token = null
                                },
                                kind = ActionKind.PRIMARY,
                            )
                        },
                        dismissButton = {
                            ActionButton("Close", onClick = { finishManualToken(false); token = null }, kind = ActionKind.TERTIARY)
                        },
                        properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn),
                    )
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        if (::permissions.isInitialized) permissions.returned()
        runtime.shizuku.refresh()
        runtime.refresh()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        requestedTab.value = when (intent.getStringExtra("hands_page")) {
            "access" -> 2
            "alerts" -> 3
            else -> 0
        }
    }

    override fun onDestroy() {
        finishManualToken(false)
        if (::permissions.isInitialized) permissions.close()
        super.onDestroy()
    }

    private fun finishManualToken(copied: Boolean) {
        val clientId = manualClientId.also { manualClientId = null }
        val approvalId = manualApprovalId.also { manualApprovalId = null }
        if (!copied && clientId != null) runCatching { runtime.tokens.revoke(clientId) }
        if (approvalId != null) runtime.endLocalAuthorization(approvalId)
    }

    private fun startHost() {
        act { ContextCompat.startForegroundService(this, Intent(this, HandsHostService::class.java)) }
    }

    private fun overlaySettings() {
        permissions.request("overlay")
    }

    private fun sharePrompt(text: String) {
        val sendIntent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_SUBJECT, "Hands Agent Connection")
            putExtra(Intent.EXTRA_TEXT, text)
        }
        startActivity(Intent.createChooser(sendIntent, "Share Agent Connection Instructions"))
    }

    private fun copyPrompt(text: String) {
        val clip = ClipData.newPlainText("Hands Agent Instruction", text)
        getSystemService(ClipboardManager::class.java).setPrimaryClip(clip)
        runtime.message("Copied agent connection instructions to clipboard.")
    }

    private fun act(block: () -> Unit) {
        runCatching(block).onFailure { runtime.message(it.message ?: "Could not complete this operation.") }
    }

    private suspend fun actSuspend(block: suspend () -> Unit) {
        try {
            block()
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (t: Exception) {
            runtime.message(t.message ?: "Could not complete this operation.")
        }
    }
}


/** The one status word in the header. The safety state (live stream / agent in control) always wins. */
internal fun headerStatus(state: HandsState, privacyActive: Boolean): Pair<String, StatusTone> = when {
    state.streaming -> "Live video" to StatusTone.LIVE
    state.armed -> "Agent in control" to StatusTone.LIVE
    privacyActive -> "Private entry" to StatusTone.CAUTION
    state.serving -> "Ready" to StatusTone.READY
    else -> "Off" to StatusTone.IDLE
}

/** Runtime feedback worth showing; defaults that only repeat the status are dropped. */
internal fun sessionNotice(state: HandsState): String? =
    state.message.takeUnless { it.isBlank() || it in statusOnlyMessages }

private val statusOnlyMessages = setOf(HandsState().message, "Control is off.",
    "Ready for a controller while the service is running.",
    "Private entry active. Remote access is paused until you finish on this phone.")

/** Alerts row value, derived from state so it can never contradict the switch. */
internal fun sharingSummary(sharing: HandsNotificationState): String {
    if (!sharing.enabled) return "Off"
    if (sharing.paused) return "Paused"
    val apps = if ("*" in sharing.packages) "all apps" else sharing.packages.size.let { "$it ${if (it == 1) "app" else "apps"}" }
    val content = when (sharing.content) { "metadata" -> "app only"; "title" -> "titles"; else -> "titles and messages" }
    val waiting = if (sharing.queued > 0) " · ${sharing.queued} waiting" else ""
    return "On · $apps · $content$waiting"
}

private fun permissionSymbol(id: String): String = when (id) {
    "sms_read" -> "sms"
    "sms_send" -> "send"
    "contacts" -> "contacts"
    "call_log" -> "call_log"
    "calls" -> "smartphone"
    "calendar" -> "schedule"
    "location" -> "turn_right"
    "files" -> "folder"
    "install_packages" -> "smartphone"
    "notifications" -> "notifications"
    "usage" -> "bar_chart"
    "dnd" -> "do_not_disturb_on"
    "brightness" -> "brightness_auto"
    "overlay" -> "open_in_full"
    "accessibility" -> "pan_tool"
    "secure_settings" -> "shield"
    "service_notifications" -> "notifications"
    "battery_unrestricted" -> "power_settings_new"
    else -> "settings"
}

private fun shizukuValue(engine: ShizukuStatus): String = when {
    !engine.installed -> "Not installed"
    !engine.running -> "Not running"
    !engine.permissionGranted -> "Not allowed"
    engine.bound -> "Connected"
    else -> "Allowed"
}

private fun formatRelativeInstallTime(timestampMs: Long): String {
    if (timestampMs <= 0L) return ""
    val diffMs = (System.currentTimeMillis() - timestampMs).coerceAtLeast(0L)
    val mins = diffMs / 60_000L
    return when {
        mins < 1L -> "just now"
        mins < 60L -> "${mins}m ago"
        mins < 24L * 60L -> "${mins / 60L}h ago"
        else -> "${mins / (24L * 60L)}d ago"
    }
}

@Composable
private fun AccessibilitySwitch(enabled: Boolean, onChange: (Boolean) -> Unit) {
    Switch(checked = enabled, onCheckedChange = onChange,
        modifier = Modifier.testTag("hands.accessibility.toggle")
            .semantics { contentDescription = "Hands Accessibility" })
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun HandsScreen(
    state: HandsState,
    engine: ShizukuStatus,
    clients: List<ClientTokens.Client>,
    onStart: () -> Unit,
    onStopService: () -> Unit,
    onAllow: () -> Unit,
    onDisarm: () -> Unit,
    onBackend: (String) -> Unit,
    onTarget: (String) -> Unit,
    onShizuku: () -> Unit,
    onOpenShizuku: () -> Unit,
    onAccessibility: () -> Unit,
    onOverlay: () -> Unit,
    onStartScreen: () -> Unit,
    onCreateToken: () -> Unit,
    onRevoke: () -> Unit,
    onProtect: (Set<String>) -> Unit,
    onNotifications: () -> Unit = {},
    remote: RemoteAccessState = RemoteAccessState(),
    onRemote: (Boolean) -> Unit = {},
    onPair: () -> Unit = {},
    onCopyFingerprint: () -> Unit = {},
    onRevokeClient: (String) -> Unit = {},
    permissions: List<HandsPermission> = emptyList(),
    onPermission: (String) -> Unit = {},
    onRefreshPermissions: () -> Unit = {},
    onCopySecureGrant: () -> Unit = {},
    notificationSharing: HandsNotificationState = HandsNotificationState(),
    onNotificationSharing: () -> Unit = {},
    onStopSharing: () -> Unit = {},
    privacyActive: Boolean = false,
    onPrivateEntry: () -> Unit = {},
    initialTab: Int = 0,
    onAccessibilityToggle: (Boolean) -> Unit = { onAccessibility() },
    onAlwaysOn: (Boolean) -> Unit = {},
    onUnattendedRearm: (Boolean) -> Unit = {},
    onBatteryOptimization: () -> Unit = {},
    webhooks: List<WebhookDestination> = emptyList(),
    onAllowWebhook: (String) -> Unit = {},
    onRemoveWebhook: (String) -> Unit = {},
    onStopStream: () -> Unit = {},
    installHistory: List<InstallHistoryEntry> = emptyList(),
    onInstallPermission: () -> Unit = {},
    onClearInstallHistory: () -> Unit = {},
    onOpenInstalledApp: (String) -> Unit = {},
    onUninstallApp: (String) -> Unit = {},
) {
    @Suppress("UNUSED_VARIABLE")
    val ignoredAllow = onAllow
    var tab by remember(initialTab) { mutableIntStateOf(initialTab) }
    val scroll = remember(tab) { ScrollState(0) }
    val (statusText, statusTone) = headerStatus(state, privacyActive)
    val pageInset = CompanionSpace.pageInset(LocalConfiguration.current.screenWidthDp.dp)

    Column(
        Modifier
            .fillMaxSize()
            .background(CompanionColor.Void)
            .safeDrawingPadding()
            .testTag("hands.screen")
    ) {
        // At large text the chip moves under the title (Companion's context row) so it never squeezes "Hands".
        val chip: @Composable () -> Unit = { StatusChip(statusText, statusTone, Modifier.testTag("hands.status")) }
        if (androidx.compose.ui.platform.LocalDensity.current.fontScale >= 1.3f) PageToolbar("Hands", "", context = chip)
        else PageToolbar("Hands", "", actions = { chip() })
        // Opaque and outside the scroller: content scrolls under the tabs, never through them.
        Box(Modifier.fillMaxWidth().background(CompanionColor.Void).padding(horizontal = pageInset, vertical = CompanionSpace.Xs)) {
            SegmentedControl(
                options = listOf("Control", "Clients", "Access", "Alerts"),
                selected = tab,
                onSelect = { tab = it },
                role = Role.Tab,
                // Navigation never stacks: at large text it stays one row that scrolls sideways.
                stackAtLargeText = false,
            )
        }
        TopScrollEdge(scroll.value > 0, Modifier.padding(top = CompanionSpace.Xs))
        Column(
            Modifier
                .weight(1f)
                .clipToBounds()
                .testTag("hands.viewport")
                .verticalScroll(scroll)
                .padding(horizontal = pageInset)
                .padding(top = CompanionSpace.Md, bottom = CompanionSpace.Xxl),
            verticalArrangement = Arrangement.spacedBy(CompanionSpace.Xl),
        ) {
            when (tab) {
                0 -> ControlTab(state, engine, permissions, privacyActive, onStart, onStopService, onDisarm, onStopStream, onBackend,
                    onTarget, onShizuku, onOpenShizuku, onOverlay, onNotifications, onStartScreen, onProtect,
                    onPrivateEntry, onAccessibilityToggle, onAlwaysOn, onUnattendedRearm, onBatteryOptimization,
                    installHistory, onInstallPermission, onClearInstallHistory, onOpenInstalledApp, onUninstallApp)
                1 -> ClientsTab(state, clients, remote, onRemote, onPair, onCopyFingerprint, onCreateToken, onRevokeClient, onRevoke)
                2 -> AccessTab(permissions, onPermission, onRefreshPermissions, onCopySecureGrant, onAccessibilityToggle)
                else -> AlertsTab(state, notificationSharing, permissions, onNotificationSharing, onStopSharing, onPermission,
                    webhooks, onAllowWebhook, onRemoveWebhook)
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ControlTab(
    state: HandsState,
    engine: ShizukuStatus,
    permissions: List<HandsPermission>,
    privacyActive: Boolean,
    onStart: () -> Unit,
    onStopService: () -> Unit,
    onDisarm: () -> Unit,
    onStopStream: () -> Unit,
    onBackend: (String) -> Unit,
    onTarget: (String) -> Unit,
    onShizuku: () -> Unit,
    onOpenShizuku: () -> Unit,
    onOverlay: () -> Unit,
    onNotifications: () -> Unit,
    onStartScreen: () -> Unit,
    onProtect: (Set<String>) -> Unit,
    onPrivateEntry: () -> Unit,
    onAccessibilityToggle: (Boolean) -> Unit,
    onAlwaysOn: (Boolean) -> Unit,
    onUnattendedRearm: (Boolean) -> Unit,
    onBatteryOptimization: () -> Unit,
    installHistory: List<InstallHistoryEntry>,
    onInstallPermission: () -> Unit,
    onClearInstallHistory: () -> Unit,
    onOpenInstalledApp: (String) -> Unit,
    onUninstallApp: (String) -> Unit,
) {
    var protectDraft by remember(state.protectedPackages) { mutableStateOf(state.protectedPackages.joinToString("\n")) }
    var showAllInstalls by remember { mutableStateOf(false) }
    fun granted(id: String) = permissions.firstOrNull { it.id == id }?.granted == true

    GroupedSection("Session") {
        GroupBody {
            // The header chip already says Off / Ready; this line only adds who or why.
            if (state.armed) {
                Text(
                    "${state.client} is in control.",
                    style = CompanionType.BodyEmphasis,
                    modifier = Modifier.testTag("hands.controller"),
                )
            }
            if (state.streaming) {
                val streamShape = LocalCompanionTokens.current.shapes.shape(LocalCompanionTokens.current.shapes.medium)
                Row(
                    Modifier
                        .fillMaxWidth()
                        .background(CompanionColor.SignalDim, streamShape)
                        .border(CompanionSpace.Hairline, CompanionColor.Signal.copy(alpha = 0.45f), streamShape)
                        .padding(horizontal = CompanionSpace.Md, vertical = CompanionSpace.Sm)
                        .testTag("hands.stream.status"),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(CompanionSpace.Sm),
                ) {
                    MaterialSymbol("smartphone", color = CompanionColor.Signal, size = 20.dp)
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text("Live video streaming", style = CompanionType.RowTitle, color = CompanionColor.Signal)
                        state.streamSummary?.takeIf { it.isNotBlank() }?.let {
                            Text(it, style = CompanionType.Caption, color = CompanionColor.TextDim)
                        }
                    }
                }
            }
            if (privacyActive) {
                Text(
                    "Remote access is paused until you finish private entry.",
                    style = CompanionType.BodyEmphasis,
                    modifier = Modifier.testTag("hands.private"),
                )
            }
            sessionNotice(state)?.let { Text(it, style = CompanionType.Secondary, modifier = Modifier.testTag("hands.message")) }
            FlowRow(horizontalArrangement = Arrangement.spacedBy(CompanionSpace.Sm), verticalArrangement = Arrangement.spacedBy(CompanionSpace.Sm)) {
                if (privacyActive) ActionButton("Finish private entry", onPrivateEntry, kind = ActionKind.PRIMARY)
                if (!state.serving) ActionButton("Start service", onStart, Modifier.testTag("hands.start"), ActionKind.PRIMARY)
                if (state.streaming) ActionButton("Stop stream", onStopStream, Modifier.testTag("hands.stream.stop"), ActionKind.DANGER)
                if (state.armed) ActionButton("Stop control", onDisarm, Modifier.testTag("hands.disarm"), ActionKind.DANGER)
                if (state.serving) ActionButton("Stop service", onStopService, Modifier.testTag("hands.stop.service"), ActionKind.SECONDARY)
            }
        }
        HorizontalDivider(color = CompanionColor.Line)
        val showBatteryNotice = !state.batteryUnrestricted && (state.alwaysOn || state.serving)
        PreferenceToggle(
            "Always on",
            state.alwaysOn,
            { onAlwaysOn(!state.alwaysOn) },
            Modifier.testTag("hands.always_on.toggle"),
            summary = "Start automatically after a restart or update.",
        )
        PreferenceToggle(
            "Re-arm without asking",
            state.allowUnattendedRearm,
            { onUnattendedRearm(!state.allowUnattendedRearm) },
            Modifier.testTag("hands.unattended_rearm.toggle"),
            summary = "Let a paired agent turn phone control back on after a restart or when its time runs out.",
            showDivider = showBatteryNotice,
        )
        if (showBatteryNotice) {
            GroupBody {
                NoticeRow("Battery saver may stop Hands in the background.", "Allow", onBatteryOptimization,
                    Modifier.testTag("hands.always_on.battery"))
            }
        }
    }

    GroupedSection("Agent screen") {
        ChoiceRow("Automatic", state.target == "auto", { onTarget("auto") },
            detail = "A separate screen while locked, your screen while unlocked.")
        HorizontalDivider(color = CompanionColor.Line)
        ChoiceRow("Separate screen", state.target == "agent", { onTarget("agent") },
            detail = "Agents work on a hidden screen while you use your phone. Needs Shizuku and Android 14.")
        HorizontalDivider(color = CompanionColor.Line)
        ChoiceRow("This screen", state.target == "primary", { onTarget("primary") },
            detail = "Agents use the screen you see.")
        if (state.target in setOf("agent", "auto")) {
            HorizontalDivider(color = CompanionColor.Line)
            GroupBody(verticalSpacing = CompanionSpace.Sm) {
                Text(
                    when {
                        state.displayId > 0 -> "Agent screen ${state.displayId} is open"
                        state.target == "auto" -> "Opens automatically when the phone is locked"
                        else -> "No agent screen open"
                    },
                    style = CompanionType.Meta,
                )
                if (state.target == "agent") {
                    ActionButton(
                        if (state.displayId > 0) "Close agent screen" else "Open agent screen",
                        if (state.displayId > 0) onDisarm else onStartScreen,
                        Modifier.testTag("hands.agent.open"),
                        if (state.displayId > 0) ActionKind.DANGER else ActionKind.SECONDARY,
                        enabled = state.serving,
                    )
                }
            }
        }
    }

    GroupedSection("Control method") {
        ChoiceRow("Automatic", state.backend == "hybrid", { onBackend("hybrid") },
            detail = "Uses Accessibility on your screen and Shizuku for the separate screen.")
        HorizontalDivider(color = CompanionColor.Line)
        ChoiceRow("Shizuku", state.backend == "shizuku", { onBackend("shizuku") },
            detail = "Uses Shizuku for every action.")
        HorizontalDivider(color = CompanionColor.Line)
        ChoiceRow("Accessibility", state.backend == "accessibility", { onBackend("accessibility") },
            detail = "Uses Android Accessibility on your screen.")
        HorizontalDivider(color = CompanionColor.Line)
        PreferenceRow("Shizuku", summary = engine.message.takeUnless { it == ShizukuStatus().message },
            value = shizukuValue(engine),
            // Connected opens the Shizuku app; running but not allowed or not bound asks or connects; otherwise open or get it.
            onClick = if (engine.running && !(engine.permissionGranted && engine.bound)) onShizuku else onOpenShizuku,
            modifier = Modifier.testTag("hands.shizuku.status"))
        PreferenceRow("Floating preview", value = if (granted("overlay")) "Allowed" else "Allow", onClick = onOverlay)
        PreferenceRow("Notifications", value = if (granted("service_notifications")) "Allowed" else "Allow", onClick = onNotifications)
        Row(
            Modifier
                .fillMaxWidth()
                .heightIn(min = 64.dp)
                .padding(horizontal = LocalGroupRowInset.current, vertical = CompanionSpace.Md),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text("Accessibility", style = CompanionType.RowTitle, modifier = Modifier.weight(1f))
            AccessibilitySwitch(granted("accessibility"), onAccessibilityToggle)
        }
    }

    GroupedSection("App installation") {
        val unknownAppsAllowed = granted("install_packages")
        val readinessValue = when {
            engine.bound -> "Silent"
            unknownAppsAllowed -> "Updates only"
            else -> "Needs setup"
        }
        val readinessSummary = when {
            engine.bound -> "Agents can silently install APKs, split bundles, F-Droid, and GitHub releases via Shizuku."
            unknownAppsAllowed -> "Silent updates for Hands-installed apps. Connect Shizuku for unattended first-time installs."
            else -> "Connect Shizuku for silent installs, or allow Install unknown apps."
        }
        PreferenceRow(
            "Install readiness",
            summary = readinessSummary,
            value = readinessValue,
            onClick = when {
                engine.bound -> onOpenShizuku
                engine.running && !engine.permissionGranted -> onShizuku
                !unknownAppsAllowed -> onInstallPermission
                else -> onOpenShizuku
            },
            modifier = Modifier.testTag("hands.install.readiness"),
        )
        PreferenceRow(
            "Install unknown apps",
            summary = "Fallback installer permission when Shizuku is disconnected.",
            value = if (unknownAppsAllowed) "Allowed" else "Allow",
            onClick = onInstallPermission,
            modifier = Modifier.testTag("hands.install.unknown_apps"),
        )
        HorizontalDivider(color = CompanionColor.Line)
        GroupBody(verticalSpacing = CompanionSpace.Sm) {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("Recent installs", style = CompanionType.RowTitle)
                if (installHistory.isNotEmpty()) {
                    ActionButton("Clear", onClearInstallHistory, Modifier.testTag("hands.install.history.clear"), ActionKind.TERTIARY)
                }
            }
            if (installHistory.isEmpty()) {
                Text("No agent installs recorded yet.", style = CompanionType.Meta, modifier = Modifier.testTag("hands.install.history.empty"))
            } else {
                val visible = if (showAllInstalls) installHistory else installHistory.take(5)
                visible.forEachIndexed { index, entry ->
                    if (index > 0) HorizontalDivider(color = CompanionColor.Line)
                    Column(
                        Modifier.fillMaxWidth().padding(vertical = CompanionSpace.Xs),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Row(
                            Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                entry.appLabel.ifBlank { entry.packageName.ifBlank { "Unknown app" } },
                                style = CompanionType.BodyEmphasis,
                                modifier = Modifier.weight(1f),
                            )
                            Text(
                                when {
                                    entry.success && entry.silent -> "Installed · silent"
                                    entry.success -> "Installed"
                                    entry.mode == "package_installer_prompt" -> "Waiting"
                                    else -> "Failed"
                                },
                                style = CompanionType.Meta,
                                color = if (entry.success) CompanionColor.Signal else CompanionColor.Danger,
                            )
                        }
                        val metaParts = buildList {
                            if (entry.packageName.isNotBlank() && entry.packageName != entry.appLabel) add(entry.packageName)
                            if (entry.versionName.isNotBlank()) add("v${entry.versionName}")
                            if (entry.splitCount > 1) add("${entry.splitCount} splits")
                            if (entry.source.isNotBlank()) add(entry.source)
                            if (entry.clientLabel.isNotBlank()) add(entry.clientLabel)
                            add(formatRelativeInstallTime(entry.timestampMs))
                        }
                        Text(metaParts.joinToString(" · "), style = CompanionType.Meta)
                        if (!entry.success && !entry.errorMessage.isNullOrBlank()) {
                            Text(entry.errorMessage, style = CompanionType.Caption, color = CompanionColor.Danger)
                        }
                        if (entry.success && entry.packageName.isNotBlank()) {
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(CompanionSpace.Sm),
                                verticalArrangement = Arrangement.spacedBy(CompanionSpace.Xs),
                            ) {
                                ActionButton("Open", { onOpenInstalledApp(entry.packageName) }, kind = ActionKind.SECONDARY)
                                ActionButton("Uninstall", { onUninstallApp(entry.packageName) }, kind = ActionKind.TERTIARY)
                            }
                        }
                    }
                }
                if (installHistory.size > 5) {
                    ActionButton(
                        if (showAllInstalls) "Show less" else "Show all (${installHistory.size})",
                        { showAllInstalls = !showAllInstalls },
                        kind = ActionKind.TERTIARY,
                    )
                }
            }
        }
    }

    GroupedSection("Protected apps", padded = true) {
        Text("Hands never opens, reads or controls these apps.", style = CompanionType.Secondary)
        OutlinedTextField(
            value = protectDraft,
            onValueChange = { protectDraft = it },
            label = { Text("Package names, one per line") },
            textStyle = CompanionType.Mono,
            shape = LocalCompanionTokens.current.shapes.shape(LocalCompanionTokens.current.shapes.medium),
            colors = OutlinedTextFieldDefaults.colors(
                focusedBorderColor = CompanionColor.Ink, unfocusedBorderColor = CompanionColor.LineStrong,
                focusedLabelColor = CompanionColor.Text, unfocusedLabelColor = CompanionColor.TextDim,
                cursorColor = CompanionColor.Text,
            ),
            modifier = Modifier.fillMaxWidth().heightIn(min = 96.dp),
            minLines = 2,
        )
        Text("Saving ends the current session. Use exact names or a prefix.* rule.", style = CompanionType.Meta)
        ActionButton("Save", { onProtect(protectDraft.lines().map { it.trim() }.filter { it.isNotEmpty() }.toSet()) })
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ClientsTab(
    state: HandsState,
    clients: List<ClientTokens.Client>,
    remote: RemoteAccessState,
    onRemote: (Boolean) -> Unit,
    onPair: () -> Unit,
    onCopyFingerprint: () -> Unit,
    onCreateToken: () -> Unit,
    onRevokeClient: (String) -> Unit,
    onRevoke: () -> Unit,
) {
    var explaining by remember { mutableStateOf(false) }
    var confirmRemoveAll by remember { mutableStateOf(false) }

    GroupedSection("Connect an agent", padded = true) {
        Text("Let an agent on another computer use this phone. You approve every new agent.", style = CompanionType.Body)
        sessionNotice(state)?.let { notice ->
            Text(notice, style = CompanionType.Secondary.copy(color = CompanionColor.Danger),
                modifier = Modifier.testTag("hands.clients.notice"))
        }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(CompanionSpace.Sm), verticalArrangement = Arrangement.spacedBy(CompanionSpace.Sm)) {
            ActionButton("Pair an agent", onPair, Modifier.testTag("hands.remote.pair"), ActionKind.PRIMARY,
                enabled = remote.enabled)
            ActionButton("How agents connect", { explaining = true }, kind = ActionKind.TERTIARY)
        }
        if (!remote.enabled) Text("Turn on remote access below to pair an agent.", style = CompanionType.Meta)
    }

    GroupSurface {
        // Only failures add a sentence; "on" and "off" are already said by the switch.
        val failure = remote.message.takeIf { !remote.enabled && !remote.starting && it != RemoteAccessState().message }
        val showStartHint = !state.serving && !remote.enabled && !remote.autoStart
        val hasRemoteDetails = failure != null || showStartHint || remote.enabled
        PreferenceToggle(
            "Remote access",
            remote.enabled,
            { onRemote(!remote.enabled) },
            Modifier.testTag("hands.remote.enable"),
            summary = when {
                remote.starting -> "Starting…"
                !state.serving && remote.autoStart -> "Turns on when Hands starts. Accepts paired agents over Wi-Fi or Tailscale."
                else -> "Accept paired agents over Wi-Fi or Tailscale. Encrypted."
            },
            enabled = remote.enabled || (state.serving && !remote.starting),
            showDivider = hasRemoteDetails,
        )
        if (hasRemoteDetails) {
            GroupBody(verticalSpacing = CompanionSpace.Sm) {
                failure?.let { Text(it, style = CompanionType.Secondary.copy(color = CompanionColor.Danger)) }
                if (showStartHint) {
                    Text("Start the service on the Control tab first.", style = CompanionType.Meta)
                }
                if (remote.enabled) {
                    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(CompanionSpace.Xs)) {
                        Text("Addresses", style = CompanionType.Meta)
                        if (remote.endpoints.isEmpty()) Text("No network address yet. Connect to Wi-Fi or Tailscale.", style = CompanionType.Secondary)
                        remote.endpoints.forEach { CopyableValue(it, "Address", "Copy address $it") }
                        Spacer(Modifier.height(CompanionSpace.Sm))
                        Text("Phone fingerprint", style = CompanionType.Meta)
                        CopyableValue(remote.fingerprint.chunked(4).joinToString(" "), "Fingerprint", "Copy fingerprint",
                            style = CompanionType.MonoSmall, onCopy = onCopyFingerprint, singleLine = false)
                    }
                }
            }
        }
    }

    GroupedSection("Local connection", padded = true) {
        FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween,
            verticalArrangement = Arrangement.spacedBy(CompanionSpace.Xs)) {
            Text("Local address", style = CompanionType.RowTitle, modifier = Modifier.padding(end = CompanionSpace.Lg))
            Text("127.0.0.1:8765", style = CompanionType.Mono)
        }
        Text("For a computer connected by USB or SSH.", style = CompanionType.Meta)
        ActionButton("Create local token", onCreateToken, Modifier.testTag("hands.token.create"), ActionKind.SECONDARY)
    }

    GroupedSection("Approved agents", padded = true) {
        if (clients.isEmpty()) Text("No agents yet.", style = CompanionType.Secondary)
        clients.forEachIndexed { index, client ->
            if (index > 0) HorizontalDivider(Modifier.padding(start = 52.dp), color = CompanionColor.Line)
            FlowRow(
                Modifier.fillMaxWidth().padding(vertical = CompanionSpace.Xs),
                horizontalArrangement = Arrangement.spacedBy(CompanionSpace.Md),
                verticalArrangement = Arrangement.spacedBy(CompanionSpace.Sm),
            ) {
                Row(Modifier.weight(1f).widthIn(min = 160.dp).heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(CompanionSpace.Md)) {
                    IdentityAvatar(client.id, client.label)
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(client.label, style = CompanionType.RowTitle)
                        Text(agentEnding(client.id), style = CompanionType.Meta)
                    }
                }
                // One loud control per list: rows are tonal, Remove all is the danger action.
                ActionButton("Remove", { onRevokeClient(client.id) },
                    Modifier.semantics { contentDescription = "Remove access for ${client.label}" }, ActionKind.SECONDARY)
            }
        }
        if (clients.isNotEmpty()) {
            Box(Modifier.padding(top = CompanionSpace.Xs)) {
                ActionButton("Remove all", { confirmRemoveAll = true }, Modifier.testTag("hands.clients.remove_all"), ActionKind.DANGER)
            }
        }
    }

    if (explaining) {
        AlertDialog(
            onDismissRequest = { explaining = false },
            shape = LocalCompanionTokens.current.shapes.shape(LocalCompanionTokens.current.shapes.large),
            containerColor = CompanionColor.SurfaceElevated,
            title = { Text("How agents connect", style = CompanionType.TitleSmall) },
            text = {
                Text("Any agent or app you approve can use Hands. Your model and conversations stay in the agent you choose. " +
                    "Agents connect over an encrypted connection on Wi-Fi or Tailscale, directly or through the optional Hands tool bridge. " +
                    "Companion on this phone connects locally.", style = CompanionType.Body)
            },
            confirmButton = { ActionButton("Done", { explaining = false }, kind = ActionKind.TERTIARY) },
        )
    }
    if (confirmRemoveAll) {
        AlertDialog(
            onDismissRequest = { confirmRemoveAll = false },
            shape = LocalCompanionTokens.current.shapes.shape(LocalCompanionTokens.current.shapes.large),
            containerColor = CompanionColor.SurfaceElevated,
            title = { Text("Remove all agents?", style = CompanionType.TitleSmall) },
            text = { Text("Every paired agent loses access to this phone and any control stops. You can pair them again later.", style = CompanionType.Body) },
            confirmButton = {
                ActionButton("Remove all", { confirmRemoveAll = false; onRevoke() }, Modifier.testTag("hands.clients.remove_all.confirm"),
                    ActionKind.DANGER_CONFIRM)
            },
            dismissButton = { ActionButton("Cancel", { confirmRemoveAll = false }, kind = ActionKind.TERTIARY) },
        )
    }
}

@Composable
private fun AccessTab(
    permissions: List<HandsPermission>,
    onPermission: (String) -> Unit,
    onRefreshPermissions: () -> Unit,
    onCopySecureGrant: () -> Unit,
    onAccessibilityToggle: (Boolean) -> Unit,
) {
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("Choose what agents can use. Each one still needs you to start control.", style = CompanionType.Secondary)
        Column(Modifier.fillMaxWidth()) {
            permissions.forEachIndexed { index, access ->
                if (index > 0) RowDivider()
                PermissionRow(permissionSymbol(access.id), access.title, access.summary) {
                    when {
                        access.id == "accessibility" -> AccessibilitySwitch(access.granted, onAccessibilityToggle)
                        access.id == "secure_settings" -> if (access.granted) AllowedState()
                        access.granted -> AllowedState(Modifier.testTag("hands.permission.${access.id}")) { onPermission(access.id) }
                        else -> ActionButton("Allow", { onPermission(access.id) }, Modifier.testTag("hands.permission.${access.id}"),
                            ActionKind.SECONDARY)
                    }
                }
                if (access.id == "secure_settings") {
                    Column(Modifier.fillMaxWidth().padding(start = 36.dp, bottom = 12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (!access.granted) {
                            Text("Run this once from a computer with USB debugging on:", style = CompanionType.Meta)
                            InsetWell {
                                SelectionContainer {
                                    Text(SECURE_SETTINGS_GRANT_COMMAND, style = CompanionType.MonoSmall,
                                        modifier = Modifier.testTag("hands.secure_settings.command"))
                                }
                            }
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            if (!access.granted) ActionButton("Copy command", onCopySecureGrant,
                                Modifier.testTag("hands.secure_settings.copy"), ActionKind.SECONDARY)
                            ActionButton("Check again", onRefreshPermissions,
                                Modifier.testTag("hands.secure_settings.refresh"), ActionKind.TERTIARY)
                        }
                    }
                }
            }
            RowDivider(inset = false)
        }
        // Text actions carry 8dp of their own padding; pull the label back onto the text edge.
        ActionButton("Android app settings", { onPermission("app_settings") }, Modifier.offset(x = (-8).dp), ActionKind.TERTIARY)
        Text("Some installers block SMS and call history. If a request is blocked, allow it in Android app settings.",
            style = CompanionType.Meta)
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun AlertsTab(
    state: HandsState,
    sharing: HandsNotificationState,
    permissions: List<HandsPermission>,
    onNotificationSharing: () -> Unit,
    onStopSharing: () -> Unit,
    onPermission: (String) -> Unit,
    webhooks: List<WebhookDestination> = emptyList(),
    onAllowWebhook: (String) -> Unit = {},
    onRemoveWebhook: (String) -> Unit = {},
) {
    val access = permissions.firstOrNull { it.id == "notifications" }?.granted == true
    GroupedSection("Notifications") {
        PreferenceRow(
            "Notification sharing",
            summary = sharingSummary(sharing),
            onClick = onNotificationSharing,
            enabled = state.serving,
            modifier = Modifier.testTag("hands.notifications.configure"),
        )
        GroupBody {
            Text("Only the agent you choose receives them. Sharing never wakes an agent or adds messages to a chat.",
                style = CompanionType.Secondary)
            if (!state.serving) Text("Start the service on the Control tab first.", style = CompanionType.Meta)
            if (!sharing.enabled) ActionButton("Set up sharing", onNotificationSharing, Modifier.testTag("hands.notifications.setup"),
                ActionKind.SECONDARY, enabled = state.serving)
            else ActionButton("Stop sharing", onStopSharing, Modifier.testTag("hands.notifications.stop"), ActionKind.DANGER)
        }
    }
    // Shown only once an agent has asked to send events somewhere.
    if (webhooks.isNotEmpty()) GroupedSection("Event destinations", padded = true) {
        Text("An agent asked Hands to send phone events, such as battery, network, screen and notification activity, to these addresses. Nothing is sent until you allow one.",
            style = CompanionType.Secondary)
        webhooks.forEachIndexed { index, destination ->
            if (index > 0) HorizontalDivider(color = CompanionColor.Line)
            Column(Modifier.fillMaxWidth().testTag("hands.webhook.${destination.authority}"), verticalArrangement = Arrangement.spacedBy(CompanionSpace.Sm)) {
                Column(Modifier.fillMaxWidth().heightIn(min = 48.dp), verticalArrangement = Arrangement.Center) {
                    Text(destination.label, style = CompanionType.Mono)
                    Text(when {
                        destination.blocked -> "Blocked. Nothing is sent. Remove it to delete what Hands stored."
                        destination.approved -> "Allowed"
                        else -> "Waiting for your approval"
                    }, style = CompanionType.Meta)
                }
                FlowRow(horizontalArrangement = Arrangement.spacedBy(CompanionSpace.Sm), verticalArrangement = Arrangement.spacedBy(CompanionSpace.Sm)) {
                    if (!destination.approved && !destination.blocked) ActionButton("Allow", { onAllowWebhook(destination.authority) },
                        Modifier.testTag("hands.webhook.allow").semantics { contentDescription = "Allow events to ${destination.label}" },
                        ActionKind.SECONDARY)
                    ActionButton("Remove", { onRemoveWebhook(destination.authority) },
                        Modifier.testTag("hands.webhook.remove").semantics { contentDescription = "Remove ${destination.label}" },
                        ActionKind.SECONDARY)
                }
            }
        }
    }
    GroupedSection("Android access") {
        PreferenceRow("Notification access", value = if (access) "Allowed" else "Allow", onClick = { onPermission("notifications") }, showDivider = false)
    }
}

private fun expiry(seconds: Long): String = "%d:%02d".format(seconds.coerceAtLeast(0) / 60, seconds.coerceAtLeast(0) % 60)

/**
 * Secure pairing window over a scrim. While a request is pending only Allow, Deny or the close
 * button decide it: a stray tap on the scrim or Back must never deny someone's agent.
 */
@Composable
fun PairingDialog(
    pairing: PairingState,
    remote: RemoteAccessState,
    onApprove: () -> Unit,
    onDeny: () -> Unit,
    onClose: () -> Unit,
    onShare: ((String) -> Unit)? = null,
    onCopyPrompt: ((String) -> Unit)? = null,
) {
    val dismiss = { if (pairing.pending == null) onClose() }
    Dialog(
        onDismissRequest = dismiss,
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            decorFitsSystemWindows = false,
            securePolicy = SecureFlagPolicy.SecureOn,
            dismissOnClickOutside = false,
        ),
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(LocalCompanionTokens.current.colors.scrim)
                .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null, onClick = dismiss)
                .testTag("hands.pair.scrim")
                .safeDrawingPadding()
                .padding(horizontal = CompanionSpace.Page, vertical = CompanionSpace.Xl),
            contentAlignment = Alignment.Center,
        ) {
            Box(Modifier.clickable(interactionSource = remember { MutableInteractionSource() }, indication = null,
                onClick = { /* taps on the card never reach the scrim */ })) {
                RemotePairingPanel(pairing, remote, onApprove, onDeny, onClose, onShare, onCopyPrompt)
            }
        }
    }
}

/** Secure live pairing dialog: give the code to an agent, then approve its request here. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun RemotePairingPanel(
    pairing: PairingState,
    remote: RemoteAccessState,
    onApprove: () -> Unit,
    onDeny: () -> Unit,
    onClose: () -> Unit,
    onShare: ((String) -> Unit)? = null,
    onCopyPrompt: ((String) -> Unit)? = null,
) {
    val context = LocalContext.current
    val maxHeight = (androidx.compose.ui.platform.LocalConfiguration.current.screenHeightDp * .88f).dp
    val instruction = remember(pairing.code, remote.endpoints, remote.fingerprint) {
        buildAgentPairingInstruction(pairing.code, remote.endpoints, remote.fingerprint)
    }

    ModalSurface(Modifier.fillMaxWidth().widthIn(max = 500.dp).heightIn(max = maxHeight)) {
        Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(16.dp)) {
            SheetHeading("Pair an agent", onClose)
            pairing.pending?.let { pending ->
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text("Allow ${pending.clientName} to connect?", style = CompanionType.TitleSmall)
                    Text("From ${pending.peerAddress}", style = CompanionType.Meta)
                }
                Text("It gets its own key that you can remove at any time.", style = CompanionType.Secondary)
                FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    ActionButton("Allow", onApprove, Modifier.testTag("hands.pair.approve"), ActionKind.PRIMARY)
                    ActionButton("Deny", onDeny, Modifier.testTag("hands.pair.deny"), ActionKind.DANGER)
                }
            } ?: run {
                Text("Give this code to your agent, then approve its request here.", style = CompanionType.Secondary)
                InsetWell {
                    Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(CompanionSpace.Sm)) {
                        // The code stays on one line: it grows with text size only up to 1.3x.
                        val fontScale = androidx.compose.ui.platform.LocalDensity.current.fontScale
                        val codeStyle = CompanionType.CodeDisplay.let { if (fontScale <= 1.3f) it else it.copy(
                            fontSize = it.fontSize * (1.3f / fontScale), lineHeight = it.lineHeight * (1.3f / fontScale)) }
                        Text(pairing.code.chunked(4).joinToString(" "), style = codeStyle, maxLines = 1,
                            modifier = Modifier.testTag("hands.pair.code"))
                        Text("Expires in ${expiry(pairing.expiresInSeconds)} · single use", style = CompanionType.Meta)
                    }
                }
                FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    ActionButton("Share with agent", {
                        if (onShare != null) onShare(instruction)
                        else context.startActivity(Intent.createChooser(
                            Intent(Intent.ACTION_SEND).apply { type = "text/plain"; putExtra(Intent.EXTRA_TEXT, instruction) },
                            "Share pairing instructions"))
                    }, Modifier.testTag("hands.pair.share"), ActionKind.PRIMARY)
                    ActionButton("Copy", {
                        if (onCopyPrompt != null) onCopyPrompt(instruction)
                        else context.getSystemService(ClipboardManager::class.java)
                            .setPrimaryClip(ClipData.newPlainText("Hands pairing instructions", instruction))
                    }, Modifier.testTag("hands.pair.copy_prompt"), ActionKind.SECONDARY)
                }
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text("Addresses", style = CompanionType.Meta)
                    remote.endpoints.forEach { CopyableValue(it, "Address", "Copy address $it", style = CompanionType.MonoSmall) }
                    Spacer(Modifier.height(CompanionSpace.Sm))
                    Text("Check this phone's fingerprint before sending the code", style = CompanionType.Meta)
                    CopyableValue(remote.fingerprint.chunked(4).joinToString(" "), "Fingerprint", "Copy fingerprint",
                        style = CompanionType.MonoSmall, copyValue = remote.fingerprint, singleLine = false)
                }
            }
            Text("Pairing closes when this sheet closes.", style = CompanionType.Meta)
        }
    }
}
