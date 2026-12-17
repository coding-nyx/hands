package app.hermes.hands

import android.content.Intent
import android.os.Bundle
import android.provider.Settings
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.hermes.companion.design.ActionButton
import app.hermes.companion.design.ActionKind
import app.hermes.companion.design.CompanionColor
import app.hermes.companion.design.CompanionSpace
import app.hermes.companion.design.CompanionType
import app.hermes.companion.design.ControlGlyph
import app.hermes.companion.design.ControlIcon
import app.hermes.companion.design.GroupSurface
import app.hermes.companion.design.GroupedSection
import app.hermes.companion.design.PageToolbar
import app.hermes.companion.design.PreferenceToggle
import app.hermes.companion.design.StatusStrip
import app.hermes.companion.design.TopScrollEdge
import app.hermes.hands.ui.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

data class NotificationChoices(
    val enabled: Boolean,
    val clientId: String?,
    val packages: Set<String>,
    val content: String,
    val retentionMinutes: Int,
    val includeCalls: Boolean,
)

/** Authority changes are rendered only after existing agent work has been revoked/drained. */
class NotificationSettingsActivity : ComponentActivity() {
    private val runtime get() = (application as HandsApplication).runtime
    private var approvalId: String? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        window.setHideOverlayWindows(true)
        enableEdgeToEdge()
        approvalId = savedInstanceState?.getString("local_approval_id")

