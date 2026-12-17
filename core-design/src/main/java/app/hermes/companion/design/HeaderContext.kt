package app.hermes.companion.design

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

/** What the header says about the link to the host. Always spelled out; the dot only supplements it. */
enum class ConnectionStatus(val label: String) {
    CONNECTED("Connected"), CONNECTING("Connecting…"), OFFLINE("Offline"), SAMPLE("Sample"),
}

/**
 * The header context row shared by both shells: status word plus explicit host and agent
 * controls, each a full 48dp target with a spoken name. Pass a null [agent] to omit its chip.
 * Keeps everything on one clean row with proportional ellipsis truncation at normal text size,
 * and reflows via [FlowRow] at large accessibility font scales.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun HeaderContext(status: ConnectionStatus, host: String, agent: String?,
    onHost: () -> Unit, onAgent: () -> Unit, agentEnabled: Boolean = true, modifier: Modifier = Modifier) {
    val large = LocalDensity.current.fontScale >= 1.3f
    BoxWithConstraints(modifier.fillMaxWidth()) {
        val singleRow = !large && maxWidth >= 300.dp
        if (singleRow) {
            Row(
                Modifier.fillMaxWidth().testTag("header.context"),
                horizontalArrangement = Arrangement.spacedBy(CompanionSpace.Sm),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                ConnectionStatusBadge(status)
                HeaderChip(
                    icon = "computer",
                    text = host.ifBlank { "Host" },
                    description = "Host: ${host.ifBlank { "none" }}. Switch host",
                    tag = "context.host",
                    onClick = onHost,
                    modifier = Modifier.weight(1f, fill = false),
                )
                if (agent != null) {
                    HeaderChip(
                        icon = "smart_toy",
                        text = agent,
                        description = "Agent: $agent. Switch agent",
                        tag = "context.agent",
                        onClick = onAgent,
                        enabled = agentEnabled,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                }
            }
        } else {
            FlowRow(
                Modifier.fillMaxWidth().testTag("header.context"),
                horizontalArrangement = Arrangement.spacedBy(CompanionSpace.Sm),
                verticalArrangement = Arrangement.Center,
            ) {
                ConnectionStatusBadge(status)
                HeaderChip(
                    icon = "computer",
                    text = host.ifBlank { "Host" },
                    description = "Host: ${host.ifBlank { "none" }}. Switch host",
                    tag = "context.host",
                    onClick = onHost,
                    chipModifier = Modifier.widthIn(max = 180.dp),
                )
                if (agent != null) {
                    HeaderChip(
                        icon = "smart_toy",
                        text = agent,
                        description = "Agent: $agent. Switch agent",
                        tag = "context.agent",
                        onClick = onAgent,
                        enabled = agentEnabled,
                        chipModifier = Modifier.widthIn(max = 180.dp),
                    )
                }
            }
        }
    }
}

@Composable
private fun ConnectionStatusBadge(status: ConnectionStatus) {
    Row(
        Modifier.heightIn(min = 48.dp).padding(end = CompanionSpace.Xs).testTag("header.status")
            .semantics(mergeDescendants = true) { contentDescription = "Connection: ${status.label}" },
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(CompanionSpace.Xs),
    ) {
        val dot = when (status) {
            ConnectionStatus.CONNECTED -> CompanionColor.Success
            ConnectionStatus.CONNECTING -> CompanionColor.Warn
            ConnectionStatus.OFFLINE -> CompanionColor.TextMute
            // Sample data: a hollow dot, so it never reads as a live connection.
            ConnectionStatus.SAMPLE -> androidx.compose.ui.graphics.Color.Transparent
        }
        val ringed = status == ConnectionStatus.OFFLINE || status == ConnectionStatus.SAMPLE
        Box(Modifier.size(8.dp).background(dot, CircleShape)
            .then(if (ringed) Modifier.border(1.dp, CompanionColor.LineStrong, CircleShape) else Modifier))
        Text(
            text = status.label,
            style = CompanionType.Caption,
            color = CompanionColor.TextDim,
            maxLines = 1,
            softWrap = false,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun HeaderChip(
    icon: String,
    text: String,
    description: String,
    tag: String,
    onClick: () -> Unit,
    enabled: Boolean = true,
    modifier: Modifier = Modifier,
    chipModifier: Modifier = Modifier,
) {
    val tokens = LocalCompanionTokens.current
    val shape = tokens.shapes.shape(tokens.shapes.pill)
    Box(
        modifier.heightIn(min = 48.dp).testTag(tag)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .semantics(mergeDescendants = true) { contentDescription = description },
        contentAlignment = Alignment.CenterStart,
    ) {
        Row(
            chipModifier.heightIn(min = 32.dp).clip(shape).background(CompanionColor.VoidElevated)
                .border(CompanionSpace.Hairline, CompanionColor.CardBorder, shape)
                .padding(start = CompanionSpace.Sm, end = CompanionSpace.Md, top = CompanionSpace.Xs, bottom = CompanionSpace.Xs),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(CompanionSpace.Xs),
        ) {
            MaterialSymbol(icon, if (enabled) CompanionColor.Text else CompanionColor.TextMute, size = 16.dp)
            Text(
                text = text,
                style = CompanionType.Caption,
                color = if (enabled) CompanionColor.Text else CompanionColor.TextMute,
                maxLines = 1,
                softWrap = false,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}
