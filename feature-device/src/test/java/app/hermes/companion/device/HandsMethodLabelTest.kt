package app.hermes.companion.device

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class HandsMethodLabelTest {
    @Test fun knownMethodsUsePlainWords() {
        assertEquals("Automatic control", handsMethodLabel("hybrid", ""))
        assertEquals("Automatic control", handsMethodLabel("AUTO", ""))
        assertEquals("Uses Accessibility", handsMethodLabel("a11y", ""))
        assertEquals("Uses Shizuku", handsMethodLabel("shizuku", ""))
        assertEquals("Uses root access", handsMethodLabel("root", ""))
    }
    @Test fun screenTargetJoinsTheMethod() {
        assertEquals("Uses Shizuku · Works on a background screen", handsMethodLabel("shizuku", "virtual_display"))
        assertEquals("Works on your screen", handsMethodLabel("", "main"))
    }
    @Test fun unknownOrSilentHandsShowsNothing() {
        assertNull(handsMethodLabel("", ""))
        assertNull(handsMethodLabel("quantum", "auto"))
        assertNull(handsMethodLabel("", "somewhere"))
    }
}
