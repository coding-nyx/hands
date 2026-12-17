package app.hermes.hands.ui

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CheckboxDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.hermes.companion.design.ActionButton
import app.hermes.companion.design.ActionKind
import app.hermes.companion.design.CompanionColor
import app.hermes.companion.design.CompanionType
import app.hermes.companion.design.LocalCompanionTokens
import app.hermes.companion.design.SearchField
import app.hermes.companion.device.NotificationApp
import app.hermes.companion.device.filterNotificationApps
import app.hermes.companion.device.notificationApps
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Application picker for Hands notification sharing. */
@Composable
fun HandsNotificationAppPicker(
    selected: Set<String>,
    onSelect: (String, Boolean) -> Unit,
    onDone: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    var apps by remember { mutableStateOf<List<NotificationApp>>(emptyList()) }
    var loaded by remember { mutableStateOf(false) }

    LaunchedEffect(context, selected) {
        apps = withContext(Dispatchers.IO) { notificationApps(context, selected) }
        loaded = true
    }

    HandsNotificationAppGrid(
        apps = apps,
        selected = selected,
        onSelect = onSelect,
        onDone = onDone,
        loaded = loaded,
        modifier = modifier,
    )
}

@Composable
internal fun HandsNotificationAppGrid(
    apps: List<NotificationApp>,
    selected: Set<String>,
    onSelect: (String, Boolean) -> Unit,
    onDone: () -> Unit,
    loaded: Boolean = true,
    modifier: Modifier = Modifier,
) {
    var query by rememberSaveable { mutableStateOf("") }
    val filtered = remember(apps, query) { filterNotificationApps(apps, query) }

    Column(modifier = modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(
            text = "Only these apps are shared. Protected apps are always left out, and removing an app clears its waiting notifications.",
            style = CompanionType.Secondary,
        )
        SearchField(
            value = query,
            onValueChange = { query = it },
            placeholder = "Search apps",
            modifier = Modifier.testTag("device.stream.apps.search"),
        )
        if (!loaded) Text("Loading apps…", style = CompanionType.Secondary)
        else if (filtered.isEmpty()) Text("No matching apps", style = CompanionType.Secondary)

        Column(Modifier.fillMaxWidth()) {
            filtered.forEachIndexed { index, app ->
                if (index > 0) HorizontalDivider(Modifier.padding(start = 52.dp), color = CompanionColor.Line)
                HandsAppRow(
                    app = app,
                    chosen = app.packageName in selected,
                    onToggle = { onSelect(app.packageName, it) },
                    modifier = Modifier.testTag("device.stream.app.${app.packageName}"),
                )
            }
        }

        ActionButton(
            label = "Done",
            onClick = onDone,
            kind = ActionKind.PRIMARY,
            modifier = Modifier.fillMaxWidth().padding(top = 8.dp).testTag("hands.notifications.apps.done"),
        )
    }
}

@Composable
private fun HandsAppRow(
    app: NotificationApp,
    chosen: Boolean,
    onToggle: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
) {
    val tokens = LocalCompanionTokens.current
    val iconShape = tokens.shapes.shape(tokens.shapes.small)
    Row(
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = 64.dp)
            .toggleable(value = chosen, role = Role.Checkbox, onValueChange = onToggle)
            .padding(vertical = 10.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        val icon = app.icon
        if (icon != null) {
            Image(bitmap = icon.asImageBitmap(), contentDescription = null, modifier = Modifier.size(40.dp).clip(iconShape))
        } else {
            Box(Modifier.size(40.dp).clip(iconShape).background(CompanionColor.VoidSurface), contentAlignment = Alignment.Center) {
                Text(text = app.label.take(1).uppercase(), style = CompanionType.BodyEmphasis)
            }
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(text = app.label, style = CompanionType.RowTitle, maxLines = 2, overflow = TextOverflow.Ellipsis)
            Text(
                text = app.packageName,
                style = CompanionType.Meta,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.semantics { contentDescription = app.packageName },
            )
        }
        Checkbox(
            checked = chosen,
            onCheckedChange = null,
            colors = CheckboxDefaults.colors(
                checkedColor = CompanionColor.Accent,
                uncheckedColor = CompanionColor.LineStrong,
                checkmarkColor = CompanionColor.OnAccent,
            ),
        )
    }
}
