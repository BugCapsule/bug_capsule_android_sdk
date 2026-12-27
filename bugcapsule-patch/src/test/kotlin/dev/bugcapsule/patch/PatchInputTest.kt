package dev.bugcapsule.patch

import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class PatchInputTest {
    @Test fun encodesScalarAndStructuredInputs() {
        for (value in listOf("12.50", "true", "a\"b\n\\c", "", "مرحبا")) {
            val json = encodePatchInput(value).decodeToString()
            assertEquals(value, JSONArray("[$json]").get(0))
        }
        assertEquals("null", encodePatchInput(null).decodeToString())
        assertEquals("23", encodePatchInput(23).decodeToString())
        assertEquals("{\"n\":4}", encodePatchInput(mapOf("n" to 4)).decodeToString())
    }
}
