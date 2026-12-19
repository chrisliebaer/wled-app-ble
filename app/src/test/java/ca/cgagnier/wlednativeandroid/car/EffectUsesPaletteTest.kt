package ca.cgagnier.wlednativeandroid.car

import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class EffectUsesPaletteTest {
    @Test
    fun solidWithoutMetadataUsesNoPalette() = assertFalse(effectUsesPalette(0, ""))

    @Test
    fun otherEffectWithoutMetadataUsesThePalette() = assertTrue(effectUsesPalette(5, null))

    @Test
    fun namedPaletteFieldUsesThePalette() = assertTrue(effectUsesPalette(9, "!,!;!,!;!;1;pal=11"))

    @Test
    fun emptyPaletteFieldUsesNoPalette() = assertFalse(effectUsesPalette(1, "!,Duty cycle;!,!;;01"))

    @Test
    fun numericPaletteFieldUsesNoPalette() = assertFalse(effectUsesPalette(2, "!;!;0;1"))
}
