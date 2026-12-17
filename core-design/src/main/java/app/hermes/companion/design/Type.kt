@file:OptIn(androidx.compose.ui.text.ExperimentalTextApi::class)

package app.hermes.companion.design

import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.font.FontVariation
import androidx.compose.ui.unit.sp

/** Unmodified OFL font files retain their original names and internal name tables. */
internal val Geist = FontFamily(Font(R.font.geist, weight = FontWeight.Normal, variationSettings = FontVariation.Settings(FontVariation.weight(400))), Font(R.font.geist, weight = FontWeight.Medium, variationSettings = FontVariation.Settings(FontVariation.weight(500))), Font(R.font.geist, weight = FontWeight.SemiBold, variationSettings = FontVariation.Settings(FontVariation.weight(600))), Font(R.font.geist, weight = FontWeight.Bold, variationSettings = FontVariation.Settings(FontVariation.weight(700))))
internal val GeistMono = FontFamily(Font(R.font.geist_mono, weight = FontWeight.Normal, variationSettings = FontVariation.Settings(FontVariation.weight(400))), Font(R.font.geist_mono, weight = FontWeight.Medium, variationSettings = FontVariation.Settings(FontVariation.weight(500))))

@Immutable
data class CompanionTypographyTokens(
    val display: TextStyle = role(28, 34, FontWeight.SemiBold).copy(letterSpacing = (-.7).sp),
    val title: TextStyle = role(21, 26, FontWeight.SemiBold).copy(letterSpacing = (-.3).sp),
    val titleSmall: TextStyle = role(17, 22, FontWeight.SemiBold),
    val body: TextStyle = role(15, 22),
    val bodyEmphasis: TextStyle = role(15, 20, FontWeight.SemiBold),
    val label: TextStyle = role(13, 18, FontWeight.Medium),
    val caption: TextStyle = role(12, 16),
    val mono: TextStyle = role(13, 18).copy(fontFamily = GeistMono, fontFeatureSettings = "tnum"),
    val navigationLabel: TextStyle = role(12, 16, FontWeight.Medium),
    val barTitle: TextStyle = role(16, 20, FontWeight.SemiBold),
    val composer: TextStyle = role(16, 22),
    val secondary: TextStyle = role(14, 20),
    val meta: TextStyle = role(13, 18),
    val button: TextStyle = role(15, 20, FontWeight.Medium),
    val voiceCaption: TextStyle = role(22, 30, FontWeight.Medium),
    /** Message bodies in a conversation, user and assistant alike. */
    val transcript: TextStyle = role(16, 24),
    /** Pairing codes: mono, spaced digits that read aloud cleanly. */
    val codeDisplay: TextStyle = role(30, 36, FontWeight.Medium).copy(fontFamily = GeistMono, letterSpacing = 4.sp),
    val bootWordmark: TextStyle = role(26, 32, FontWeight.SemiBold).copy(letterSpacing = (-.4).sp),
)

private fun role(size: Int, lineHeight: Int, weight: FontWeight = FontWeight.Normal) = TextStyle(
    fontFamily = Geist, fontWeight = weight, fontSize = size.sp,
    lineHeight = lineHeight.sp, letterSpacing = 0.sp, fontFeatureSettings = "tnum",
)

/** Existing role names remain aliases to the active semantic typography. */
object CompanionType {
    private val roles @Composable @ReadOnlyComposable get() = LocalCompanionTokens.current.typography
    val Display @Composable @ReadOnlyComposable get() = roles.display.copy(color = CompanionColor.Text)
    val Title @Composable @ReadOnlyComposable get() = roles.title.copy(color = CompanionColor.Text)
    val TitleSmall @Composable @ReadOnlyComposable get() = roles.titleSmall.copy(color = CompanionColor.Text)
    val Body @Composable @ReadOnlyComposable get() = roles.body.copy(color = CompanionColor.Text)
    val BodyEmphasis @Composable @ReadOnlyComposable get() = roles.bodyEmphasis.copy(color = CompanionColor.Text)
    val RowTitle @Composable @ReadOnlyComposable get() = BodyEmphasis
    val Label @Composable @ReadOnlyComposable get() = roles.label.copy(color = CompanionColor.Text)
    val Caption @Composable @ReadOnlyComposable get() = roles.caption.copy(color = CompanionColor.TextDim)
    val Mono @Composable @ReadOnlyComposable get() = roles.mono.copy(color = CompanionColor.Text)
    val NavigationLabel @Composable @ReadOnlyComposable get() = roles.navigationLabel.copy(color = CompanionColor.Text)
    val MonoSmall @Composable @ReadOnlyComposable get() = Mono.copy(color = CompanionColor.TextDim)
    val BarTitle @Composable @ReadOnlyComposable get() = roles.barTitle.copy(color = CompanionColor.Text)
    val Composer @Composable @ReadOnlyComposable get() = roles.composer.copy(color = CompanionColor.Text)
    val Secondary @Composable @ReadOnlyComposable get() = roles.secondary.copy(color = CompanionColor.TextDim)
    val Meta @Composable @ReadOnlyComposable get() = roles.meta.copy(color = CompanionColor.TextDim)
    val Button @Composable @ReadOnlyComposable get() = roles.button.copy(color = CompanionColor.Text)
    val VoiceCaption @Composable @ReadOnlyComposable get() = roles.voiceCaption.copy(color = CompanionColor.Text)
    val Transcript @Composable @ReadOnlyComposable get() = roles.transcript.copy(color = CompanionColor.Text)
    val CodeDisplay @Composable @ReadOnlyComposable get() = roles.codeDisplay.copy(color = CompanionColor.Text)
    val BootWordmark @Composable @ReadOnlyComposable get() = roles.bootWordmark.copy(color = CompanionColor.Text)
}
