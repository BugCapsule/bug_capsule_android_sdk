package dev.bugcapsule.android.experience

import org.junit.Assert.assertEquals
import org.junit.Test

class UnicodeCardTest {
    @Test
    fun supplementaryDigitsUseUtf16Offsets() {
        for (card in listOf("𝟒" + "𝟏".repeat(15), "𝟒𝟏𝟏𝟏 1111 1111 1111", "٤١١١ 𝟏𝟏𝟏𝟏 1111 1111")) {
            assertEquals(listOf(3 until (3 + card.length)), EaPrivacy.cardSpans("🛍 $card ok"))
        }
        assertEquals(emptyList<IntRange>(), EaPrivacy.cardSpans("𝟒" + "𝟏".repeat(14) + "𝟐"))
    }
}
