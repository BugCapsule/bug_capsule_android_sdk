package dev.bugcapsule.android.experience

import dev.bugcapsule.android.core.Redactor
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.regex.Pattern

/**
 * Permanent gates for vectors v9 (D62, `specs/v9-sdk-changes.md`): the gap-P quote prefix (also for app keys), linear
 * normalization (item 3), the 1,024-unit structural cap with a per-value time budget (item 5), and no per-repetition
 * regex recursion with fail-closed entry points (item 6, QA EA-31b P2-2). Synthetic data only.
 */
class ExperienceD62GatesTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val core = Redactor()
    private val app = Redactor(extraKeys = listOf("favcolor", "member_ref"))

    @After
    fun clearFault() {
        EaNormalize.faultForTest = null
    }

    private fun prop(v: String, r: Redactor = core): String? =
        EaNormalize.cleanProps(mapOf("plan" to v), setOf("plan"), r::scrubTextAfterShared, r::isSensitiveKey).first["plan"] as String?

    /** Best of 3 wall times in ms, after one warm-up run. */
    private fun bestMs(f: () -> Unit): Double {
        f()
        var best = Double.MAX_VALUE
        repeat(3) {
            val t = System.nanoTime()
            f()
            best = minOf(best, (System.nanoTime() - t) / 1e6)
        }
        return best
    }

    // ------------------------------------------------------------------ item 2 (D62 b′)

    @Test
    fun appKeyPairsTakeTheQuotePrefixD54() {
        // (`favcolor=("blue1")` is already redacted whole by the shared password-like token rule.)
        assertEquals(EaPrivacy.REDACTED, prop("favcolor=(\"blue1\")", app))
        assertEquals("favcolor=(\"[REDACTED]\") ok", prop("favcolor=(\"blue sky\") ok", app))
        assertEquals("favcolor=@\"[REDACTED]\" ok", prop("favcolor=@\"bluesky\" ok", app))
        assertEquals("favcolor=r'[REDACTED]' ok", prop("favcolor=r'blue sky' ok", app))
        assertEquals("favcolor=[\"[REDACTED]\"]", prop("favcolor=[\"blue sky\"]", app))
        assertEquals("favcolor=\\\"[REDACTED]\\\" ok", prop("favcolor=\\\"blue sky\\\" ok", app))
        // Not before a quote, the plain token goes as before (up to the `)` that ends it).
        assertEquals("favcolor=[REDACTED]) ok", prop("favcolor=(bluesky) ok", app))
        // The default device Redactor does not know the app key.
        assertEquals("favcolor=(\"blue sky\") ok", prop("favcolor=(\"blue sky\") ok", core))
        for (v in listOf("favcolor=(\"blue sky\") ok", "favcolor=@\"bluesky\" ok", "favcolor=r'blue sky' ok", "favcolor=\\\"blue sky\\\" ok")) {
            val sent = prop(v, app)!!
            assertEquals("stored as sent: $v", sent, EaPrivacy.scrubText(sent))
            assertEquals("device step stable: $v", sent, prop(sent, app))
        }
    }

    /**
     * The gap-P generated fuzz (acceptance): secret names × the v7 separators × `( [ { - r u b f` and the wider
     * `@ $ * ~ ! < + %` prefixes and combinations × plain, single and escaped quotes, on prop, sentence and label
     * surfaces, through the shared rules and the device step (core and app Redactor).
     */
    @Test
    fun gapPGeneratedFuzzLeaksNothing() {
        val names = listOf("password", "pwd", "token", "secret", "api_key", "pin", "otp", "session_id", "refresh_token", "cvv", "\"password\"", "user[password]")
        val seps = listOf("=", ":", ": ", " = ", "==", ":=", "=>", "\uff1d", "&#61;", "=\u200f")
        val prefixes = listOf("(", "[", "{", "-", "r", "u", "b", "f", "R", "@", "$", "*", "~", "!", "<", "+", "%", "([", "([{", "(r", "[b", "-f", "@\$", "!*", "(@r")
        val quotes = listOf("\"" to "\"", "'" to "'", "\\\"" to "\\\"")
        val failures = ArrayList<String>()
        var cells = 0
        var n = 0
        for (name in names) for (sep in seps) for (pre in prefixes) for ((open, close) in quotes) {
            val v = "Qzp${n++}leak"
            val value = if (open == "'") "$v two" else v
            val pair = "$name$sep$pre$open$value$close"
            for ((surface, out) in listOf(
                "prop" to EaPrivacy.scrubText(pair),
                "sentence" to EaPrivacy.scrubText("note $pair ok"),
                "label" to EaPrivacy.safeLabel("Pay $pair"),
                "device-prop" to prop("note $pair ok"),
                "device-prop-app" to prop("note $pair ok", app),
                "device-label" to EaNormalize.label("Pay $pair", core::scrubTextAfterShared),
            )) {
                cells++
                if (out != null && out.contains(v)) failures += "$surface keeps $v: $pair -> $out"
            }
            for (x in listOf(pair, "note $pair ok")) {
                val once = EaPrivacy.scrubText(x)
                val (twice, c) = EaPrivacy.scrubTextCounted(once)
                if (twice != once || c != 0) failures += "not a fixed point: $x -> $once -> $twice"
            }
        }
        assertEquals(names.size * seps.size * prefixes.size * quotes.size * 6, cells)
        assertTrue("gap P: ${failures.size} failures:\n" + failures.take(20).joinToString("\n"), failures.isEmpty())
    }

    // ------------------------------------------------------------------ item 3 (D62 c)

    @Test
    fun slashRouteIsLinearAndTheBatchRatioHolds() {
        val route = "/a/password=x" + "/".repeat(7600)
        assertEquals("/a/password=:redacted", EaPrivacy.normalizeScreenKey(route, "path"))
        val ms = bestMs { EaPrivacy.normalizeScreenKey(route, "path") }
        assertTrue("7,600-slash route took $ms ms", ms < 100)

        val bad = (0 until 250).map { "/a/password=x" + "/".repeat(7587) + it }
        val benign = (0 until 250).map { "/a/" + "b".repeat(7597) + it }
        // Best of 3 per batch; measured again (at most 3 times) only when a loaded host makes the first ratio miss.
        val ratios = ArrayList<Double>()
        for (attempt in 0 until 3) {
            val b = bestMs { benign.forEach { k -> EaPrivacy.normalizeScreenKey(k, "path") } }
            val a = bestMs { bad.forEach { k -> EaPrivacy.normalizeScreenKey(k, "path") } }
            ratios += a / b
            if (a / b <= 1.5) break
        }
        assertTrue("slash batch / benign batch = $ratios", ratios.min() <= 1.5)
    }

    @Test
    fun twoCharacterRepeatsStayUnder100Ms() {
        val units = listOf("b-", "b.", "1-", ";/", "ab-", "1.", "a/", "%2", "=\u200f", "1,", "4 ")
        val slow = ArrayList<String>()
        for (u in units) {
            val s = u.repeat(7600 / u.length + 1).take(7600)
            for ((surface, f) in surfaces(s)) {
                val ms = bestMs { f() }
                if (ms >= 100) slow += "$surface ${u.trim()} ${"%.1f".format(ms)} ms"
            }
        }
        assertTrue("over 100 ms: $slow", slow.isEmpty())
    }

    // ------------------------------------------------------------------ item 5 (D62 f / f′)

    private val item5Units = listOf(
        "%25", "%25253D", "%2525", "%253D", "%25x", "%", "pin1234", "a", "4 ", "1-", "&#61;", "1, ", "\u0664\u0661",
        "4111&nbsp;", "=\u200f", "token=\u200f", "a/", ";/", "1.", "b-",
    )

    private fun surfaces(s: String): List<Pair<String, () -> Any?>> = listOf(
        "shared-prop" to { EaPrivacy.scrubText(s) },
        "shared-label" to { EaPrivacy.safeLabel(s) },
        "shared-element" to { EaPrivacy.normalizeElementKey(s) },
        "shared-screen" to { EaPrivacy.normalizeScreenKey("/$s", "path") },
        "prop" to { prop(s) },
        "prop-app" to { prop(s, app) },
        "label" to { EaNormalize.label(s, core::scrubTextAfterShared) },
        "element" to { EaNormalize.elementKey(s) },
        "screen" to { EaNormalize.screenKey("/$s") },
    )

    @Test
    fun structuralCapAndKeyPreCut() {
        assertEquals(EaPrivacy.REDACTED, EaPrivacy.scrubText("x".repeat(1025)))
        assertEquals(1, EaPrivacy.scrubTextCounted("x".repeat(1025)).second)
        assertEquals("x".repeat(256), EaPrivacy.scrubText("x".repeat(1024)))
        assertEquals(EaPrivacy.REDACTED, EaPrivacy.safeLabel("Pay " + "x".repeat(1021)))
        assertEquals(EaPrivacy.REDACTED, prop("ok ".repeat(342)))
        assertEquals(EaPrivacy.REDACTED, EaNormalize.label("Pay " + "x".repeat(1021), core::scrubTextAfterShared))
        // Keys: cut to 1,024 before the scrub without splitting a surrogate pair, and to 200 after it.
        val emoji = "a".repeat(1023) + "\uD83D\uDE00" + "tail"
        assertEquals("a".repeat(1023), EaPrivacy.cutUnits(emoji, 1024))
        assertTrue(EaPrivacy.normalizeElementKey("id/" + "b".repeat(5000)).length <= 200)
        assertTrue(EaNormalize.screenKey("/" + "b".repeat(5000))!!.length <= 200)
    }

    @Test
    fun item5InputsStayWithinTheBudgetOnEverySurface() {
        val slow = ArrayList<String>()
        for (u in item5Units) for (len in listOf(1024, 65_536)) {
            val s = u.repeat(len / u.length + 1).take(len)
            for ((surface, f) in surfaces(s)) {
                val ms = bestMs { f() }
                if (ms > 50) slow += "$surface ${u.trim()}×$len ${"%.1f".format(ms)} ms"
            }
        }
        assertTrue("over 50 ms per value: $slow", slow.isEmpty())
    }

    // ------------------------------------------------------------------ item 6 (D62 g, QA EA-31b P2-2)

    /** Runs [f] on a thread with a small stack and returns what it threw, if anything. */
    private fun onSmallStack(kb: Long, f: () -> Unit): Throwable? {
        var thrown: Throwable? = null
        val t = Thread(null, { thrown = runCatching(f).exceptionOrNull() }, "d62-stack", kb * 1024)
        t.start()
        t.join()
        return thrown
    }

    @Test
    fun cardScanDoesNotOverflowTheStackP22() {
        // QA EA-31b P2-2 shapes, far beyond the cap and the measured overflow lengths, on a 256 KB stack.
        val shapes = listOf("4 ", "1, ", "1-", "&#61;", "%25", "\u0664\u0661", "4111&nbsp;", "1.", "4\u00a0")
        for (u in shapes) {
            val s = u.repeat(65_536 / u.length)
            val err = onSmallStack(256) { EaPrivacy.cardSpans(s) }
            assertNull("cardSpans on ${u.trim()}×65536: $err", err)
        }
        // The scan finds what the regex found: groups joined by up to 3 separators or whitespace escapes.
        assertTrue(EaPrivacy.hasCardNumber("4111 1111 1111 1111"))
        assertTrue(EaPrivacy.hasCardNumber("4111&nbsp;1111&nbsp;1111&nbsp;1111"))
        assertTrue(EaPrivacy.hasCardNumber("4111 -/1111\u00a01111.1111"))
        assertTrue(EaPrivacy.hasCardNumber("\u0664\u0661\u0661\u0661 \u0661\u0661\u0661\u0661 \u0661\u0661\u0661\u0661 \u0661\u0661\u0661\u0661"))
        assertFalse(EaPrivacy.hasCardNumber("4111 -/ 1111 1111 1111"))
    }

    /** The linear scan gives exactly the matches of the regex it replaces, on inputs short enough for that regex. */
    @Test
    fun digitRunScanMatchesTheOldRegex() {
        val esc = "&nbsp;|&#32;|&#160;|&#[xX]20;|&#[xX][aA]0;|\\\\u0020|\\\\u00[aA]0|\\\\[xX]20"
        val old = Regex("\\p{Nd}+(?:(?:$esc|[^\\p{L}\\p{N}]){1,3}\\p{Nd}+)*")
        val alphabet = listOf("1", "4", "0", "\u0664", "\u0661", "\uFF11", "\uD835\uDFCE", " ", "-", ".", "/", "&", "#", ";", "\u00a0", "\u200f",
            "&nbsp;", "&#32;", "&#160;", "&#x20;", "&#XA0;", "\\u0020", "\\u00A0", "\\x20", "&#3", "&nb", "\\u00", "a", "Z", "\u00bd", "\uD800", "x20")
        val rnd = java.util.Random(0xd62)
        var checked = 0
        repeat(20_000) {
            val sb = StringBuilder()
            repeat(1 + rnd.nextInt(40)) { sb.append(alphabet[rnd.nextInt(alphabet.size)]) }
            val s = sb.toString()
            val want = old.findAll(s).map { it.range }.toList()
            assertEquals("digit runs of ${'$'}s", want, EaPrivacy.digitRuns(s))
            checked++
        }
        assertEquals(20_000, checked)
    }

    /**
     * No pattern in the shared port recurses once per character or repetition (D62 g): every Regex and Pattern field
     * of `EaPrivacy` runs over adversarial inputs 8 times the 1,024-unit cap on a 256 KB stack without overflowing
     * (the `DIGIT_RUN` regex this replaces overflowed a 1 MB stack from about 2,000 characters).
     */
    @Test
    fun noSharedPatternRecursesPerRepetition() {
        val units = item5Units + listOf("[a]", "=", ":=", "=>", "-\u200f>", "\u200f", "a=", "x/", " ", "\\\"", "'a'", "((", "&#x3d;", "%3D", "1 ")
        val inputs = units.map { u -> u.repeat(8_192 / u.length + 1).take(8_192) }
        val patterns = EaPrivacy::class.java.declaredFields.mapNotNull { f ->
            f.isAccessible = true
            when (val v = f.get(EaPrivacy)) {
                is Regex -> f.name to v.toPattern()
                is Pattern -> f.name to v
                else -> null
            }
        }
        assertTrue("found ${patterns.size} patterns", patterns.size > 40)
        val overflow = ArrayList<String>()
        for ((name, p) in patterns) {
            val err = onSmallStack(256) {
                for (s in inputs) {
                    val m = p.matcher(s)
                    var n = 0
                    while (n++ < 4 && m.find()) Unit
                    m.reset().lookingAt()
                }
            }
            if (err is StackOverflowError) overflow += name
        }
        assertTrue("patterns that overflow: $overflow", overflow.isEmpty())
    }

    @Test
    fun entryPointsFailClosedOnAnyThrowable() {
        EaNormalize.faultForTest = { throw StackOverflowError("injected") }
        assertNull(EaNormalize.screenKey("/checkout"))
        assertEquals(EaNormalize.DROPPED_KEY, EaNormalize.elementKey("id/pay"))
        assertNull(EaNormalize.label("Pay now", core::scrubTextAfterShared))
        assertTrue(EaNormalize.looksSensitive("checkout_started"))
        val (props, dropped) = EaNormalize.cleanProps(mapOf("plan" to "pro", "step" to 2), setOf("plan", "step"), core::scrubTextAfterShared, core::isSensitiveKey)
        assertEquals(listOf("plan"), dropped)
        assertEquals(mapOf<String, Any?>("step" to 2.0).keys, props.keys)
        EaNormalize.faultForTest = { if (it == "prop") throw IllegalStateException("injected") }
        assertEquals("/checkout", EaNormalize.screenKey("/checkout"))
        assertEquals(listOf("plan"), EaNormalize.cleanProps(mapOf("plan" to "pro"), setOf("plan"), core::scrubTextAfterShared, core::isSensitiveKey).second)
        EaNormalize.faultForTest = null
        // Capped inputs at 65,536 units never throw: the values are redacted whole, the keys cut first.
        for (u in item5Units) {
            val s = u.repeat(65_536 / u.length + 1).take(65_536)
            assertEquals(EaPrivacy.REDACTED, prop(s))
            assertEquals(EaPrivacy.REDACTED, EaNormalize.label(s, core::scrubTextAfterShared))
            assertFalse(EaNormalize.elementKey(s) == EaNormalize.DROPPED_KEY)
            assertTrue(EaNormalize.screenKey("/$s") != null)
        }
    }

    @Test
    fun engineDropsTheEventWhenAKeyFails() {
        val r = EngineRig(tmp.newFolder())
        r.start()
        r.screen("checkout")
        EaNormalize.faultForTest = { if (it == "element") throw StackOverflowError("injected") }
        r.tap("id/pay_button")
        r.engine.setScreenName("checkout/payment", r.m(), r.w())
        EaNormalize.faultForTest = { if (it == "screen") throw StackOverflowError("injected") }
        r.engine.setScreenName("checkout/review", r.m(), r.w())
        EaNormalize.faultForTest = null
        r.tap("id/next_button")
        r.flush()
        val events = r.transport.events()
        val taps = events.filter { it["type"] == "ui.tap" }
        assertEquals("only the tap whose key normalized is sent", 1, taps.size)
        assertFalse(events.toString().contains("checkout/review"))
        assertFalse(events.toString().contains(EaNormalize.DROPPED_KEY))
    }
}
