package app.hermes.companion.design

import androidx.compose.foundation.shape.CutCornerShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.unit.dp
import app.hermes.companion.model.AppearanceMode
import app.hermes.companion.model.InterfaceStyle
import org.junit.Assert.*
import org.junit.Test

class CompanionTokensTest {
    private fun paletteHex(p: CompanionPalette) = listOf(
        p.background, p.surface, p.surfaceElevated, p.surfaceMuted, p.textPrimary,
        p.textSecondary, p.textTertiary, p.accent, p.accentContainer, p.onAccent,
        p.success, p.successContainer, p.warning, p.warningContainer, p.danger,
        p.dangerContainer, p.border, p.borderStrong, p.focus,
    ).map { "%06X".format(it.toArgb() and 0xFFFFFF) }

    @Test fun defaultLightMatchesBindingTable() {
        assertEquals("F6F5F2 FFFFFF FCFBF9 ECEAE5 151413 57524C 726C65 C24E0A FCECE0 FFFFFF 1D6F42 E5F2EB 9A6000 FFF3D6 B42318 FDECEA DFDCD5 746E67 151413".split(' '), paletteHex(companionTokens(false).colors))
        assertEquals(.48f, companionTokens(false).colors.scrim.alpha, .002f)
        assertEquals(.12f, companionTokens(false).colors.ripple.alpha, .002f)
    }

    @Test fun defaultDarkMatchesBindingTable() {
        assertEquals("0E0E0D 171615 201F1D 262422 F0EFEA AEA8A0 8B857E F59A52 3B2414 0E0E0D 5CC88A 163324 E8B858 3A2A0A F97066 3A1716 2F2D2A 8E8780 F0EFEA".split(' '), paletteHex(companionTokens(true).colors))
        assertEquals(.6f, companionTokens(true).colors.scrim.alpha, .002f)
        assertEquals(.16f, companionTokens(true).colors.ripple.alpha, .002f)
    }

    @Test fun classicPreservesSignalDeckAndDecorativeContrastDebt() {
        assertEquals("F3F7FF FFFFFF FFFFFF E5EEFA 14253D 4B5F7C 556780 00677D DDF4FA F3F7FF 157A43 E3F6EB 8A5300 FFF3D6 B42318 FDECEA CCD4E4 71839F 00677D".split(' '), paletteHex(companionTokens(false, InterfaceStyle.CLASSIC).colors))
        assertEquals("080D17 101A2A 101A2A 17243A EDF6FF A9B8CE 91A2BC 5BE7FF 0C2C3B 080D17 5CC88A 143325 F0B54A 3A2A0A FF8A80 3A1716 2A3A54 657D9F 5BE7FF".split(' '), paletteHex(companionTokens(true, InterfaceStyle.CLASSIC).colors))
        assertEquals(Color(0xFFB9A0FF), companionTokens(true, InterfaceStyle.CLASSIC).colors.signatureAccent)
    }

    @Test fun deckSuccessIsMineralGreenAndActionsStayInk() {
        for (dark in listOf(false, true)) {
            val p = companionTokens(dark).colors
            assertTrue(p.success.green > p.success.red)
            assertTrue(p.success.green > p.success.blue)
            assertEquals(p.ink, p.action)
            assertEquals(p.onInk, p.onAction)
            assertEquals(if (dark) Color(0xFF0E0E0D) else Color.White, p.onInk)
            assertEquals(if (dark) Color(0xFF1F0A07) else Color.White, p.onDanger)
            assertNotEquals(p.success, p.accent)
            val classic = companionTokens(dark, InterfaceStyle.CLASSIC).colors
            assertTrue(classic.success.green > classic.success.red)
            assertTrue(classic.success.green > classic.success.blue)
        }
    }

    @Test fun defaultShapesAndElevationAreSemantic() {
        val tokens = companionTokens(false)
        val shapes = tokens.shapes.materialShapes
        assertTrue(listOf(shapes.extraSmall, shapes.small, shapes.medium, shapes.large, shapes.extraLarge).all { it is RoundedCornerShape })
        assertEquals(listOf(6.dp, 8.dp, 10.dp, 14.dp, 999.dp), with(tokens.shapes) { listOf(small, medium, large, extraLarge, pill) })
        assertEquals(0.dp, tokens.elevatedShadow)
        assertEquals(0.dp, companionTokens(true).elevatedShadow)
        assertFalse(tokens.decorativeMotion)
        assertEquals(LoadingIndicator.STANDARD, tokens.loadingIndicator)
        assertEquals(BrandSignature.NONE, tokens.brandSignature)
        val classic = companionTokens(false, InterfaceStyle.CLASSIC)
        assertTrue(classic.shapes.materialShapes.medium is CutCornerShape)
        assertEquals(LoadingIndicator.SIGNAL, classic.loadingIndicator)
        assertEquals(BrandSignature.SIGNAL, classic.brandSignature)
    }

    @Test fun appearancePinsWinOverOppositeSystemMode() {
        assertFalse(resolveDarkAppearance(AppearanceMode.LIGHT, true))
        assertTrue(resolveDarkAppearance(AppearanceMode.DARK, false))
        assertTrue(resolveDarkAppearance(AppearanceMode.SYSTEM, true))
        assertFalse(resolveDarkAppearance(AppearanceMode.SYSTEM, false))
    }

