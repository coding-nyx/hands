package app.hermes.hands.ui

import android.content.ClipData
import android.content.ClipboardManager
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.IconButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.RadioButtonDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.dp
import app.hermes.companion.design.ActionButton
import app.hermes.companion.design.ActionKind
import app.hermes.companion.design.CompanionColor
import app.hermes.companion.design.CompanionSpace
import app.hermes.companion.design.CompanionType
import app.hermes.companion.design.LocalCompanionTokens
import app.hermes.companion.design.LocalGroupRowInset
import app.hermes.companion.design.MaterialSymbol

/** Large text moves trailing controls under their labels instead of squeezing them. */
@Composable
internal fun largeText() = LocalDensity.current.fontScale >= 1.5f

/**
 * One option in a single-choice list. The accent marks the selection. Control pages lead with
 * the radio; settings forms put it at the end of the row.
 */
@Composable
fun ChoiceRow(
    title: String,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    detail: String? = null,
    trailingRadio: Boolean = false,
) {
    val tokens = LocalCompanionTokens.current
    @Composable fun Radio() = RadioButton(
        selected, null,
        colors = RadioButtonDefaults.colors(selectedColor = CompanionColor.Accent, unselectedColor = CompanionColor.LineStrong),
    )
    Row(
        modifier
            .fillMaxWidth()
            .heightIn(min = 56.dp)
            .clip(tokens.shapes.shape(tokens.shapes.small))
            .selectable(selected = selected, role = Role.RadioButton, onClick = onClick)
            .padding(horizontal = LocalGroupRowInset.current, vertical = CompanionSpace.Md),
        horizontalArrangement = Arrangement.spacedBy(CompanionSpace.Md),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (!trailingRadio) Radio()
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(title, style = CompanionType.RowTitle)
            if (!detail.isNullOrBlank()) Text(detail, style = CompanionType.Secondary)
        }
        if (trailingRadio) Radio()
    }
}

/** A permission or setup item: symbol, name, one line of purpose and a trailing action or state. */
@Composable
fun PermissionRow(
    symbol: String,
    title: String,
    description: String,
    modifier: Modifier = Modifier,
    trailing: @Composable () -> Unit,
) {
    val large = largeText()
    Column(modifier.fillMaxWidth().padding(vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(
            Modifier.fillMaxWidth().heightIn(min = 48.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            MaterialSymbol(symbol, CompanionColor.TextDim, size = 24.dp)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(title, style = CompanionType.RowTitle)
                if (description.isNotBlank()) Text(description, style = CompanionType.Secondary)
            }
            if (!large) trailing()
        }
        if (large) Box(Modifier.padding(start = 36.dp)) { trailing() }
    }
}

/** "Allowed" plus a check; tapping it opens the matching Android setting when one exists. */
@Composable
fun AllowedState(modifier: Modifier = Modifier, onManage: (() -> Unit)? = null) {
    Row(
        modifier
            .heightIn(min = 48.dp)
            .then(if (onManage != null) Modifier.clickable(onClickLabel = "Manage", role = Role.Button, onClick = onManage) else Modifier)
            .padding(horizontal = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Text("Allowed", style = CompanionType.Meta)
        MaterialSymbol("check", CompanionColor.TextDim, size = 18.dp)
    }
}

/** Hairline between rows of a group, inset to the text column after a 24dp symbol. */
@Composable
fun RowDivider(inset: Boolean = true) {
    HorizontalDivider(Modifier.padding(start = if (inset) 36.dp else 0.dp), color = CompanionColor.Line)
}

/** A quiet plate for codes, commands and requester details. Never nested inside another plate. */
@Composable
fun InsetWell(modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) {
    val tokens = LocalCompanionTokens.current
    Column(
        modifier.fillMaxWidth()
            .clip(tokens.shapes.shape(tokens.shapes.medium))
            .background(CompanionColor.VoidSurface)
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
        content = content,
    )
}

/** Opaque surface for dialogs, so content is legible over the scrim. */
@Composable
fun ModalSurface(modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) {
    val tokens = LocalCompanionTokens.current
    val shape = tokens.shapes.shape(tokens.shapes.large)
    Column(
        modifier.clip(shape)
            .background(CompanionColor.VoidElevated)
            .border(1.dp, CompanionColor.Line, shape)
            .padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(CompanionSpace.Md),
        content = content,
    )
}

/** A warning sentence with one action under it; the action keeps a real button and test tag. */
@Composable
fun NoticeRow(text: String, actionLabel: String, onAction: () -> Unit, actionModifier: Modifier = Modifier) {
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(text, style = CompanionType.Secondary.copy(color = CompanionColor.Warn))
        ActionButton(actionLabel, onAction, actionModifier, ActionKind.SECONDARY)
    }
}

/**
 * A selectable mono value with a trailing copy button. Addresses stay on one line and scroll
 * sideways rather than breaking mid-number; grouped values ([singleLine] false) wrap at spaces.
 */
@Composable
fun CopyableValue(
    value: String,
    clipLabel: String,
    description: String,
    modifier: Modifier = Modifier,
    style: TextStyle = CompanionType.Mono,
    /** What lands on the clipboard; grouped display text copies the raw value. */
    copyValue: String = value,
    onCopy: (() -> Unit)? = null,
    singleLine: Boolean = true,
) {
    val context = LocalContext.current
    Row(modifier.fillMaxWidth().heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
        // The weighted box owns the width, so a long address scrolls inside it and the copy button stays put.
        Box(Modifier.weight(1f).padding(vertical = 4.dp)
            .then(if (singleLine) Modifier.horizontalScroll(rememberScrollState()) else Modifier)) {
            SelectionContainer { Text(value, style = style, maxLines = if (singleLine) 1 else Int.MAX_VALUE, softWrap = !singleLine) }
        }
        IconButton(
            onClick = {
                if (onCopy != null) onCopy()
                else context.getSystemService(ClipboardManager::class.java)
                    .setPrimaryClip(ClipData.newPlainText(clipLabel, copyValue))
            },
            modifier = Modifier.size(48.dp).semantics { contentDescription = description },
        ) { MaterialSymbol("content_copy", CompanionColor.TextDim, size = 20.dp) }
    }
}

/** Content block inset inside a mixed (unpadded) GroupSurface card, aligned to PreferenceRow. */
@Composable
fun GroupBody(
    modifier: Modifier = Modifier,
    verticalSpacing: androidx.compose.ui.unit.Dp = CompanionSpace.Md,
    content: @Composable ColumnScope.() -> Unit,
) {
    Column(
        modifier
            .fillMaxWidth()
            .padding(horizontal = LocalGroupRowInset.current, vertical = CompanionSpace.Lg),
        verticalArrangement = Arrangement.spacedBy(verticalSpacing),
        content = content,
    )
}

/** Fallback detail that tells same-named agents apart without truncating their ids. */
fun agentEnding(id: String): String = "Agent ending ${id.takeLast(4).uppercase()}"
