package app.hermes.companion.design

import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.PathFillType
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.graphics.vector.rememberVectorPainter
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/** Every bundled symbol name, in source order. */
val symbolNames: List<String> = SymbolPaths.keys.toList()

private val vectors = HashMap<String, ImageVector>()

/** Directional symbols flip in right-to-left layouts. */
internal val mirroredSymbols = setOf("arrow_back", "chevron_right", "send", "reply", "turn_right")

/** Builds (once per name) the vector for an official SVG path on the 0 -960 960 960 viewport. */
internal fun symbolVector(name: String): ImageVector = synchronized(vectors) {
    vectors.getOrPut(name) {
        val nodes = PathParser().parsePathString(SymbolPaths.getValue(name)).toNodes()
        ImageVector.Builder(name, 24.dp, 24.dp, 960f, 960f, autoMirror = name in mirroredSymbols)
            .addGroup(translationY = 960f)
            .addPath(nodes, pathFillType = PathFillType.NonZero, fill = SolidColor(Color.Black))
            .clearGroup()
            .build()
    }
}

/** Official Material Symbols Outlined, optical size 24, weight 400, bundled Apache-2.0.
 * Drawn from vector paths (non-zero fill), so outlined glyphs keep their hollow interiors.
 * Parent controls own their accessible names; glyphs carry no semantics.
 */
@Composable
fun MaterialSymbol(name: String, color: Color = CompanionColor.TextDim, modifier: Modifier = Modifier,
    filled: Boolean = false, size: Dp = 24.dp) {
    val variant = if (filled && "${name}_filled" in SymbolPaths) "${name}_filled" else name
    val resolved = if (variant in SymbolPaths) variant else "help"
    Image(rememberVectorPainter(symbolVector(resolved)), contentDescription = null,
        modifier = modifier.size(size).clearAndSetSemantics { }, colorFilter = ColorFilter.tint(color))
}

@Composable
fun StudioSymbol(name: String, color: Color = CompanionColor.TextDim, modifier: Modifier = Modifier,
    filled: Boolean = false, size: Dp = 24.dp) = MaterialSymbol(name, color, modifier, filled, size)
