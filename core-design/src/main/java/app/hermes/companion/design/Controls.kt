package app.hermes.companion.design

import androidx.compose.foundation.Canvas
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.runtime.Immutable
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.Role
import androidx.compose.foundation.selection.toggleable
import androidx.compose.ui.draw.drawBehind
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.Box
import androidx.compose.ui.text.TextStyle
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.draw.clip
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/**
 * Visual weight of an [ActionButton]. One PRIMARY per region; SECONDARY for every other button;
 * TERTIARY for low-weight text actions; DANGER for stop/remove/revoke. DANGER_CONFIRM is only the
 * confirm button of an irreversible dialog (and End call in voice).
 */
enum class ActionKind {
    PRIMARY, SECONDARY, TERTIARY, DANGER, DANGER_CONFIRM;

    companion object {
        @Deprecated("Use SECONDARY", ReplaceWith("ActionKind.SECONDARY"))
        val GHOST: ActionKind = SECONDARY
    }
}

/** Centers text inside the action's touch target instead of using text as a 48dp spacer. */
@Composable
fun ActionText(
    text: String,
    modifier: Modifier = Modifier,
    style: TextStyle = CompanionType.Label,
    maxLines: Int = Int.MAX_VALUE,
    softWrap: Boolean = true,
    overflow: TextOverflow = TextOverflow.Ellipsis,
) {
    Box(modifier.sizeIn(minWidth = CompanionSpace.Touch, minHeight = CompanionSpace.Touch), contentAlignment = Alignment.Center) {
        Text(text, style = style, maxLines = maxLines, softWrap = softWrap, overflow = overflow)
    }
}

/**
 * Shared action with a 48dp target, a centred wrapping label and an explicit busy state.
 * Disabled keeps the shape with a tonal fill; it never becomes an outline.
 */
@Composable
fun ActionButton(
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    kind: ActionKind = ActionKind.SECONDARY,
    enabled: Boolean = true,
    busy: Boolean = false,
    /** Label while busy; null keeps [label]. */
    busyLabel: String? = null,
) {
    val tokens = LocalCompanionTokens.current
    val palette = tokens.colors
    val large = androidx.compose.ui.platform.LocalDensity.current.fontScale >= 1.3f
    val active = enabled && !busy
    var focused by remember { mutableStateOf(false) }
    val style = actionStyle(kind, enabled, palette)
    val shape = tokens.shapes.shape(tokens.shapes.medium)
    val outline = when {
        focused -> BorderStroke(2.dp, palette.focus)
        else -> style.border
    }
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Center,
        modifier = modifier
            .clip(shape)
            .background(style.fill)
            .then(if (outline != null) Modifier.border(outline, shape) else Modifier)
            .onFocusChanged { focused = it.isFocused }
            .defaultMinSize(minWidth = 48.dp, minHeight = 48.dp)
            .clickable(enabled = active, role = Role.Button, onClick = onClick)
            .padding(horizontal = if (kind == ActionKind.TERTIARY) CompanionSpace.Sm else CompanionSpace.Lg, vertical = CompanionSpace.Md),
    ) {
        if (busy) {
            // Drawn in the label colour: a signal block would vanish on an accent-filled button.
            androidx.compose.material3.CircularProgressIndicator(Modifier.size(16.dp), color = style.content, strokeWidth = 2.dp)
            Spacer(Modifier.width(CompanionSpace.Sm))
        }
        Text(
            text = if (busy) busyLabel ?: label else label,
            style = CompanionType.Button.copy(color = style.content),
            textAlign = TextAlign.Center,
            maxLines = if (large) 2 else 1,
            softWrap = large,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/** Resolved colours for one [ActionKind]; exposed for components that draw their own action chrome. */
@Immutable
data class ActionStyle(val fill: Color, val content: Color, val border: BorderStroke?)

fun actionStyle(kind: ActionKind, enabled: Boolean, palette: CompanionPalette): ActionStyle {
    if (!enabled) {
        val fill = if (kind == ActionKind.TERTIARY) Color.Transparent else palette.surfaceMuted
        return ActionStyle(fill, palette.textTertiary, null)
    }
    return when (kind) {
        ActionKind.PRIMARY -> ActionStyle(palette.action, palette.onAction, null)
        ActionKind.SECONDARY -> ActionStyle(palette.surfaceMuted, palette.textPrimary, null)
        ActionKind.TERTIARY -> ActionStyle(Color.Transparent, palette.textPrimary, null)
        ActionKind.DANGER -> ActionStyle(Color.Transparent, palette.danger, BorderStroke(1.dp, palette.danger.copy(alpha = .4f)))
        ActionKind.DANGER_CONFIRM -> ActionStyle(palette.danger, palette.onDanger, null)
    }
}

/** Shared section label with optional trailing actions. */
@Composable
fun SectionHeader(
    title: String,
    modifier: Modifier = Modifier,
    trailing: (@Composable () -> Unit)? = null,
) {
    val large = androidx.compose.ui.platform.LocalDensity.current.fontScale >= 1.3f
    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(vertical = CompanionSpace.Xs),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(CompanionSpace.Sm),
    ) {
        Text(
            text = title,
            style = CompanionType.Meta,
            maxLines = if (large) 2 else 1,
            softWrap = large,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        trailing?.invoke()
    }
}

/** Weighted label/value row; values use the brighter text color. */
@Composable
fun KeyValueRow(label: String, value: String, modifier: Modifier = Modifier, valueColor: Color = CompanionColor.Text) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(vertical = CompanionSpace.Xs),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = label,
            style = CompanionType.Caption,
            maxLines = 3,
            modifier = Modifier.weight(0.36f),
        )
        Text(
            text = value,
            style = CompanionType.Caption.copy(color = valueColor),
            maxLines = 4,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(0.64f),
        )
    }
}

