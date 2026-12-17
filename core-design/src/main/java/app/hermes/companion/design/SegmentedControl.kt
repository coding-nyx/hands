package app.hermes.companion.design

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.layout.positionInParent
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.CollectionInfo
import androidx.compose.ui.semantics.CollectionItemInfo
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.collectionInfo
import androidx.compose.ui.semantics.collectionItemInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

/**
 * A choice among a few peers (Connect runtime, Hands tabs): a tonal track with the selected
 * segment raised. No radio dots. At 1.3x text and above it becomes a vertical list with a
 * trailing check, so long labels never wrap mid-word; navigation passes [stackAtLargeText] false
 * to stay one row that scrolls sideways and keeps the selected segment in view.
 */
@Composable
fun SegmentedControl(
    options: List<String>,
    selected: Int,
    onSelect: (Int) -> Unit,
    modifier: Modifier = Modifier,
    /** Semantics role of each option; tabs pass [Role.Tab]. */
    role: Role = Role.RadioButton,
    stackAtLargeText: Boolean = true,
    enabled: Boolean = true,
    /** Stable per-option test tags; defaults to `segmented.<index>`. */
    optionTags: List<String>? = null,
) {
    val tokens = LocalCompanionTokens.current
    val palette = tokens.colors
    val track = tokens.shapes.shape(tokens.shapes.medium)
    val segment = tokens.shapes.shape(tokens.shapes.small)
    val large = LocalDensity.current.fontScale >= 1.3f
    val stacked = large && stackAtLargeText
    // Tabs announce their place ("tab 2 of 4"): the track is a one-row collection of its options.
    val tabs = role == Role.Tab
    val base = modifier.fillMaxWidth().clip(track).background(palette.surfaceMuted)
        .border(CompanionSpace.Hairline, palette.border, track).padding(4.dp)
        .selectableGroup()
        .then(if (tabs) Modifier.semantics {
            collectionInfo = if (stacked) CollectionInfo(options.size, 1) else CollectionInfo(1, options.size)
        } else Modifier)
        .testTag("segmented")
    @Composable
    fun Label(text: String, on: Boolean, modifier: Modifier) = Text(text, modifier = modifier,
        style = CompanionType.Label.copy(color = if (on) palette.textPrimary else palette.textSecondary,
            fontWeight = if (on) FontWeight.SemiBold else FontWeight.Medium),
        textAlign = if (stacked) TextAlign.Start else TextAlign.Center,
        maxLines = if (stacked) 2 else 1, softWrap = stacked, overflow = TextOverflow.Ellipsis)

    fun Modifier.option(index: Int, on: Boolean) = this
        .heightIn(min = 48.dp)
        .clip(segment)
        .then(if (on) Modifier.background(palette.surface).border(1.dp, palette.border, segment) else Modifier)
        .selectable(selected = on, enabled = enabled, role = role, onClick = { onSelect(index) })
        .then(if (tabs) Modifier.semantics {
            collectionItemInfo = if (stacked) CollectionItemInfo(index, 1, 0, 1) else CollectionItemInfo(0, 1, index, 1)
        } else Modifier)
        .testTag(optionTags?.getOrNull(index) ?: "segmented.$index")

    if (stacked) {
        Column(base, verticalArrangement = Arrangement.spacedBy(2.dp)) {
            options.forEachIndexed { index, text ->
                val on = index == selected
                Row(Modifier.fillMaxWidth().option(index, on).padding(horizontal = CompanionSpace.Md, vertical = CompanionSpace.Sm),
                    verticalAlignment = Alignment.CenterVertically) {
                    Label(text, on, Modifier.weight(1f))
                    if (on) MaterialSymbol("check", palette.textPrimary, size = 20.dp)
                }
            }
        }
    } else if (large) {
        // One sideways-scrolling row: segments size to their labels instead of sharing the width.
        // The selected segment is centred once measured, so its neighbours show on both sides.
        val scroll = rememberScrollState()
        var viewport by remember { mutableIntStateOf(0) }
        val spans = remember(options.size) { mutableStateMapOf<Int, IntRange>() }
        val span = spans[selected]
        LaunchedEffect(selected, viewport, span) {
            if (span == null || viewport == 0) return@LaunchedEffect
            scroll.animateScrollTo(((span.first + span.last) / 2 - viewport / 2).coerceIn(0, scroll.maxValue))
        }
        Row(base.onSizeChanged { viewport = it.width }.horizontalScroll(scroll)) {
            options.forEachIndexed { index, text ->
                val on = index == selected
                Box(Modifier.onGloballyPositioned {
                    val x = it.positionInParent().x.toInt()
                    val range = x..(x + it.size.width)
                    if (spans[index] != range) spans[index] = range  // write only on change: no recomposition per frame
                }
                    .option(index, on).padding(horizontal = 16.dp),
                    contentAlignment = Alignment.Center) {
                    Label(text, on, Modifier)
                }
            }
        }
    } else {
        Row(base) {
            options.forEachIndexed { index, text ->
                val on = index == selected
                Box(Modifier.weight(1f).option(index, on).padding(horizontal = 8.dp), contentAlignment = Alignment.Center) {
                    Label(text, on, Modifier)
                }
            }
        }
    }
}