    @Test fun typographySpacingAndMotionMatchSpecification() {
        val t = companionTokens(false).typography
        assertEquals(21f, t.title.fontSize.value)
        assertEquals(26f, t.title.lineHeight.value)
        assertEquals(17f, t.titleSmall.fontSize.value)
        assertEquals(28f, t.display.fontSize.value)
        assertEquals(34f, t.display.lineHeight.value)
        assertEquals(-.7f, t.display.letterSpacing.value)
        assertEquals(15f, t.body.fontSize.value)
        assertEquals(22f, t.body.lineHeight.value)
        assertEquals(22f, t.voiceCaption.fontSize.value)
        assertEquals(30f, t.voiceCaption.lineHeight.value)
        assertEquals(16f, t.transcript.fontSize.value)
        assertEquals(24f, t.transcript.lineHeight.value)
        assertEquals(30f, t.codeDisplay.fontSize.value)
        assertEquals(36f, t.codeDisplay.lineHeight.value)
        assertEquals(4f, t.codeDisplay.letterSpacing.value)
        assertEquals(androidx.compose.ui.text.font.FontWeight.Medium, t.codeDisplay.fontWeight)
        assertEquals(GeistMono, t.codeDisplay.fontFamily)
        assertEquals(androidx.compose.ui.text.font.FontWeight.SemiBold, t.display.fontWeight)
        assertEquals(androidx.compose.ui.text.font.FontWeight.Medium, t.voiceCaption.fontWeight)
        assertEquals(15f, t.button.fontSize.value)
        assertEquals(20f, t.button.lineHeight.value)
        assertEquals(26f, t.bootWordmark.fontSize.value)
        assertEquals(32f, t.bootWordmark.lineHeight.value)
        assertEquals(13f, t.mono.fontSize.value)
        assertEquals(18f, t.mono.lineHeight.value)
        assertEquals(16f, t.composer.fontSize.value)
        assertEquals(4.dp, companionTokens(false).shapes.extraSmall)
        assertEquals(16f, t.caption.lineHeight.value)
        assertEquals(12f, t.navigationLabel.fontSize.value)
        assertEquals(20.dp, CompanionSpace.pageInset(599.dp))
        assertEquals(24.dp, CompanionSpace.pageInset(600.dp))
        assertEquals(150, CompanionMotion.SnapMs)
        assertEquals(200, CompanionMotion.StandardMs)
        assertEquals(300, CompanionMotion.EmphasizedMs)
    }

    private fun luminance(c: Color): Double {
        fun channel(v: Float) = if (v <= 0.03928f) v / 12.92 else Math.pow((v + 0.055) / 1.055, 2.4)
        return 0.2126 * channel(c.red) + 0.7152 * channel(c.green) + 0.0722 * channel(c.blue)
    }

    private fun contrast(a: Color, b: Color): Double {
        val (hi, lo) = listOf(luminance(a), luminance(b)).sortedDescending()
        return (hi + 0.05) / (lo + 0.05)
    }

    @Test fun identityTintsMatchSpecAndReadAtAa() {
        val light = companionTokens(false).colors.identity
        val dark = companionTokens(true).colors.identity
        assertEquals(IdentityTintCount, light.size)
        assertEquals(IdentityTintCount, dark.size)
        fun hex(c: Color) = "%06X".format(c.toArgb() and 0xFFFFFF)
        assertEquals("E3EBDF/4A6741 E1E7EF/3F5675 ECE1EA/6B4562 F1E8D2/7A5D1E DDEAE8/36625D EEDFDC/7D4740 E6E3F0/4F4878 E9E6E1/57534E".split(' '),
            light.map { "${hex(it.container)}/${hex(it.content)}" })
        assertEquals("2C3B27/A9C49F 27344A/A3B6D1 3D2938/CDA6C3 3F331B/D9C08A 213B37/99C6C0 412825/DDAAA4 302B48/B5ADDC 33302D/C9C3BC".split(' '),
            dark.map { "${hex(it.container)}/${hex(it.content)}" })
        for (tint in light + dark) {
            assertTrue("Tint ${hex(tint.content)} on ${hex(tint.container)} is below 4.5:1",
                contrast(tint.content, tint.container) >= 4.5)
        }
        // Classic reuses the same tints; identity never follows the interface style.
        assertEquals(light, companionTokens(false, InterfaceStyle.CLASSIC).colors.identity)
        assertEquals(dark, companionTokens(true, InterfaceStyle.CLASSIC).colors.identity)
        assertEquals(IdentityTintCount - 1, IdentityGroupTint)
    }

    @Test fun identityIndexIsStableFnv1a() {
        // Fixed ids map to fixed tints on every device and across releases.
        assertEquals(mapOf("default" to 0, "ash" to 4, "coder" to 2, "knight" to 2, "research" to 3, "ops" to 0, "" to 5, "Ünïcode" to 6),
            listOf("default", "ash", "coder", "knight", "research", "ops", "", "Ünïcode").associateWith(::identityIndex))
        repeat(200) { assertTrue(identityIndex("bot-$it") in 0 until IdentityGroupTint) }
    }

    @Test fun avatarInitialUsesTheFirstGrapheme() {
        assertEquals("K", avatarInitial("knight"))
        assertEquals("É", avatarInitial(" école"))
        assertEquals("?", avatarInitial("  "))
        assertEquals("👍🏽", avatarInitial("👍🏽 thumbs"))
    }

    @Test fun filterChipsNeverShowZeroCounts() {
        assertEquals("All", filterChipLabel("All", null))
        assertEquals("Unread", filterChipLabel("Unread", 0))
        assertEquals("Unread 3", filterChipLabel("Unread", 3))
    }
}

