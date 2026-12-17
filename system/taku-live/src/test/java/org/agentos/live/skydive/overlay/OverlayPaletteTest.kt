package org.agentos.live.skydive.overlay

import org.junit.Assert.assertEquals
import org.junit.Test

class OverlayPaletteTest {
    @Test fun theDefaultMarkIsTheBrandOrange() {
        assertEquals(0xFFFF5A1F.toInt(), OverlayPalette.ink("primary"))
        assertEquals(0xFFFF5A1F.toInt(), OverlayPalette.ink(null))
        assertEquals("an unknown name falls back to the brand", 0xFFFF5A1F.toInt(), OverlayPalette.ink("chartreuse"))
    }

    @Test fun namedColorsAreTakuSemanticColors() {
        assertEquals(0xFFFF713E.toInt(), OverlayPalette.ink("orange"))
        assertEquals(0xFF64CE74.toInt(), OverlayPalette.ink(" Green "))
        assertEquals(0xFFCF343E.toInt(), OverlayPalette.ink("red"))
        assertEquals(0xFF1B1B1B.toInt(), OverlayPalette.ink("black"))
        assertEquals(0xFFFFFFFF.toInt(), OverlayPalette.ink("white"))
    }

    @Test fun noRawPlatformColorsRemain() {
        val raw = setOf(0xFF00FFFF.toInt(), 0xFFFF00FF.toInt(), 0xFF888888.toInt(), 0xFF000000.toInt())
        OverlayPalette.INK_PALETTE.forEach { (name, color) -> assert(color !in raw) { "$name is a raw platform color" } }
    }

    @Test fun hexColorsAreOpaque() {
        assertEquals(0xFF336699.toInt(), OverlayPalette.ink("#336699"))
        assertEquals("alpha is ignored", 0xFF336699.toInt(), OverlayPalette.ink("#33669980"))
        assertEquals(0xFFFF5A1F.toInt(), OverlayPalette.ink("#3366"))
    }

    @Test fun darkAccentsSitOnTheWhiteCardAndTheRestOnTheInkCapsule() {
        assertEquals(OverlayPalette.Card.CAPSULE, OverlayPalette.card(OverlayPalette.BRAND))
        assertEquals(OverlayPalette.Card.CAPSULE, OverlayPalette.card(OverlayPalette.GREEN))
        assertEquals(OverlayPalette.Card.CAPSULE, OverlayPalette.card(OverlayPalette.SURFACE))
        assertEquals(OverlayPalette.Card.LIGHT, OverlayPalette.card(OverlayPalette.FOREGROUND))
        assertEquals(OverlayPalette.Card.LIGHT, OverlayPalette.card(OverlayPalette.ink("#202a44")))
    }

    @Test fun alphaReplacesOnlyTheAlphaChannel() {
        assertEquals(0x80FF5A1F.toInt(), OverlayPalette.withAlpha(OverlayPalette.BRAND, 0x80))
        assertEquals(0x00FF5A1F, OverlayPalette.withAlpha(OverlayPalette.BRAND, -4))
    }
}
