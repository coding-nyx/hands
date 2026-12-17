package app.hermes.companion.design

import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp

/** Chip label with its count, which appears only when there is something to count. */
fun filterChipLabel(label: String, count: Int?): String = if (count != null && count > 0) "$label $count" else label

/**
 * One row of roster filters (All, Unread 3, Rooms, Archived). Pass a count only for filters where
 * it matters (Unread); zero counts are never shown. [trailing] hosts a sort chip or similar.
 */
@Composable
fun FilterChipRow(
    options: List<Pair<String, Int?>>,
    selected: Int,
    onSelect: (Int) -> Unit,
    modifier: Modifier = Modifier,
    contentPadding: PaddingValues = PaddingValues(horizontal = CompanionSpace.Page),
    trailing: (@Composable () -> Unit)? = null,
) {
    Row(
        modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(contentPadding)
            .selectableGroup().testTag("filter.chips"),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        options.forEachIndexed { index, (label, count) ->
            FilterChip(filterChipLabel(label, count), index == selected, { onSelect(index) },
                Modifier.testTag("filter.chip.$index"), role = Role.Tab)
        }
        trailing?.invoke()
    }
}

/**
 * A 32dp pill inside a 48dp target. Selected is ink; others are tonal. [trailingSymbol] marks a
 * chip that opens a menu (for example "Sort: Recent" with expand_more).
 */
@Composable
fun FilterChip(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    trailingSymbol: String? = null,
    role: Role = Role.Button,
) {
    val tokens = LocalCompanionTokens.current
    val palette = tokens.colors
    val fill = if (selected) palette.ink else palette.surfaceMuted
    val content = if (selected) palette.onInk else palette.textPrimary
    Box(
        modifier.heightIn(min = 48.dp).selectable(selected = selected, role = role, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Row(
            Modifier.heightIn(min = 32.dp).clip(tokens.shapes.shape(tokens.shapes.pill)).background(fill)
                .padding(start = CompanionSpace.Md, end = if (trailingSymbol != null) CompanionSpace.Sm else CompanionSpace.Md,
                    top = CompanionSpace.Xs, bottom = CompanionSpace.Xs),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(CompanionSpace.Xs),
        ) {
            Text(label, style = CompanionType.Label.copy(color = content), maxLines = 1, softWrap = false,
                overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
            if (trailingSymbol != null) MaterialSymbol(trailingSymbol, content, size = 18.dp)
        }
    }
}
