package dev.bugcapsule.android.experience

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** EA-20: logical gestures (tap vs scroll) and route / element normalization. */
class GestureAndNormalizeTest {
    private fun tap(g: GestureClassifier, x: Float, y: Float, t: Long, holdMs: Long = 80): List<Gesture> {
        g.down(0, x, y, t)
        return g.up(0, x + 2, y + 1, t + holdMs)
    }

    @Test
    fun aShortStillTouchIsATap() {
        val out = tap(GestureClassifier(), 100f, 200f, 1_000)
        assertTrue(out.single() is Gesture.Tap)
    }

    @Test
    fun twoQuickTapsAreADoubleTapNotTwoTaps() {
        val g = GestureClassifier()
        val first = tap(g, 100f, 200f, 1_000)
        val second = tap(g, 104f, 203f, 1_200)
        assertTrue(first.single() is Gesture.Tap)
        // Like a browser's click, click, dblclick: each tap counts (rage taps), plus one double tap.
        assertEquals(listOf("Tap", "DoubleTap"), second.map { it.javaClass.simpleName })
        // A third tap starts over.
        assertTrue(tap(g, 104f, 203f, 1_400).single() is Gesture.Tap)
    }

    @Test
    fun slowSecondTapOrFarSecondTapIsATap() {
        val g = GestureClassifier()
        tap(g, 100f, 200f, 1_000)
        assertTrue(tap(g, 100f, 200f, 1_600).single() is Gesture.Tap)
        tap(g, 100f, 200f, 3_000)
        assertTrue(tap(g, 200f, 200f, 3_100).single() is Gesture.Tap)
    }

    @Test
    fun holdingIsALongPressWithItsDuration() {
        val out = tap(GestureClassifier(), 100f, 200f, 1_000, holdMs = 700)
        val lp = out.single() as Gesture.LongPress
        assertEquals(700L, lp.durationMs)
    }

    @Test
    fun movingBeyondTheSlopIsADragNeverATap() {
        val g = GestureClassifier()
        g.down(0, 100f, 500f, 1_000)
        g.move(0, 100f, 450f)
        g.move(0, 101f, 300f)
        val out = g.up(0, 101f, 300f, 1_250)
        val d = out.single() as Gesture.Drag
        assertTrue(d.vertical)
        assertEquals("up", d.direction)
        // Small jitter inside the tap slop is still a tap.
        g.down(0, 100f, 500f, 5_000)
        g.move(0, 104f, 506f)
        assertTrue(g.up(0, 104f, 506f, 5_090).single() is Gesture.Tap)
    }

    @Test
    fun movedLessThanDragMinimumButBeyondTapSlopIsNothing() {
        val g = GestureClassifier()
        g.down(0, 100f, 100f, 0)
        g.move(0, 115f, 100f)
        assertTrue(g.up(0, 115f, 100f, 100).isEmpty())
    }

    @Test
    fun horizontalDragHasLeftOrRightDirection() {
        val g = GestureClassifier()
        g.down(0, 300f, 400f, 0)
        g.move(0, 100f, 410f)
        val d = g.up(0, 100f, 410f, 200).single() as Gesture.Drag
        assertFalse(d.vertical)
        assertEquals("left", d.direction)
    }

    @Test
    fun multiTouchPinchesAndCancelsProduceNoTap() {
        val g = GestureClassifier()
        g.down(0, 100f, 100f, 0)
        g.down(1, 200f, 200f, 10)
        assertTrue(g.up(1, 200f, 200f, 50).isEmpty())
        assertTrue(g.up(0, 100f, 100f, 60).isEmpty())
        g.down(0, 100f, 100f, 1_000)
        g.cancel()
        assertTrue(g.up(0, 100f, 100f, 1_050).isEmpty())
    }

    // ------------------------------------------------------------- normalization

    @Test
    fun screenKeysArePatternsWithoutIdsOrQueries() {
        assertEquals("product/:id", EaNormalize.screenKey("product/{id}"))
        assertEquals("/orders/:id/items", EaNormalize.screenKey("/orders/123456/items?ref=mail#top"))
        assertEquals("users/:id", EaNormalize.screenKey("users/6fa459ea-ee8a-3ca4-894e-db77e160355e"))
        assertEquals("checkout/payment", EaNormalize.screenKey("checkout/payment"))
        assertEquals("/product/:id", EaNormalize.screenKey("myapp://shop/product/98765"))
        assertNull(EaNormalize.screenKey("   "))
        assertEquals("CheckoutActivity", EaNormalize.classScreen("CheckoutActivity"))
    }

    @Test
    fun elementKeysDropIdsAndValidatorsBoundTagsAndRoles() {
        val k = EaNormalize.elementKey("id/order_row_123456")!!
        assertFalse(k.contains("123456"))
        assertEquals("id/pay_button", EaNormalize.elementKey("id/pay_button"))
        assertNull(EaNormalize.tag("1bad"))
        assertEquals("Button", EaNormalize.tag("Button"))
        assertNull(EaNormalize.role("has space"))
    }

    @Test
    fun layoutRevisionsSeparateOrientationDirectionAndWidth() {
        assertEquals("v3:ltr:portrait:<480", EaNormalize.layoutRev("v3", "ltr", 411, 891))
        assertEquals("v3:rtl:landscape:<1024", EaNormalize.layoutRev("v3", "rtl", 891, 411))
        assertEquals("ab.c-1", EaNormalize.layoutVersion("ab c/-1".replace(" ", ".").replace("/", "")))
    }

    @Test
    fun remoteConfigParsingFailsClosed() {
        assertNull(RemoteExperience.parse(null))
        val killed = RemoteExperience.parse(BackendConfig.killed())!!
        assertFalse(killed.enabled)
        val on = RemoteExperience.parse(BackendConfig.enabled())!!
        assertTrue(on.enabled)
        assertEquals(7, on.version)
        assertTrue(on.recording.enabled)
        assertTrue(on.recording.maskAllText)
        // A rule with an unknown condition is ignored, never treated as "match all".
        val ruled = RemoteExperience.parse(
            BackendConfig.enabled { m ->
                @Suppress("UNCHECKED_CAST")
                (m["recording"] as MutableMap<String, Any?>)["rules"] = listOf(
                    mapOf("id" to "r1", "action" to "record", "sampleRate" to 1.0, "when" to mapOf("galaxy" to "far")),
                    mapOf("id" to "r2", "action" to "record", "sampleRate" to 1.0, "when" to mapOf("event" to "checkout_failed")),
                )
            },
        )!!
        assertEquals(listOf("r2"), ruled.recording.rules.map { it.id })
    }

    @Test
    fun effectiveSettingsTakeTheStricterOfAppAndProject() {
        val remote = RemoteExperience.parse(BackendConfig.enabled { it["propertyAllowlist"] = listOf("plan", "step", "amount") })!!
        val app = ExperienceOptions.builder().analyticsSampleRate(0.5).propertyAllowlist("plan", "coupon").captureElementText(true).build()
        val e = EffectiveExperience(remote, app)
        assertEquals(0.5, e.analyticsRate, 0.0)
        assertEquals(setOf("plan"), e.propertyAllowlist)
        assertFalse("project elementText off wins", e.elementText)
        assertFalse("recording needs the app opt-in", e.recordingAllowed)
        assertTrue(e.maskAllText)
    }
}
