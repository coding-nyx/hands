package app.hermes.companion.design

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/** A titled group is the boundary between settings, never a card around a transcript. */
@Composable
fun GroupedSection(
    title: String,
    modifier: Modifier = Modifier,
    padded: Boolean = false,
    trailing: (@Composable () -> Unit)? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        SectionHeader(title, trailing = trailing)
        GroupSurface(padded = padded, content = content)
    }
}

/**
 * Horizontal inset of rows inside a group. Plated groups (Classic) inset rows from their border;
 * flat groups align rows with the section header and the page's own text instead.
 */
val LocalGroupRowInset = androidx.compose.runtime.compositionLocalOf { 16.dp }

@Composable
fun GroupSurface(modifier: Modifier = Modifier, padded: Boolean = false, content: @Composable ColumnScope.() -> Unit) {
    val tokens = LocalCompanionTokens.current
    val shape = tokens.shapes.shape(tokens.shapes.large)
    val chrome = Modifier.clip(shape).background(CompanionColor.VoidElevated).border(1.dp, CompanionColor.CardBorder, shape)
    androidx.compose.runtime.CompositionLocalProvider(LocalGroupRowInset provides CompanionSpace.Lg) {
        Column(modifier.fillMaxWidth().then(chrome)
            .then(if (padded) Modifier.padding(CompanionSpace.Lg) else Modifier),
            verticalArrangement = if (padded) Arrangement.spacedBy(CompanionSpace.Md) else Arrangement.Top,
            content = content)
    }
}

/** Label and supporting text stay together. A long value moves below them at large text. */
@Composable
fun PreferenceRow(
    title: String,
    summary: String? = null,
    modifier: Modifier = Modifier,
    value: String? = null,
    enabled: Boolean = true,
    onClick: (() -> Unit)? = null,
    leading: (@Composable () -> Unit)? = null,
    selected: Boolean = false,
    /** Draws a small spinner before [value] while it is still being worked out. */
    valueBusy: Boolean = false,
    showDivider: Boolean = true,
) {
    val large = LocalDensity.current.fontScale >= 1.5f
    Column(Modifier.fillMaxWidth()) {
        Row(modifier.fillMaxWidth().heightIn(min = 64.dp)
            .then(if (onClick != null) Modifier.clickable(enabled = enabled, role = Role.Button, onClick = onClick) else Modifier)
            .padding(horizontal = LocalGroupRowInset.current, vertical = CompanionSpace.Md),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(CompanionSpace.Md)) {
            leading?.invoke()
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(title, style = CompanionType.RowTitle, color = if (enabled) CompanionColor.Text else CompanionColor.TextMute,
                    maxLines = if (large) 3 else 2, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                if (!summary.isNullOrBlank()) Text(summary, style = CompanionType.Caption,
                    maxLines = if (large) 4 else 2, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                if (large && !value.isNullOrBlank()) Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(CompanionSpace.Sm)) {
                    if (valueBusy) androidx.compose.material3.CircularProgressIndicator(Modifier.size(12.dp), color = CompanionColor.TextDim, strokeWidth = 1.5.dp)
                    Text(value, style = CompanionType.Secondary, maxLines = 2, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                }
            }
            // Values stay on one line; a long one ends in an ellipsis instead of wrapping beside the title.
            if (!large && !value.isNullOrBlank()) Row(Modifier.widthIn(max = 132.dp), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(CompanionSpace.Sm)) {
                if (valueBusy) androidx.compose.material3.CircularProgressIndicator(Modifier.size(12.dp), color = CompanionColor.TextDim, strokeWidth = 1.5.dp)
                Text(value, style = CompanionType.Secondary, maxLines = 1, softWrap = false,
                    overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
            }
            if (onClick != null) ControlIcon(if (selected) ControlGlyph.CHECK else ControlGlyph.CHEVRON)
        }
        if (showDivider) HorizontalDivider(color = CompanionColor.Line)
    }
}

@Composable
fun PreferenceToggle(title: String, on: Boolean, onToggle: () -> Unit, modifier: Modifier = Modifier,
    summary: String? = null, enabled: Boolean = true, showDivider: Boolean = true) {
    Column(Modifier.fillMaxWidth()) {
        ToggleRow(title, on, onToggle, hint = summary, enabled = enabled, modifier = modifier.padding(horizontal = LocalGroupRowInset.current))
        if (showDivider) HorizontalDivider(color = CompanionColor.Line)
    }
}

/** Sheet headings always reserve a real target for close/back, including large text. */
@Composable
fun SheetHeading(title: String, onClose: () -> Unit, modifier: Modifier = Modifier, onBack: (() -> Unit)? = null, closeModifier: Modifier = Modifier) {
    val large = LocalDensity.current.fontScale >= 1.3f
    Row(modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(CompanionSpace.Sm)) {
        if (onBack != null) IconButton(onClick = onBack, modifier = Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp).semantics { contentDescription = "Back" }) { ControlIcon(ControlGlyph.BACK) }
        Text(title, style = CompanionType.TitleSmall, maxLines = if (large) 2 else 1,
            overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
        IconButton(onClick = onClose, modifier = closeModifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp).semantics { contentDescription = "Close" }) {
            androidx.compose.foundation.layout.Box(Modifier.size(24.dp), contentAlignment = Alignment.Center) {
                ControlIcon(ControlGlyph.CLOSE)
            }
        }
    }
}