/** Accessible switch row with a shared label and optional helper text. */
@Composable
fun ToggleRow(
    label: String,
    on: Boolean,
    onToggle: () -> Unit,
    modifier: Modifier = Modifier,
    hint: String? = null,
    enabled: Boolean = true,
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = 72.dp)
            .toggleable(value = on, enabled = enabled, role = Role.Switch, onValueChange = { onToggle() })
            .padding(vertical = 16.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(
                text = label,
                style = CompanionType.RowTitle,
            )
            if (!hint.isNullOrBlank()) {
                Spacer(Modifier.height(4.dp))
                Text(text = hint, style = CompanionType.Caption)
            }
        }
        Spacer(Modifier.width(CompanionSpace.Md))
        androidx.compose.material3.Switch(checked = on, onCheckedChange = null, enabled = enabled)
    }
}

/**
 * Error / warning banner under the header, with optional actions and wrapping text.
 * Every tab that has no error slot of its own renders host failures here instead of swallowing them.
 */
@Composable
fun StatusStrip(
    text: String,
    modifier: Modifier = Modifier,
    tone: Color = CompanionColor.Danger,
    actionLabel: String? = null,
    onAction: (() -> Unit)? = null,
    secondaryActionLabel: String? = null,
    onSecondaryAction: (() -> Unit)? = null,
) {
    val tokens = LocalCompanionTokens.current
    val shape = tokens.shapes.shape(tokens.shapes.medium)
    val container = Modifier
        .clip(shape)
        .background(CompanionColor.SurfaceElevated)
        .border(CompanionSpace.Hairline, tone.copy(alpha = 0.4f), shape)
    // Two actions get their own line so long notices and large text can reflow.
    if (secondaryActionLabel != null && onSecondaryAction != null) {
        Column(modifier.fillMaxWidth().then(container)
            .padding(horizontal = CompanionSpace.Lg, vertical = CompanionSpace.Md),
            verticalArrangement = Arrangement.spacedBy(CompanionSpace.Xs)) {
            Text(text, style = CompanionType.Caption.copy(color = tone))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(CompanionSpace.Md)) {
                if (actionLabel != null && onAction != null) {
                    StatusStripAction(actionLabel, onAction, Modifier.weight(1f))
                }
                StatusStripAction(secondaryActionLabel, onSecondaryAction, Modifier.weight(1f))
            }
        }
        return
    }
    Row(
        modifier = modifier
            .fillMaxWidth()
            .then(container)
            .padding(horizontal = CompanionSpace.Lg, vertical = CompanionSpace.Sm),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(CompanionSpace.Md),
    ) {
        Text(
            text = text,
            style = CompanionType.Caption.copy(color = tone),
            modifier = Modifier.weight(1f),
        )
        if (actionLabel != null && onAction != null) {
            StatusStripAction(actionLabel, onAction)
        }
    }
}

