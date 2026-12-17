package app.hermes.companion.design

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.layout.Box

/**
 * Every empty list says what it is and offers the next step. Sits in the upper third of a bounded
 * area (or 48dp down inside unbounded scrolling content). Omit [action] when there is nothing to do.
 */
@Composable
fun EmptyState(
    symbol: String,
    title: String,
    body: String,
    action: String?,
    onAction: (() -> Unit)?,
    modifier: Modifier = Modifier,
) {
    BoxWithConstraints(modifier.fillMaxWidth().testTag("empty.state")) {
        val top = if (constraints.hasBoundedHeight) (maxHeight * 0.22f).coerceAtLeast(24.dp) else 48.dp
        Column(
            Modifier.fillMaxWidth().padding(top = top, start = 40.dp, end = 40.dp, bottom = 24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Box(Modifier.size(64.dp).background(CompanionColor.VoidSurface, CircleShape), contentAlignment = Alignment.Center) {
                MaterialSymbol(symbol, CompanionColor.TextDim, size = 32.dp)
            }
            Spacer(Modifier.height(16.dp))
            Text(title, style = CompanionType.TitleSmall, textAlign = TextAlign.Center,
                modifier = Modifier.semantics { heading() })
            Spacer(Modifier.height(CompanionSpace.Sm))
            Text(body, style = CompanionType.Secondary, textAlign = TextAlign.Center, modifier = Modifier.widthIn(max = 280.dp))
            if (action != null && onAction != null) {
                Spacer(Modifier.height(20.dp))
                ActionButton(action, onAction, kind = ActionKind.PRIMARY, modifier = Modifier.testTag("empty.action"))
            }
        }
    }
}
