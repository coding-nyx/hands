package app.hermes.companion.design

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.getValue
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp

@Composable
fun Hairline(modifier: Modifier = Modifier) {
    HorizontalDivider(
        modifier = modifier,
        thickness = CompanionSpace.Hairline,
        color = CompanionColor.Line,
    )
}

@Composable
fun ProfileGlyph(
    code: String,
    selected: Boolean,
    modifier: Modifier = Modifier,
    onClick: (() -> Unit)? = null,
) {
    val fg = if (selected) CompanionColor.Ink else CompanionColor.TextMute
    Box(
        modifier = modifier
            .size(if (onClick != null) 48.dp else 40.dp)
            .background(if (selected) CompanionColor.VoidSurface else CompanionColor.VoidSurface, androidx.compose.foundation.shape.CircleShape)
            .then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier),
        contentAlignment = Alignment.Center,
    ) {
        Text(text = code, style = CompanionType.Caption.copy(color = fg))
    }
}

@Composable
fun HudDot(label: String, on: Boolean, degraded: Boolean = false, modifier: Modifier = Modifier) {
    val color = when {
        degraded -> CompanionColor.Warn
        on -> CompanionColor.Success
        else -> CompanionColor.TextMute
    }
    Row(modifier, verticalAlignment = Alignment.CenterVertically) {
        if (on || degraded) {
            MaterialSymbol(if (degraded) "warning" else "check_circle", color = color, size = 16.dp)
            Spacer(Modifier.width(CompanionSpace.Xs))
        }
        Text(text = label, style = CompanionType.Caption.copy(color = color), maxLines = 1, softWrap = false,
            overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
    }
}

@Composable
fun MachineChip(label: String, modifier: Modifier = Modifier) {
    Text(
        text = label,
        style = CompanionType.Caption.copy(color = CompanionColor.TextDim),
        maxLines = 1,
        softWrap = false,
        overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
        modifier = modifier
            .padding(horizontal = CompanionSpace.Xs, vertical = 2.dp),
    )
}

@Composable
fun SignalRow(label: String, value: String, modifier: Modifier = Modifier) {
    Row(modifier = modifier, verticalAlignment = Alignment.CenterVertically) {
        Text(text = label, style = CompanionType.Caption, maxLines = 1, softWrap = false,
            overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
        Spacer(Modifier.width(CompanionSpace.Sm))
        Text(text = value, style = CompanionType.Caption.copy(color = CompanionColor.Text), maxLines = 1,
            softWrap = false, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f, fill = false))
    }
}

/** First user-perceived character of [name], uppercased for an avatar initial. */
internal fun avatarInitial(name: String): String {
    val text = name.trim()
    if (text.isEmpty()) return "?"
    val it = java.text.BreakIterator.getCharacterInstance().apply { setText(text) }
    return text.substring(0, it.next().coerceAtLeast(1)).uppercase()
}

/**
 * A bot, client or room avatar: a circle in the id's identity tint with the name's initial.
 * Tints come from [identityIndex] on the stable [id], so renames keep their colour. Groups always
 * use the stone tint and the groups symbol. Decorative: the parent row owns the spoken name.
 * Sizes: 40dp rosters, 28dp chat header, 20dp speaker lines, 24dp room stack with [ringed].
 */
@Composable
fun IdentityAvatar(id: String, name: String, modifier: Modifier = Modifier, size: Dp = 40.dp,
    group: Boolean = false, ringed: Boolean = false) {
    val palette = LocalCompanionTokens.current.colors
    val tint = palette.identity[if (group) IdentityGroupTint else identityIndex(id)]
    val density = LocalDensity.current
    Box(
        modifier
            .size(size)
            .then(if (ringed) Modifier.border(2.dp, palette.background, CircleShape) else Modifier)
            .padding(if (ringed) 2.dp else 0.dp)
            .background(tint.container, CircleShape)
            .clearAndSetSemantics { }
            .testTag("avatar"),
        contentAlignment = Alignment.Center,
    ) {
        if (group) {
            MaterialSymbol("groups", tint.content, size = size * 0.5f)
        } else {
            // Fixed to the avatar's size: initials must not grow out of their circle at large text.
            val textSize = with(density) { (size * 0.42f).toSp() }
            Text(avatarInitial(name), color = tint.content, maxLines = 1,
                style = CompanionType.BodyEmphasis.copy(fontSize = textSize, lineHeight = textSize))
        }
    }
}

/** Tone of a [StatusChip]'s dot; LIVE also tints the chip (an agent is in control). */
enum class StatusTone { IDLE, READY, LIVE, CAUTION }

/** One sentence-case status word in a pill with a dot. Show each state once per screen. */
@Composable
fun StatusChip(text: String, tone: StatusTone, modifier: Modifier = Modifier) {
    val palette = LocalCompanionTokens.current.colors
    val shapes = LocalCompanionTokens.current.shapes
    val fill = if (tone == StatusTone.LIVE) palette.accentContainer else palette.surface
    val border = if (tone == StatusTone.LIVE) palette.accent.copy(alpha = 0.35f) else palette.border
    val dot = when (tone) {
        StatusTone.IDLE -> Color.Transparent
        StatusTone.READY -> palette.success
        StatusTone.LIVE -> palette.accent
        StatusTone.CAUTION -> palette.warning
    }
    Row(
        modifier
            .heightIn(min = 28.dp)
            .clip(shapes.shape(shapes.pill))
            .background(fill)
            .border(1.dp, border, shapes.shape(shapes.pill))
            .padding(horizontal = CompanionSpace.Md, vertical = CompanionSpace.Xs)
            .semantics(mergeDescendants = true) { contentDescription = "Status: $text" }
            .testTag("status.chip"),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(CompanionSpace.Sm),
    ) {
        Box(Modifier.size(8.dp).background(dot, CircleShape)
            .then(if (tone == StatusTone.IDLE) Modifier.border(1.dp, palette.textTertiary, CircleShape) else Modifier))
        Text(text, style = CompanionType.Caption.copy(color = palette.textPrimary, fontWeight = FontWeight.Medium),
            maxLines = 1, softWrap = false, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
    }
}

/**
 * A 1dp line at the top edge of a scrolling surface, shown only once content has scrolled under
 * the header (`listState.canScrollBackward` or `scrollState.value > 0`). Always takes its 1dp, so
 * showing it never shifts the content.
 */
@Composable
fun TopScrollEdge(visible: Boolean, modifier: Modifier = Modifier) {
    val alpha by animateFloatAsState(if (visible) 1f else 0f, tween(CompanionMotion.SnapMs), label = "scrollEdge")
    Box(modifier.fillMaxWidth().height(CompanionSpace.Hairline).graphicsLayer { this.alpha = alpha }
        .background(CompanionColor.Line).testTag("scroll.edge"))
}