@Composable
private fun StatusStripAction(label: String, onClick: () -> Unit, modifier: Modifier = Modifier) {
    Box(
        modifier = modifier
            .sizeIn(minWidth = 48.dp, minHeight = 48.dp)
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = CompanionSpace.Sm),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            style = CompanionType.Label.copy(color = CompanionColor.Text),
            maxLines = 1,
            softWrap = false,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/**
 * Full-body pane while the operator connection is being rebuilt (host switch, reconnect with creds).
 * Replaces the stale tab content so the previous host's threads are never shown under a new host name.
 */
@Composable
fun SwitchingPane(
    hostName: String,
    origin: String,
    modifier: Modifier = Modifier,
    label: String = hostName.ifBlank { origin.substringAfter("://") }
        .let { if (it.isBlank()) "Connecting…" else "Switching to $it…" },
) {
    Column(
        modifier = modifier
            .fillMaxSize()
            .background(CompanionColor.Void)
            .testTag("shell.switching"),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        RobotMark(size = 44.dp, awake = true)
        FetchPane(
            label = label,
            hint = null,
            scanning = true,
        )
    }
}

/**
 * Hermes Deck emblem: tactile console plate with grounded lower rail, two message slots,
 * and a burnt-orange signal key matching the launcher and splash vectors.
 */
@Composable
fun DeckMark(
    modifier: Modifier = Modifier,
    size: Dp = 44.dp,
    awake: Boolean = true,
    color: Color = CompanionColor.Ink,
) {
    val slot = CompanionColor.OnInk
    val signal = if (awake) CompanionColor.Signal else slot.copy(alpha = 0.45f)
    Canvas(modifier.size(size).semantics { contentDescription = "Hermes Deck logo" }) {
        val w = this.size.width
        val h = this.size.height
        // Main deck plate
        drawRoundRect(
            color = color,
            topLeft = Offset(w * 0.06f, h * 0.08f),
            size = Size(w * 0.88f, h * 0.68f),
            cornerRadius = CornerRadius(w * 0.15f),
        )
        // Lower grounded deck rail
        drawRoundRect(
            color = color,
            topLeft = Offset(w * 0.14f, h * 0.82f),
            size = Size(w * 0.72f, h * 0.11f),
            cornerRadius = CornerRadius(w * 0.055f),
        )
        // Console bars
        drawRoundRect(
            color = slot,
            topLeft = Offset(w * 0.19f, h * 0.25f),
            size = Size(w * 0.34f, h * 0.11f),
            cornerRadius = CornerRadius(w * 0.05f),
        )
        drawRoundRect(
            color = slot,
            topLeft = Offset(w * 0.19f, h * 0.47f),
            size = Size(w * 0.45f, h * 0.11f),
            cornerRadius = CornerRadius(w * 0.05f),
        )
        // Signal keycap
        drawRoundRect(
            color = signal,
            topLeft = Offset(w * 0.64f, h * 0.25f),
            size = Size(w * 0.18f, h * 0.18f),
            cornerRadius = CornerRadius(w * 0.055f),
        )
    }
}

/**
 * Brand mark wrapper: renders [DeckMark] on the default Hermes Deck palette and preserves the
 * signal-era robot silhouette when the token set requests [BrandSignature.SIGNAL].
 */
@Composable
fun RobotMark(modifier: Modifier = Modifier, size: Dp = 56.dp, awake: Boolean = true, color: Color = CompanionColor.Ink) {
    if (LocalCompanionTokens.current.brandSignature != BrandSignature.SIGNAL) {
        DeckMark(modifier = modifier, size = size, awake = awake, color = color)
        return
    }
    val eye = if (awake) color else CompanionColor.TextMute
    Canvas(modifier.size(size).semantics { contentDescription = "Hermes Deck logo" }) {
        val w = this.size.width
        val h = this.size.height
        val stroke = Stroke(width = w * 0.045f)
        // Antenna
        drawLine(color, Offset(w * 0.5f, h * 0.06f), Offset(w * 0.5f, h * 0.2f), strokeWidth = stroke.width)
        drawCircle(color, radius = w * 0.045f, center = Offset(w * 0.5f, h * 0.06f))
        // Head
        drawRoundRect(
            color = color,
            topLeft = Offset(w * 0.14f, h * 0.2f),
            size = Size(w * 0.72f, h * 0.66f),
            cornerRadius = CornerRadius(w * 0.12f),
            style = stroke,
        )
        // Ears
        drawRect(color, Offset(w * 0.04f, h * 0.44f), Size(w * 0.1f, h * 0.18f), style = stroke)
        drawRect(color, Offset(w * 0.86f, h * 0.44f), Size(w * 0.1f, h * 0.18f), style = stroke)
        // Eyes
        drawRoundRect(eye, Offset(w * 0.28f, h * 0.4f), Size(w * 0.14f, h * 0.16f), CornerRadius(w * 0.02f))
        drawRoundRect(eye, Offset(w * 0.58f, h * 0.4f), Size(w * 0.14f, h * 0.16f), CornerRadius(w * 0.02f))
        // Mouth
        drawLine(color, Offset(w * 0.34f, h * 0.7f), Offset(w * 0.66f, h * 0.7f), strokeWidth = stroke.width)
        drawLine(color, Offset(w * 0.44f, h * 0.7f), Offset(w * 0.44f, h * 0.76f), strokeWidth = stroke.width)
        drawLine(color, Offset(w * 0.56f, h * 0.7f), Offset(w * 0.56f, h * 0.76f), strokeWidth = stroke.width)
    }
}