        setContent {
            val current by runtime.localAuthorization.collectAsStateWithLifecycle()
            val notificationState by runtime.notifications.state.collectAsStateWithLifecycle()
            var preparing by remember { mutableStateOf(approvalId == null) }
            var failure by remember { mutableStateOf<String?>(null) }
            val revision by runtime.tokens.revision.collectAsStateWithLifecycle()
            val clients = remember(revision) { runtime.tokens.clients() }

            LaunchedEffect(Unit) {
                if (approvalId == null) {
                    var owned: String? = null
                    try {
                        approvalId = withContext(Dispatchers.IO) {
                            runtime.beginLocalAuthorization().also { owned = it }
                        }
                    } catch (cancelled: kotlinx.coroutines.CancellationException) {
                        owned?.let(runtime::endLocalAuthorization)
                        throw cancelled
                    } catch (error: Exception) {
                        owned?.let(runtime::endLocalAuthorization)
                        failure = error.message ?: "Could not prepare approval."
                    } finally {
                        preparing = false
                    }
                }
            }

            LaunchedEffect(current, preparing) {
                if (!preparing && approvalId != null && runtime.localAuthorization.value != approvalId && !isFinishing) {
                    finish()
                }
            }

            HandsTheme {
                if (preparing || approvalId == null) {
                    Column(
                        Modifier
                            .fillMaxSize()
                            .background(CompanionColor.Void)
                            .safeDrawingPadding(),
                        verticalArrangement = Arrangement.spacedBy(16.dp),
                    ) {
                        PageToolbar("Notification sharing", "")
                        Column(Modifier.padding(horizontal = CompanionSpace.Page), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                            Text(failure ?: "Stopping control before you choose…", style = CompanionType.Body)
                            ActionButton("Cancel", { finish() }, kind = ActionKind.TERTIARY)
                        }
                    }
                } else {
                    val accessGranted = MobilePermissions.states(this).firstOrNull { it.id == "notifications" }?.granted == true
                    NotificationConsentScreen(
                        initial = notificationState,
                        clients = clients,
                        accessGranted = accessGranted,
                        onSave = { choice ->
                            runCatching {
                                runtime.configureNotifications(
                                    choice.enabled,
                                    choice.clientId,
                                    choice.packages,
                                    choice.content,
                                    choice.retentionMinutes,
                                    choice.includeCalls,
                                    checkNotNull(approvalId),
                                )
                                finish()
                            }.onFailure {
                                failure = it.message ?: "Could not save notification sharing."
                            }
                        },
                        onClose = { finish() },
                        failure = failure,
                    )
                }
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        approvalId?.let { outState.putString("local_approval_id", it) }
        super.onSaveInstanceState(outState)
    }

    override fun onDestroy() {
        if (!isChangingConfigurations) approvalId?.let(runtime::endLocalAuthorization)
        super.onDestroy()
    }
}

@Composable
@OptIn(ExperimentalLayoutApi::class)
fun NotificationConsentScreen(
    initial: HandsNotificationState,
    clients: List<ClientTokens.Client>,
    accessGranted: Boolean,
    onSave: (NotificationChoices) -> Unit,
    onClose: () -> Unit,
    failure: String? = null,
) {
    HandsTheme {
        NotificationConsentContent(
            initial = initial,
            clients = clients,
            accessGranted = accessGranted,
            onSave = onSave,
            onClose = onClose,
            failure = failure,
        )
    }
}

@Composable
@OptIn(ExperimentalLayoutApi::class)
private fun NotificationConsentContent(
    initial: HandsNotificationState,
    clients: List<ClientTokens.Client>,
    accessGranted: Boolean,
    onSave: (NotificationChoices) -> Unit,
    onClose: () -> Unit,
    failure: String? = null,
) {
    val context = LocalContext.current
    var enabled by remember { mutableStateOf(initial.enabled) }
    val defaultRecipient = initial.clientId?.takeIf { id -> clients.any { it.id == id } }
        ?: clients.firstOrNull()?.id
    var recipient by remember { mutableStateOf(defaultRecipient) }
    var packages by remember { mutableStateOf(initial.packages.ifEmpty { setOf("*") }) }
    var specificApps by remember { mutableStateOf(initial.packages.filter { it != "*" }.toSet()) }
    var content by remember { mutableStateOf(if (initial.content.isBlank()) "full" else initial.content) }
    var retention by remember { mutableIntStateOf(initial.retentionMinutes) }
    var calls by remember { mutableStateOf(initial.includeCalls) }
    var choosingApps by remember { mutableStateOf(false) }

    val hasValidRecipient = clients.any { it.id == recipient }
    val canSave = !enabled || (accessGranted && packages.isNotEmpty() && hasValidRecipient)
    val scroll = remember(choosingApps) { ScrollState(0) }

    Column(
        Modifier
            .fillMaxSize()
            .background(CompanionColor.Void)
            .safeDrawingPadding()
            .testTag("hands.notifications.consent"),
    ) {
        val closeApps = {
            packages = specificApps
            choosingApps = false
        }
        Row(
            Modifier.fillMaxWidth().padding(start = CompanionSpace.Page, end = 4.dp, top = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Column(Modifier.weight(1f)) {
                Text(if (choosingApps) "Choose apps" else "Notification sharing", style = CompanionType.TitleSmall)
                if (choosingApps) Text(
                    when (specificApps.size) { 0 -> "No apps selected"; 1 -> "1 app selected"; else -> "${specificApps.size} apps selected" },
                    style = CompanionType.Meta,
                    modifier = Modifier.testTag("device.stream.apps.count"),
                )
            }
            IconButton(
                onClick = if (choosingApps) closeApps else onClose,
                modifier = Modifier.size(48.dp).semantics { contentDescription = if (choosingApps) "Done choosing apps" else "Close" },
            ) { ControlIcon(ControlGlyph.CLOSE) }
        }
        TopScrollEdge(scroll.value > 0)
        Column(
            Modifier
                .weight(1f)
                .clipToBounds()
                .verticalScroll(scroll)
                .padding(horizontal = CompanionSpace.Page, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(24.dp),
        ) {
            if (choosingApps) {
                HandsNotificationAppPicker(
                    selected = specificApps,
                    onSelect = { pkg, selected ->
                        specificApps = if (selected) specificApps + pkg else specificApps - pkg
                        packages = specificApps
                    },
                    onDone = closeApps,
                )
            } else {
                Text(
                    text = "Choose who receives notifications and what they may read. Agents can't widen this.",
                    style = CompanionType.Secondary,
                )

                if (!accessGranted) {
                    NoticeRow(
                        "Allow notification access in Android settings first.",
                        "Open settings",
                        {
                            runCatching {
                                context.startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                            }
                        },
                        Modifier.testTag("hands.notifications.access"),
                    )
                }

                GroupSurface {
                    PreferenceToggle(
                        title = "Share notifications",
                        on = enabled,
                        onToggle = { enabled = !enabled },
                        summary = "Send new notifications to the agent you choose.",
                        modifier = Modifier.testTag("hands.notifications.enabled"),
                        showDivider = false,
                    )
                }

                GroupedSection("Recipient", padded = clients.isEmpty()) {
                    if (clients.isEmpty()) {
                        Text(
                            text = "No agents yet. Connect one on the Clients tab first.",
                            style = CompanionType.Secondary,
                        )
                    } else {
                        clients.forEach { client ->
                            ChoiceRow(
                                title = client.label,
                                detail = agentEnding(client.id),
                                selected = recipient == client.id,
                                onClick = { recipient = client.id },
                                trailingRadio = true,
                                modifier = Modifier.testTag("hands.notifications.client.${client.id}"),
                            )
                        }
                    }
                }

                val isAllApps = "*" in packages
                GroupedSection("Apps") {
                    ChoiceRow(
                        title = "All apps",
                        detail = "Except protected apps",
                        selected = isAllApps,
                        onClick = { packages = setOf("*") },
                        trailingRadio = true,
                        modifier = Modifier.testTag("hands.notifications.scope.all"),
                    )
                    ChoiceRow(
                        title = "Only apps I choose",
                        detail = when {
                            isAllApps && specificApps.isEmpty() -> "Choose apps"
                            isAllApps -> "${specificApps.size} ${if (specificApps.size == 1) "app" else "apps"} chosen"
                            packages.isEmpty() -> "Choose at least 1 app"
                            else -> "${packages.size} ${if (packages.size == 1) "app" else "apps"} chosen"
                        },
                        selected = !isAllApps,
                        onClick = {
                            if (isAllApps) packages = specificApps
                            choosingApps = true
                        },
                        trailingRadio = true,
                        modifier = Modifier.testTag("hands.notifications.apps"),
                    )
                }

                GroupedSection("What agents can read") {
                    listOf(
                        "metadata" to "App and time only",
                        "title" to "Title",
                        "full" to "Title and message",
                    ).forEach { (mode, label) ->
                        ChoiceRow(
                            title = label,
                            selected = content == mode,
                            onClick = { content = mode },
                            trailingRadio = true,
                            modifier = Modifier.testTag("hands.notifications.content.$mode"),
                        )
                    }
                    PreferenceToggle(
                        title = "Call notifications",
                        on = calls,
                        onToggle = { calls = !calls },
                        summary = "Incoming call alerts only. Never call audio.",
                        showDivider = false,
                    )
                }

                GroupedSection("Keep for") {
                    listOf(2, 15, 60).forEach { minutes ->
                        ChoiceRow(
                            title = "$minutes minutes",
                            selected = retention == minutes,
                            onClick = { retention = minutes },
                            trailingRadio = true,
                        )
                    }
                }

                Text(
                    text = "Agents read shared notifications when they choose; nothing wakes an agent or posts into a chat. " +
                        "Hands, Companion and Telegram are never shared. Changing these settings clears waiting notifications.",
                    style = CompanionType.Meta,
                )

                failure?.let { StatusStrip(it, tone = CompanionColor.Danger) }

                if (enabled && !canSave) {
                    InsetWell {
                        Text(text = "To start sharing", style = CompanionType.BodyEmphasis)
                        if (!accessGranted) Text("Allow notification access above", style = CompanionType.Secondary)
                        if (clients.isEmpty()) Text("Connect an agent on the Clients tab", style = CompanionType.Secondary)
                        else if (!hasValidRecipient) Text("Choose a recipient", style = CompanionType.Secondary)
                        if (packages.isEmpty()) Text("Choose at least 1 app, or All apps", style = CompanionType.Secondary)
                    }
                }
            }
        }
        if (!choosingApps) {
            HorizontalDivider(color = CompanionColor.Line)
            Row(
                Modifier.fillMaxWidth().background(CompanionColor.Void).padding(horizontal = CompanionSpace.Page, vertical = 12.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                ActionButton(
                    label = "Save",
                    onClick = { onSave(NotificationChoices(enabled, recipient, packages, content, retention, calls)) },
                    modifier = Modifier.testTag("hands.notifications.save"),
                    kind = ActionKind.PRIMARY,
                    enabled = canSave,
                )
                ActionButton(label = "Cancel", onClick = onClose, kind = ActionKind.TERTIARY)
            }
        }
    }
}
