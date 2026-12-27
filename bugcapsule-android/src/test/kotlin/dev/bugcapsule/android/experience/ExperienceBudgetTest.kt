package dev.bugcapsule.android.experience

import dev.bugcapsule.android.core.J
import dev.bugcapsule.android.core.Redactor
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * D66 b / D68 c (QA EA-33b R-1, R-2, R-4): the per-event scrub budget, 250 ms on the EA executor (the main thread
 * scrubs nothing). Past it the remaining properties are dropped, a key drops its event, and every drop is counted in
 * the local `ea_props_dropped_budget` diagnostic. Drop behaviour is tested with an injected clock (R-4: never with
 * shapes that are only slow on some hosts); the benign gate runs on the real clock. Synthetic data only.
 */
class ExperienceBudgetTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val keys = (0 until 50).map { "p$it" }

    @After
    fun clear() {
        EaNormalize.budgetClockForTest = null
    }

    /** A rig whose backend and app allowlists hold the 50 property keys. */
    private fun rig(): EngineRig {
        val options = ExperienceOptions.builder().propertyAllowlist(*keys.toTypedArray()).build()
        val r = EngineRig(tmp.newFolder(), options)
        r.host.remote(BackendConfig.enabled { it["propertyAllowlist"] = keys })
        r.start()
        r.screen("checkout")
        return r
    }

    private val core = Redactor()

    /** The engine's property step (events over 8 KB are sent without props, so the gates check this output). */
    private fun clean(props: Map<String, Any?>, budget: EaNormalize.ScrubBudget) =
        EaNormalize.cleanProps(props, keys.toSet(), core::scrubTextAfterShared, core::isSensitiveKey, budget)

    /** A fake budget clock: every reading advances [stepMs]. */
    private fun steppingClock(stepMs: Long) {
        var now = 0L
        EaNormalize.budgetClockForTest = {
            val t = now
            now += stepMs * 1_000_000L
            t
        }
    }

    companion object {
        private fun cut(unit: String, n: Int): String {
            val b = StringBuilder()
            while (b.length < n) b.append(unit)
            return EaPrivacy.cutUnits(b.toString(), n)
        }

        /** D68 c: the benign shapes, 256 units each (QA EA-33b's ok85, kv256, digits256, mixed256 and scripts). */
        val BENIGN = linkedMapOf(
            "short" to "Pro annual plan",
            "sentence256" to cut("Customer chose the Pro annual plan with 2 seats; coupon SPRING applied at step 3 of 4 (payment), total 49.99 USD. ", 256),
            "arabic256" to cut("اختار العميل الخطة السنوية الاحترافية مع مقعدين؛ تم تطبيق القسيمة في الخطوة ٣ من ٤ (الدفع)، الإجمالي ٤٩٫٩٩ دولار. ", 256),
            "mixed256" to cut("Order #A-20931 for Mona (القاهرة) — 3× 🍕 + 2× 🥤, deliver to Building 12, floor 4; note: ring twice, ありがとう. ", 256),
            "ok85" to cut("ok ", 255),
            "words256" to cut("alpha beta gamma delta epsilon zeta eta theta iota kappa lambda mu ", 256),
            "url256" to cut("https://shop.example.com/catalog/shoes/running?color=blue&size=42&page=3&sort=price_asc ", 256),
            "json256" to cut("{\"plan\":\"pro\",\"seats\":2,\"coupon\":\"SPRING\",\"step\":3,\"items\":[{\"sku\":\"A-1\",\"qty\":1}]} ", 256),
            "kv256" to cut("plan=pro; seats=2; region=eu-west; tier=gold; ref=campaign_spring_2026; ", 256),
            "digits256" to cut("Order 2026-12-22 total 1234.50 items 7 ref 98765 ", 256),
            "cjk256" to cut("顾客选择了专业年度计划，两个席位，第三步优惠券已应用。", 256),
            "emoji256" to cut("great 👍🏽 fast 🚀 love it ❤️ ", 256),
            "latin-arabic-emoji-cjk256" to cut("Café crème — قهوة 🍵 咖啡 thé glacé ☕ مع الحليب 加奶 ", 256),
        )
    }

    @Test
    fun repeatedValuesStillRespectEachKeyAndNewPolicy() {
        val input = linkedMapOf("p0" to "sample", "p1" to "sample", "p2" to "sample")
        var calls = 0
        val first = EaNormalize.cleanProps(input, keys.toSet(), { calls++; it }, { it == "p1" })
        assertEquals(mapOf("p0" to "sample", "p2" to "sample"), first.first)
        assertEquals(listOf("p1"), first.second)
        assertEquals(1, calls)
        val second = EaNormalize.cleanProps(input, keys.toSet(), { "[REDACTED]" }, { false })
        assertTrue(second.first.size == 3 && second.first.values.all { it == "[REDACTED]" })
    }

    @Test
    fun budgetsAreTheDecidedValues() {
        assertEquals(250L, EaNormalize.EXECUTOR_BUDGET_MS)
        assertEquals(1025, EaNormalize.CAPTURE_UNITS)
        assertEquals("ea_props_dropped_budget", EaNormalize.BUDGET_DIAGNOSTIC)
    }

    /** The D68 c gate on the host: every benign 50 × 256-unit shape, 5 runs each through `track`, drops nothing. */
    @Test
    fun benignFiftyPropertyEventsAreNeverDropped() {
        val r = rig()
        val slowest = HashMap<String, Double>()
        for ((name, value) in BENIGN) {
            val props = keys.associateWith { value }
            repeat(5) {
                val before = r.engine.stats.propsDroppedBudget
                val t = System.nanoTime()
                r.engine.track("benign_$name", props, r.m(), r.w())
                slowest.merge(name, (System.nanoTime() - t) / 1e6, ::maxOf)
                assertEquals("$name run ${it + 1}: benign props dropped (${slowest[name]} ms)", before, r.engine.stats.propsDroppedBudget)
            }
            val (out, dropped) = clean(props, EaNormalize.ScrubBudget(EaNormalize.EXECUTOR_BUDGET_MS))
            assertEquals(name, keys, out.keys.toList())
            assertTrue(name, dropped.isEmpty())
        }
        println("D68 c benign slowest ms per event: ${slowest.mapValues { "%.1f".format(it.value) }}")
    }

    /**
     * Deterministic (R-4): every clock reading costs 30 ms, so with readings before and after each value exactly 4 values
     * fit 250 ms (the 5th finishes at 300 ms and is dropped with the rest); every drop is counted.
     */
    @Test
    fun adversarialEventsStayBoundedAndDropsAreCounted() {
        val r = rig()
        val v = "1-".repeat(510)
        val props = keys.associateWith { v }
        steppingClock(30)
        val global = EaNormalize.budgetDropCount()
        val before = r.engine.stats.propsDroppedBudget
        r.engine.track("adversarial", props, r.m(), r.w())
        // `track` reads the clock once at the start; values p0..p3 finish by 240 ms.
        assertEquals(46, r.engine.stats.propsDroppedBudget - before)
        assertTrue("the diagnostic counts the drops", EaNormalize.budgetDropCount() - global >= 46)
        steppingClock(30)
        val budget = EaNormalize.ScrubBudget(EaNormalize.EXECUTOR_BUDGET_MS)
        val (out, gone) = clean(props, budget)
        assertEquals(listOf("p0", "p1", "p2", "p3"), out.keys.toList())
        assertEquals(keys.drop(4), gone)
        assertEquals(46, budget.dropped)
        for ((k, x) in out) assertEquals("$k is scrubbed", EaPrivacy.scrubText(x as String), x)
    }

    /** On the real clock, an event of 50 adversarial near-cap values costs at most the budget plus one value. */
    @Test
    fun adversarialEventsAreBoundedOnTheRealClock() {
        val r = rig()
        for (unit in listOf("1-", "\u0661", "%25", "\u00ad:", ":\u00ad")) {
            val v = unit.repeat(1020 / unit.length)
            val props = keys.associateWith { v }
            var best = Double.MAX_VALUE
            repeat(3) {
                val t = System.nanoTime()
                r.engine.track("adversarial", props, r.m(), r.w())
                best = minOf(best, (System.nanoTime() - t) / 1e6)
            }
            // 250 ms plus one value (≤ 50 ms by the D62 f gate), with room for a loaded host.
            assertTrue("'$unit': an event took ${"%.1f".format(best)} ms", best < 500)
        }
    }

    @Test
    fun propsPastTheBudgetAreDroppedInOrder() {
        // Readings: start 0, then before and after each value, 30 ms apart: values 1–4 finish by 240 ms, the rest go.
        steppingClock(30)
        val budget = EaNormalize.ScrubBudget(EaNormalize.EXECUTOR_BUDGET_MS)
        val input = (0 until 10).associate { "p$it" to "value $it" }
        val (props, dropped) = EaNormalize.cleanProps(input, input.keys, core::scrubTextAfterShared, core::isSensitiveKey, budget)
        assertEquals(listOf("p0", "p1", "p2", "p3"), props.keys.toList())
        assertEquals((4 until 10).map { "p$it" }, dropped)
        assertEquals(6, budget.dropped)
    }

    @Test
    fun keysAndLabelsOverTheBudgetFailClosed() {
        // Every reading is 300 ms later: the check before each key or label is already past 250 ms.
        steppingClock(300)
        val spent = EaNormalize.ScrubBudget(EaNormalize.EXECUTOR_BUDGET_MS)
        assertEquals(EaNormalize.DROPPED_KEY, EaNormalize.elementKey("id/pay", spent))
        assertNull(EaNormalize.label("Pay now", core::scrubTextAfterShared, spent))
        assertNull(EaNormalize.screenKey("/checkout", spent))
        assertEquals(3, spent.dropped)
        // 150 ms per reading: the first key passes before (150) but finishes at 300 ms, past the budget.
        steppingClock(150)
        val late = EaNormalize.ScrubBudget(EaNormalize.EXECUTOR_BUDGET_MS)
        assertEquals(EaNormalize.DROPPED_KEY, EaNormalize.elementKey("id/pay", late))
        assertEquals(1, late.dropped)
        // 100 ms per reading: before 100, after 200 → kept; the next starts at 300 → dropped.
        steppingClock(100)
        val exec = EaNormalize.ScrubBudget(EaNormalize.EXECUTOR_BUDGET_MS)
        assertEquals("id/pay", EaNormalize.elementKey("id/pay", exec))
        assertEquals(EaNormalize.DROPPED_KEY, EaNormalize.elementKey("id/next", exec))
        assertEquals(1, exec.dropped)
        EaNormalize.budgetClockForTest = null
        // Without a budget nothing changes.
        assertEquals("id/pay", EaNormalize.elementKey("id/pay"))
        assertEquals("/checkout", EaNormalize.screenKey("/checkout"))
    }

    @Test
    fun theEngineDropsEventsAndCountsThem() {
        val r = rig()
        // Every budget reading is 300 ms later than the one before: everything is past the 250 ms budget.
        steppingClock(300)
        r.engine.track("checkout_started", mapOf("p0" to "pro", "p1" to "monthly"), r.m(), r.w())
        r.tap("id/pay_button")
        r.engine.setScreenName("checkout/payment", r.m(), r.w())
        EaNormalize.budgetClockForTest = null
        r.tap("id/next_button")
        r.flush()
        val events = r.transport.events()
        val custom = events.last { it["type"] == "custom" }
        assertEquals(setOf("name"), J.obj(custom["props"])!!.keys)
        assertEquals("the tap over budget is dropped", 1, events.count { it["type"] == "ui.tap" })
        assertFalse(events.toString().contains("checkout/payment"))
        assertTrue(r.engine.stats.propsDroppedBudget >= 4)
        assertTrue(r.host.logs.any { it.contains("ea_props_dropped_budget") })
    }

    /** D68 c: the main thread only copies and caps; one unit over the cap keeps an over-long value `[REDACTED]`. */
    @Test
    fun captureCopiesAndCapsWithoutRules() {
        val long = "password=hunter2 " + "x".repeat(3000)
        assertEquals(EaNormalize.CAPTURE_UNITS, EaNormalize.capture(long).length)
        assertTrue(EaNormalize.capture(long).startsWith("password=hunter2"))
        val src = linkedMapOf<String, Any?>("a" to StringBuilder("v"), "b" to 3, "c" to long)
        val cap = EaNormalize.captureProps(src)!!
        src["a"] = "changed"
        assertEquals("v", cap["a"])
        assertEquals(3, cap["b"])
        assertEquals(EaNormalize.CAPTURE_UNITS, (cap["c"] as String).length)
        // On the executor the capped value is still over 1,024 units, so it is replaced whole, as the full value is.
        val (out, _) = EaNormalize.cleanProps(mapOf("p0" to cap["c"]), setOf("p0"), core::scrubTextAfterShared, core::isSensitiveKey)
        val (full, _) = EaNormalize.cleanProps(mapOf("p0" to long), setOf("p0"), core::scrubTextAfterShared, core::isSensitiveKey)
        assertEquals(full["p0"], out["p0"])
        assertEquals(EaPrivacy.REDACTED, out["p0"])
        // A surrogate pair at the cap is not split.
        val emoji = "a" + "😀".repeat(600)
        assertFalse(Character.isHighSurrogate(EaNormalize.capture(emoji).last()))
    }
}
