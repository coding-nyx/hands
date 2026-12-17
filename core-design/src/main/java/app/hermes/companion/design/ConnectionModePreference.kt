package app.hermes.companion.design

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp

/** The host owns routing. Pairing authorizes changing it; Hands remains independent. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ConnectionModePreference(mode: String, configurable: Boolean, paired: Boolean, busy: Boolean,
    error: String?, onApply: (String) -> Unit, modifier: Modifier = Modifier,
    /** True only while the relay health check is in flight; an unknown mode alone shows no spinner. */
    checking: Boolean = false) {
    var open by rememberSaveable { mutableStateOf(false) }
    var selected by rememberSaveable(mode) { mutableStateOf(mode) }
    val label = when (mode) { "proxy" -> "Full Hermes"; "standalone" -> "Basic chat"; else -> if (checking) "Checking" else null }
    GroupSurface(modifier) {
        PreferenceRow("Connection type", when (mode) {
            "proxy" -> "Everything Hermes offers, including Bots and group chats"
            "standalone" -> "Simple chats and phone tools. Bots and group chats are off."
            else -> "Connect to a host to see which features it offers"
        }, value = label, valueBusy = checking && mode !in setOf("proxy", "standalone"), onClick = { open = true },
            modifier = Modifier.testTag("connection.mode.open"))
    }
    if (open) CompanionSheet(onDismissRequest = { if (!busy) open = false },
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = CompanionSpace.Page).padding(bottom = CompanionSpace.Xl).testTag("connection.mode.sheet"),
            verticalArrangement = Arrangement.spacedBy(CompanionSpace.Md)) {
            SheetHeading("Connection type", { if (!busy) open = false })
            Text("This changes your Hermes for every phone and device connected to it. Phone permissions and Hands are not affected.", style = CompanionType.Caption)
            GroupSurface {
                PreferenceRow("Full Hermes", "Recommended. Bots, group chats and everything else Hermes offers.", selected = selected == "proxy",
                    enabled = !busy, onClick = { selected = "proxy" }, modifier = Modifier.testTag("connection.mode.proxy"))
                PreferenceRow("Basic chat", "Simple one-to-one chats and phone tools only.", selected = selected == "standalone",
                    enabled = !busy, onClick = { selected = "standalone" }, modifier = Modifier.testTag("connection.mode.standalone"))
            }
            if (!paired) Text("Pair this phone first to apply a change. Pairing by itself does not change anything here.", style = CompanionType.Caption)
            if (!configurable) Text("To change this from the app, update the Companion add-on on your Hermes.", style = CompanionType.Caption)
            if (selected == "proxy") Text("Hermes checks that everything works before switching. If the check fails, nothing changes.", style = CompanionType.Caption)
            error?.let { Text(it, color = CompanionColor.Warn, style = CompanionType.Body, modifier = Modifier.testTag("connection.mode.error")) }
            ActionButton("Apply", { onApply(selected) }, kind = ActionKind.PRIMARY,
                enabled = paired && configurable && selected in setOf("proxy", "standalone") && selected != mode,
                busy = busy, busyLabel = "Checking connection…", modifier = Modifier.testTag("connection.mode.apply"))
        }
    }
}
