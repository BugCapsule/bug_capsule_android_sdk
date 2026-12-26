package dev.bugcapsule.android.experience

import dev.bugcapsule.android.core.J
import dev.bugcapsule.android.core.Redactor
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * D68 (QA EA-33b B-2, B-3): the precheck lists are derived from the rules they guard, prechecks never change an output,
 * and runs of the pair-head name-class characters that are not letters or digits are linear on every surface.
 * Synthetic data only.
 */
class ExperienceD68GatesTest {
    private val core = Redactor()

    /** Every surface a user or developer string reaches (D68 b). */
    private fun surfaces(s: String): Map<String, () -> Any?> = mapOf(
        "prop" to { EaNormalize.cleanProps(mapOf("p" to s), setOf("p"), core::scrubTextAfterShared, core::isSensitiveKey) },
        "label" to { EaNormalize.label(s, core::scrubTextAfterShared) },
        "elementKey" to { EaNormalize.elementKey("id/$s") },
        // EA-20o (QA EA-36g R-36g-A2): the raw key, so a value at the 1,024-unit cap takes the full path (`id/` + it is
        // over the cap).
        "elementKeyRaw" to { EaNormalize.elementKey(s) },
        "screenKey" to { EaNormalize.screenKey(s) },
        "route" to { EaNormalize.screenKey("/a/$s/b") },
    )

    private fun ms(f: () -> Any?): Double {
        var best = Double.MAX_VALUE
        // Best of 3, so a GC pause on a loaded host does not fail the gate; a superlinear input is slow every time.
        repeat(3) {
            val t = System.nanoTime()
            f()
            best = minOf(best, (System.nanoTime() - t) / 1e6)
            if (best <= 10.0) return best
        }
        return best
    }

    companion object {
        /**
         * EA-20n (QA EA-36b B-A1 / D73q) heads, runs and tails; EA-20o (QA EA-36g R-36g-A1/A2) adds the arrow heads,
         * the bracket and mixed runs, and three tails.
         */
        val B_A1_HEADS = listOf("authorization", "proxy-authorization", "x authorization", "id/authorization", "Authorization:",
            "authorization =>", "AUTHORIZATION->", "x authorization  =>")
        val B_A1_RUNS = listOf("\"", "'", "\\", "\"'", "\\\"", "]", "[", "\"]", "[\\'")
        val B_A1_TAILS = listOf("Bearer", " Bearer", " Bearer abcdefgh12345", "==x", "REDACTED]", "[REDACTED]", "=REDACTED]", "=Bearer",
            "basic", "authorization", ":redacted", "Bearer x", "x:redacted", "=>x", "\":redacted")

        /** QA EA-36g R-36g-A1 (`gen_key36g.py`): a key Authorization name with a separator, a quote-class run, a tail. */
        val KEY_A1_HEADS = listOf("AUTHORIZATION =>", "authorization =>", "authorization=>", "authorization ->", "authorization :",
            "authorization =", "authorization", "authorization ", "x authorization =>", "authorization  =>")
        val KEY_A1_RUNS = listOf("\\", "\"", "[", "'")
        val KEY_A1_TAILS = listOf(":redacted", "", ":redactedx", "x:redacted", "Bearer")

        /**
         * EA-20o: space and Cf runs after a key Authorization name. After an arrow, then `":redacted`, the EA-20n rule
         * rescanned the run once for each shorter space run (quadratic too). Timed on the raw key only: the text
         * surfaces grow superlinearly on any `name->` space run in the EA-20n code too (under 3 ms at 960 units).
         */
        val KEY_WS_RUNS = listOf(" ", "\uFEFF", " \uFEFF")

        /**
         * EA-20p (QA EA-36h R-36h-A1): chained pair names (`Proxy-Authorization-Proxy-Authorization->`), a mark, a
         * space/Cf/SHY run and a tail. Each start of the chain rescanned the run (O(heads × run)).
         */
        val CHAIN_UNITS = listOf("Proxy-Authorization-", "authorization-", "PASSWORD-")
        val CHAIN_MARKS = listOf("->", "-->", " ->", "=>")
        val CHAIN_RUNS = listOf(" \u00ad", " ", "\uFEFF")
        val CHAIN_TAILS = listOf("", "\"", "\"\"x")

        /** [unit] chained [k] times (its last `-` dropped), then [mark]. */
        fun chain(unit: String, k: Int, mark: String) = unit.repeat(k).dropLast(1) + mark

        /** The pair-head name class members that are not `\p{L}`/`\p{N}` (D68 b). */
        val NAME_PUNCT = listOf("\u00ad", "_", ".", "-")

        /** Every separator form of the pair head (D57, D58 c). */
        val SEPARATORS = listOf(":", "=", ">", "->", "=>", "\uFF1D", "\uFF1A", ":=", "==", "&#61;", "&#x3a;", "&equals;", "\\u003d", "\\x3d")

        /** prefix, suffix and between positions of a 1,022-unit run (D68 b). */
        fun shapes(): List<Pair<String, String>> {
            val out = ArrayList<Pair<String, String>>()
            for (p in NAME_PUNCT) for (sep in SEPARATORS) {
                val run = p.repeat(1022)
                val half = p.repeat(511)
                out += "prefix U+${"%04X".format(p[0].code)} '$sep'" to "${sep}x$run"
                out += "suffix U+${"%04X".format(p[0].code)} '$sep'" to "$run${sep}x"
                out += "between U+${"%04X".format(p[0].code)} '$sep'" to "$half${sep}x$half"
                out += "named U+${"%04X".format(p[0].code)} '$sep'" to "pass${p.repeat(500)}word${sep}hunter${p.repeat(500)}"
            }
            return out
        }
    }

    @Test
    fun nameClassRunsAreLinearOnEverySurfaceB3() {
        // Warm the JIT the way an app does before the first long value.
        for (i in 0 until 50) for (f in surfaces("warm password=x$i/token=\"q\" Bearer abc$i").values) f()
        val slow = ArrayList<String>()
        var worst = 0.0
        for ((name, s) in shapes()) for ((surface, f) in surfaces(s)) {
            val t = ms(f)
            worst = maxOf(worst, t)
            if (t > 10.0) slow += "$surface $name: ${"%.1f".format(t)} ms"
        }
        println("D68 b worst ${"%.2f".format(worst)} ms over ${shapes().size * 5} cases")
        assertTrue("over 10 ms per value:\n${slow.joinToString("\n")}", slow.isEmpty())
    }

    // ------------------------------------------------------------------ D68 a (B-2)

    @Test
    fun githubPatIsRedactedOnEverySurfaceB2() {
        val (props, _) = EaNormalize.cleanProps(
            mapOf("plan" to "ref=github_pat_qypat_aaaaaaaaaaaaaaaaaaaaaaa"), setOf("plan"), core::scrubTextAfterShared, core::isSensitiveKey,
        )
        assertEquals("ref=[REDACTED]", props["plan"])
        val pat = "github_pat_11ABCDEFG0qaPatleak0123456789_abcdefghij"
        for ((surface, f) in surfaces("PAT $pat.")) assertTrue("$surface keeps the PAT", !f().toString().contains("qaPatleak"))
    }

    /** Every alternative of KNOWN_KEYS starts with a literal precheck prefix (the list is derived, D68 a). */
    @Test
    fun knownKeyPrefixesAreDerivedFromTheRule() {
        assertTrue(EaPrivacy.KEY_PREFIXES.contains("github_pat_"))
        val body = EaPrivacy.KNOWN_KEYS.pattern
        for ((prefix, rest) in EaPrivacy.KNOWN_KEY_FORMS) {
            assertTrue("'$prefix' is a literal", Regex("[A-Za-z0-9_-]+").matches(prefix))
            assertTrue("'$prefix$rest' is in KNOWN_KEYS", body.contains("$prefix$rest"))
        }
        // No alternative outside the forms: the alternation is exactly the forms, in order.
        assertTrue(body.contains("(?:" + EaPrivacy.KNOWN_KEY_FORMS.joinToString("|") { it.first + it.second } + ")"))
        assertEquals(1, Regex("github_pat_|AKIA|whsec_").findAll(body).count { it.value == "github_pat_" })
        // EA-20l: each form's prefix holds a precheck prefix, and no precheck prefix holds another (none is redundant).
        for ((prefix, _) in EaPrivacy.KNOWN_KEY_FORMS) assertTrue(prefix, EaPrivacy.KEY_PREFIXES.any { prefix.contains(it) })
        for (p in EaPrivacy.KEY_PREFIXES) assertTrue(p, EaPrivacy.KEY_PREFIXES.none { it != p && p.contains(it) })
        assertEquals(listOf("bc", "gh", "github_pat_", "xox", "AKIA", "sk-", "sk_", "rk_", "pk_", "whsec_", "AIza"), EaPrivacy.KEY_PREFIXES.toList())
        // The word prechecks likewise: every rule word holds a precheck word, and none of those holds another.
        for ((words, needs) in listOf(EaPrivacy.NAMED_SECRET_WORDS to EaPrivacy.NAMED_SECRET_NEEDS, EaPrivacy.CODE_WORDS to EaPrivacy.CODE_NEEDS)) {
            for (w in words) assertTrue(w, needs.any { w.contains(it) })
            for (p in needs) assertTrue(p, needs.none { it != p && p.contains(it) })
        }
        assertEquals(EaPrivacy.NAMED_SECRET_WORDS.toList(), EaPrivacy.NAMED_SECRET_NEEDS.toList())
        assertEquals(listOf("otp", "pin", "cvv", "cvc", "code"), EaPrivacy.CODE_NEEDS.toList())
    }

    /** Each word a precheck looks for lets its rule fire (a word missing from a list would make the rule unreachable). */
    @Test
    fun everyPrecheckWordReachesItsRule() {
        val keys = mapOf(
            "bc" to "bcs_" + "a".repeat(24), "bcsdk" to "bcsdk.v1." + "a".repeat(24), "gh" to "ghp_" + "a".repeat(24),
            "github_pat_" to "github_pat_" + "a".repeat(24), "xox" to "xoxb-" + "a".repeat(12), "AKIA" to "AKIA" + "A".repeat(16),
            "sk-" to "sk-" + "a".repeat(24), "sk_" to "sk_live_" + "a".repeat(10), "rk_" to "rk_test_" + "a".repeat(10),
            "pk_" to "pk_live_" + "a".repeat(10), "whsec_" to "whsec_" + "a".repeat(12), "AIza" to "AIza" + "a".repeat(32),
        )
        assertEquals(EaPrivacy.KNOWN_KEY_FORMS.map { it.first }.toSet(), keys.keys)
        for ((p, k) in keys) assertEquals(p, "ref [REDACTED] end", EaPrivacy.scrubText("ref $k end"))
        for (w in EaPrivacy.NAMED_SECRET_WORDS) assertNotEquals(w, "x${w}_abcdef1", EaPrivacy.scrubText("x${w}_abcdef1"))
        for (w in EaPrivacy.CODE_WORDS) assertNotEquals(w, "my $w 482913", EaPrivacy.scrubText("my $w 482913"))
    }

    /** Inputs for the differentials: every string in the v9 vectors plus generated edge cases. */
    private fun corpus(): List<String> {
        val doc = J.obj(dev.bugcapsule.android.core.Json.parse(
            ExperienceD68GatesTest::class.java.getResourceAsStream("/experience/privacy-vectors.json")!!.readBytes().toString(Charsets.UTF_8),
        ))!!
        val out = LinkedHashSet<String>()
        fun walk(v: Any?) {
            when (v) {
                is String -> if (v.length <= 4096) out.add(v)
                is Map<*, *> -> v.values.forEach(::walk)
                is List<*> -> v.forEach(::walk)
            }
        }
        walk(doc)
        val rnd = java.util.Random(68)
        val parts = listOf(
            "password", "PASSWORD", "pa\u017Fsword", "toKen", "\u212Aey", "secret", "api_key", "otp", "pin", "cvv", "code", "Bearer ", "basic ",
            "Authorization: ", "author\u0131zation=", "eyJhbGciOi.eyJzdWIiOi.c2lnbmF0dXJl", "github_pat_", "ghp_", "bcs_", "AKIA", "sk_live_",
            "xoxb-", "whsec_", "AIza", "https://u:p@h.test/", "@", "x@y.test", "4111 1111 1111 1111", "123456", "=", ":", ">", "->", "=>",
            "\uFF1D", "\uFF1A", "&#61;", "\\u003d", "%3D", "%253D", "\u00ad", "\u200b", "\u200f", "_", ".", "-", "[0]", "[password]", " ", "/",
            "\"", "'", "abcdefghij0123456789", "AAAAAAAAAAAAAAAAAAAA", "ok", "\uD835\uDC00", "\uDB40\uDC01", "\u0661\u0662\u0663",
        )
        repeat(4000) {
            val b = StringBuilder()
            repeat(1 + rnd.nextInt(8)) { b.append(parts[rnd.nextInt(parts.size)]) }
            out.add(b.toString())
        }
        return out.toList()
    }

    private fun allSurfaces(s: String): List<Any?> = listOf(
        EaPrivacy.scrubText(s), EaPrivacy.scrubTextCounted(s).second, EaPrivacy.safeLabel(s), EaPrivacy.normalizeElementKey(s),
        EaPrivacy.normalizeScreenKey(s), EaPrivacy.looksSensitive(s), core.scrubTextAfterShared(EaPrivacy.scrubText(s)),
    )

    /** D68 a: prechecks on and off give byte-identical outputs on every surface. */
    @Test
    fun prechecksNeverChangeAnOutput() {
        val inputs = corpus()
        val diffs = ArrayList<String>()
        for (s in inputs) {
            val on = allSurfaces(s)
            EaPrivacy.prechecksForTest = false
            val off = try {
                allSurfaces(s)
            } finally {
                EaPrivacy.prechecksForTest = true
            }
            if (on != off) diffs += "${dev.bugcapsule.android.core.Json.stringify(s)}: $on vs $off"
        }
        println("D68 a precheck differential: ${inputs.size} inputs × 7 surfaces, ${diffs.size} differences")
        assertTrue(diffs.take(20).joinToString("\n"), diffs.isEmpty())
    }

    /** D68 b: the linear pair-head scanner finds the same heads and groups as the regex, from every start. */
    @Test
    fun headScannerMatchesTheRegex() {
        val rnd = java.util.Random(6868)
        val alphabet = listOf(
            "a", "Z", "7", "\u0661", "\u00e9", "\uD835\uDC00", "_", ".", "-", "\u00ad", "\u200b", "\u200f", "\uDB40\uDC01", "\uFEFF", "[", "]", ":", "=", ">",
            "->", "=>", "\uFF1D", "\uFF1A", "&#61;", "&#x3a;", "&equals;", "\\u003d", "\\x3d", "/", "\n", " ", "\t", "\"", "'", "\\", "REDACTED]", ":redacted",
            ":id", "😀", ",", "&",
        )
        val inputs = ArrayList<String>()
        for (s in corpus()) if (s.length <= 300) inputs += s
        repeat(20000) {
            val b = StringBuilder()
            repeat(1 + rnd.nextInt(24)) { b.append(alphabet[rnd.nextInt(alphabet.size)]) }
            inputs += b.toString()
        }
        // Long name and index runs around the 64 limits.
        for (p in NAME_PUNCT + listOf("a", "1")) for (n in listOf(63, 64, 65, 130)) {
            inputs += p.repeat(n) + "=x"
            inputs += "a" + p.repeat(n) + ":" + "\u00ad".repeat(5) + "=x"
            inputs += "pw" + "[" + "i".repeat(n) + "]" + "[x]=v"
        }
        // QA EA-34b R-5 shapes: name runs longer than 64, in groups.
        val r5 = listOf(("b".repeat(129) + ":").repeat(3), ("a\u00ad".repeat(70) + ":\u200bx"), ("_".repeat(129) + "->").repeat(2),
            ("b".repeat(100) + "[i]" + "b".repeat(40) + "=").repeat(2), "b".repeat(200) + "\u00ad".repeat(3) + "=x")
        inputs += r5
        var checks = 0
        for (s in inputs) {
            var from = 0
            while (from <= s.length) {
                val want = EaPrivacy.pairHeadReferenceForTest(s, from)
                val got = EaPrivacy.pairHeadForTest(s, from)
                checks++
                if (want == null || got == null) {
                    assertEquals("${dev.bugcapsule.android.core.Json.stringify(s)} from $from", want?.toList(), got?.toList())
                } else {
                    assertArrayEquals("${dev.bugcapsule.android.core.Json.stringify(s)} from $from", want, got)
                }
                from++
            }
        }
        println("D68 b head differential: ${inputs.size} inputs, $checks starts, 0 differences")
        // R-5: one scanner (memo shared) from every start, in both orders, as the regex.
        var shared = 0
        for (s in inputs.take(3000) + r5) {
            val want = (0..s.length).map { from -> EaPrivacy.pairHeadReferenceForTest(s, from)?.toList() }
            for (rev in listOf(false, true)) assertEquals("${dev.bugcapsule.android.core.Json.stringify(s)} rev=$rev", want, EaPrivacy.pairHeadsSharedForTest(s, rev))
            shared++
        }
        println("R-5 shared-scanner differential: $shared inputs, 0 differences")
        // The pairs() start filter: the same match as PAIR.find from every start.
        var pairChecks = 0
        val pairInputs = inputs + listOf("_".repeat(200) + ":x", "-".repeat(130) + ">x", "a".repeat(127) + "->v", "a".repeat(128) + "->v",
            "a".repeat(129) + "->v", "\"" + "a".repeat(128) + "\": x", "\"" + "a".repeat(129) + "\": x", "\\\"tok\\\" = v", "pass-\u200f>v", "x \u200b\u00a0 = v") +
            // D72 e: mark runs that lead to no value, or to one after punctuation, quotes or `rubf`.
            listOf("", "&x", ",x", "}x", "x", "#", "'x'", "\"x\"", "r'x'", "\\'x'", " x", "\u200bx", "\uD83D\uDE00", "\uDB40\uDC01x", ":x", ">x").flatMap { t ->
                listOf("password" + "=".repeat(200) + t, "\"pw\"" + "=>".repeat(60) + t, "a".repeat(128) + ":" + "=".repeat(100) + t, "pw" + "= ".repeat(50) + t,
                    "pw-\u200f>" + "=".repeat(80) + t, "pw:" + "\u00ad=".repeat(60) + t)
            }
        for (s in pairInputs) {
            var from = 0
            while (from <= s.length) {
                assertEquals("${dev.bugcapsule.android.core.Json.stringify(s)} from $from", EaPrivacy.pairMatchForTest(s, from, true), EaPrivacy.pairMatchForTest(s, from, false))
                pairChecks++
                from++
            }
        }
        println("D68 b pairs differential: ${pairInputs.size} inputs, $pairChecks starts, 0 differences")
    }


    private fun luhnOk(d: String): Boolean {
        var sum = 0
        for ((k, ch) in d.reversed().withIndex()) {
            var x = ch - '0'
            if (k % 2 == 1) {
                x *= 2
                if (x > 9) x -= 9
            }
            sum += x
        }
        return sum % 10 == 0
    }

    /** [body] with the Luhn check digit that makes it a card number. */
    private fun withCheckDigit(body: String): String = ('0'..'9').map { body + it }.first(::luhnOk)

    /**
     * EA-34b R-2: the card precheck reads the card rules' shared minimum. A threshold above it would skip a 13-digit
     * card in the `Redactor.text` port; one below it would run the card rule where it cannot match.
     */
    @Test
    fun cardPrecheckThresholdIsTheCardRuleMinimumR2() {
        assertEquals(13, EaPrivacy.MIN_CARD_DIGITS)
        assertEquals(19, EaPrivacy.MAX_CARD_DIGITS)
        assertTrue(EaPrivacy.spacedCardPatternForTest, EaPrivacy.spacedCardPatternForTest.contains("{12,18}"))
        for (d in listOf("1", "0", "9")) {
            assertEquals(d, false, EaPrivacy.cardPrecheckForTest("x" + d.repeat(12) + "y"))
            assertEquals(d, true, EaPrivacy.cardPrecheckForTest("x" + d.repeat(13) + "y"))
            assertEquals(d, true, EaPrivacy.cardPrecheckForTest(d.repeat(7) + " " + d.repeat(6)))
        }
        assertEquals(false, EaPrivacy.cardPrecheckForTest("\u0661".repeat(20)))
        // Every length the card rules accept, in the `Redactor.text` port alone and on the full scrub.
        for (len in 12..20) {
            val card = withCheckDigit("4" + "9".repeat(len - 2))
            val spaced = card.chunked(4).joinToString(" ")
            val want = len in 13..19
            val port = EaPrivacy.redactorTextForTest("card $spaced end")
            assertEquals("$len port", if (want) "card [REDACTED] end" to 1 else "card $spaced end" to 0, port)
            assertEquals("$len scrub", if (want) "card [REDACTED] end" else "card $spaced end", EaPrivacy.scrubText("card $spaced end"))
            assertEquals("$len number", if (want) "[REDACTED]" else java.math.BigInteger(card), EaPrivacy.scrubNumber(java.math.BigInteger(card)))
        }
        val zeros = "0".repeat(13)
        assertEquals("[REDACTED]" to 1, EaPrivacy.redactorTextForTest(zeros))
        assertEquals("[REDACTED]", EaPrivacy.scrubNumber(4222222222222L))
    }

    /** `s`, `k` and `i` spelled with a character that case-folds to them (`ſ`, Kelvin sign, dotless `ı`). */
    private fun foldedSpelling(w: String): String? {
        val i = w.indexOfFirst { it == 's' || it == 'k' || it == 'i' }
        if (i < 0) return null
        val r = when (w[i]) {
            's' -> '\u017F'
            'k' -> '\u212A'
            else -> '\u0131'
        }
        return w.substring(0, i) + r + w.substring(i + 1)
    }

    private fun spellings(w: String): List<String> = listOfNotNull(w, w.uppercase(), w.replaceFirstChar { it.uppercase() }, foldedSpelling(w))

    /**
     * EA-34b R-2: each precheck anchor, as the only anchor in a text, lets its rule run: the output is the one with
     * every precheck off, and that rule changed the text. Each word in every casing, each single-character gate.
     */
    @Test
    fun eachPrecheckAnchorAloneReachesItsRuleR2() {
        fun off(f: () -> Pair<String, Int>): Pair<String, Int> {
            EaPrivacy.prechecksForTest = false
            return try {
                f()
            } finally {
                EaPrivacy.prechecksForTest = true
            }
        }
        val failures = ArrayList<String>()
        fun check(kind: String, v: String, f: (String) -> Pair<String, Int>) {
            val on = f(v)
            val all = off { f(v) }
            if (on != all || all.second == 0) failures += "$kind ${dev.bugcapsule.android.core.Json.stringify(v)}: $on vs $all"
        }
        val tok = "Zq9xWv8uTs"
        val port = EaPrivacy::redactorTextForTest
        val scrub = { v: String -> EaPrivacy.scrubTextCounted(v) }
        for (w in listOf("bearer", "basic", "token", "digest", "apikey")) for (sp in spellings(w)) check("scheme", "x $sp $tok", port)
        for (sp in spellings("authorization")) check("auth", "$sp, $tok", port)
        check("jwt", "x eyJabcde.fghij.klmno y", port)
        val keys = mapOf(
            "bc" to "bcs_" + "a".repeat(24), "bcsdk" to "bcsdk.v1." + "a".repeat(24), "gh" to "ghp_" + "a".repeat(24),
            "github_pat_" to "github_pat_" + "a".repeat(24), "xox" to "xoxb-" + "a".repeat(12), "AKIA" to "AKIA" + "A".repeat(16),
            "sk-" to "sk-" + "a".repeat(24), "sk_" to "sk_live_" + "a".repeat(10), "rk_" to "rk_test_" + "a".repeat(10),
            "pk_" to "pk_live_" + "a".repeat(10), "whsec_" to "whsec_" + "a".repeat(12), "AIza" to "AIza" + "a".repeat(32),
        )
        assertEquals(EaPrivacy.KNOWN_KEY_FORMS.map { it.first }.toSet(), keys.keys)
        for (k in keys.values) check("key", "ref $k end", port)
        check("userinfo", "go https://u:pw@h.test/x", port)
        for (mark in listOf(": ", "= ", " -> ", "=>")) check("pair", "password${mark}abc", port)
        check("email", "mail <x@y.test> now", scrub)
        // The fold the word prechecks read: ASCII lowercased, a character that case-folds to an ASCII letter mapped to
        // it, every other character kept as it is (only the ASCII-only fast path lowercases the whole string).
        assertEquals("password key i i", EaPrivacy.foldedForTest("PA\u017FSWORD \u212Aey \u0131 \u0130"))
        assertEquals("\u00C0b \u00E9 \u00B5", EaPrivacy.foldedForTest("\u00C0B \u00E9 \u00B5"))
        assertEquals("ab", EaPrivacy.foldedForTest("AB"))
        for (w in EaPrivacy.NAMED_SECRET_WORDS) for (sp in spellings(w)) check("named", "(x${sp}_abcdef1)", scrub)
        for (w in EaPrivacy.CODE_WORDS) for (sp in spellings(w)) check("code", "my $sp 482913", scrub)
        assertTrue(failures.joinToString("\n"), failures.isEmpty())
    }

    /** EA-34b R-3: the regex-free edge trims give the outputs of the regexes they replace (timings: EA-20.md). */
    @Test
    fun edgeTrimsMatchTheirRegexesR3() {
        val alphabet = listOf(
            "\t", "\n", "\u000B", "\u000C", "\r", " ", "\u00A0", "\u1680", "\u2000", "\u2003", "\u200A", "\u2028", "\u2029", "\u202F",
            "\u205F", "\u3000", "\uFEFF", "\u180E", "\u200B", "\u0085", "\r\n", "a", "/", ">", "\u00AD", "\u200C", "\uD83D\uDE00", "\uD83D",
        )
        val rnd = java.util.Random(2034)
        val inputs = ArrayList<String>()
        inputs += listOf("", " ", "\u0085", " \u0085", "a \u0085", "\u0085 ", " a \u0085", "\u200b\u0085", "id/" + "\u2003".repeat(1019) + ">x")
        repeat(30000) {
            val b = StringBuilder()
            repeat(rnd.nextInt(10)) { b.append(alphabet[rnd.nextInt(alphabet.size)]) }
            inputs += b.toString()
        }
        for (s in inputs) for (which in 0..2) {
            assertEquals("${dev.bugcapsule.android.core.Json.stringify(s)} trim $which", EaPrivacy.edgeTrimForTest(s, which, true), EaPrivacy.edgeTrimForTest(s, which, false))
        }
    }

    /** Top-level alternatives of a regex fragment (a `|` outside groups and character classes splits). */
    private fun topAlternatives(s: String): List<String> {
        val out = ArrayList<String>()
        var depth = 0
        var inClass = false
        var start = 0
        var i = 0
        while (i < s.length) {
            val ch = s[i]
            when {
                ch == '\\' -> i++
                inClass -> if (ch == ']') inClass = false
                ch == '[' -> inClass = true
                ch == '(' -> depth++
                ch == ')' -> depth--
                ch == '|' && depth == 0 -> {
                    out += s.substring(start, i)
                    start = i + 1
                }
            }
            i++
        }
        out += s.substring(start)
        return out
    }

    /** The words of each precheck-gated rule, read from its compiled pattern (null when the rule is not in its shape). */
    private fun ruleWords(name: String, pattern: String): List<String>? {
        val b = EaPrivacy.wordBoundaryForTest
        if (!pattern.startsWith(b)) return null
        val rest = pattern.substring(b.length)
        val group = when (name) {
            "scheme" -> Regex("""^\(([^()\[\]]+)\)\[""").find(rest)?.groupValues?.get(1)
            "code" -> Regex("""^\(([^()\[\]]+)\)\(\(\?:""").find(rest)?.groupValues?.get(1)
            "named" -> Regex("""^\[A-Za-z0-9_-\]\*\(\?:([^()\[\]]+)\)\[-_:=\]""").find(rest)?.groupValues?.get(1)
            "context" -> {
                // D73 d: the rule opens with a lookahead naming the same word; both must agree.
                val word = """(?:\(\?:([^()\[\]]+)\)|([A-Za-z]+))\["""
                fun w(m: MatchResult?) = m?.let { it.groupValues[1].ifEmpty { it.groupValues[2] } }
                val guard = Regex("""^\(\?=\(\?:proxy-\)\?$word""").find(rest)
                val at = if (rest.startsWith("(?=")) rest.indexOf("((?:proxy-)?", 1) else 0
                // The word may be followed by a group (`(?:[…`) as well as by the quote class.
                val mainWord = word.removeSuffix("""\[""") + """(?:\(\?:)?\["""
                val main = if (at < 0) null else w(Regex("""^\(\(\?:proxy-\)\?$mainWord""").find(rest.substring(at)))
                if (rest.startsWith("(?=") && w(guard) != main) null else main
            }
            "jwt" -> Regex("""^([A-Za-z0-9]+)\[A-Za-z0-9_-\]\{5,\}""").find(rest)?.groupValues?.get(1)
            "keys" -> if (rest.startsWith("(?:") && rest.endsWith(")" + b)) {
                return topAlternatives(rest.substring(3, rest.length - 1 - b.length)).map { a -> a.takeWhile { it.isLetterOrDigit() || it == '_' || it == '-' } }
            } else {
                null
            }
            else -> null
        } ?: return null
        return group.split('|')
    }

    /**
     * EA-20m (QA EA-35 R-A1): no rule and its precheck can drift apart. For each precheck-gated rule, its compiled pattern
     * is parsed: every alternative holds a precheck entry, the precheck is exactly the minimal set of the rule's words
     * (no entry the rule lacks), and the words are the backend's. A word added to a rule only, to a list only, or to
     * both fails here.
     */
    @Test
    fun everyPrecheckListIsExactlyItsRuleR_A1() {
        val backend = mapOf(
            "scheme" to listOf("bearer", "basic", "token", "digest", "apikey"),
            "context" to listOf("authorization"),
            "jwt" to listOf("eyJ"),
            "keys" to listOf("bc", "bcsdk", "gh", "github_pat_", "xox", "AKIA", "sk-", "sk_", "rk_", "pk_", "whsec_", "AIza"),
            "named" to listOf("secret", "passwd", "password", "passcode", "token", "apikey", "api_key", "privatekey"),
            "code" to listOf("otp", "pin", "cvv", "cvc", "code", "passcode"),
        )
        val rules = EaPrivacy.precheckRulesForTest()
        assertEquals(backend.keys, rules.keys)
        for ((name, rule) in rules) {
            val (pattern, ignoreCase, needs) = rule
            val words = ruleWords(name, pattern)
            assertTrue("$name: the rule is not in its parsed shape: $pattern", words != null)
            for (w in words!!) assertTrue("$name: '$w' is not a literal word", Regex("[A-Za-z0-9_-]+").matches(w))
            val ws = if (ignoreCase) words.map { it.lowercase() } else words
            assertEquals("$name: the rule's words are the backend's", backend[name], ws)
            // Rule to precheck: every alternative holds an entry (a text the rule matches opens the gate).
            for (w in ws) assertTrue("$name: rule word '$w' has no precheck entry in ${needs.toList()}", needs.any { w.contains(it) })
            // Precheck to rule: the entries are exactly the minimal rule words (none the rule lacks, none redundant).
            val minimal = ws.distinct().filter { p -> ws.none { q -> q != p && p.contains(q) } }
            assertEquals("$name: precheck", minimal.toSet(), needs.toSet())
            assertEquals("$name: duplicate precheck entry", needs.size, needs.toSet().size)
            if (ignoreCase) for (n in needs) assertEquals("$name: '$n' must be lowercase (read on folded text)", n.lowercase(), n)
        }
    }

    /**
     * EA-20m (QA EA-35 R-A2): the D44 card step's bounds (MIN_CARD_DIGITS..MAX_CARD_DIGITS, 13..19) on every surface.
     * 12-digit Luhn numbers are kept, 13- and 19-digit ones are masked, and 20-digit ones are handled as today, in four
     * spellings (plain, glued to a letter, `%20`-separated, spaced in a sentence). Each row is
     * [input, prop, label, elementKey of `id/` + input, screenKey, route `/a/` + input + `/b`, scrubText].
     */
    @Test
    fun cardSpansBoundsArePinnedOnEverySurfaceR_A2() {
        val want = """[
            ["411111111117","411111111117","411111111117","id/:id",":id","/a/:id/b","411111111117"],
            ["x411111111117","x411111111117","x411111111117","id/x411111111117","x411111111117","/a/x411111111117/b","x411111111117"],
            ["411%20111%20111%20117","411%20111%20111%20117","411%20111%20111%20117","id/411 111 111 117","411 111 111 117","/a/411 111 111 117/b","411%20111%20111%20117"],
            ["card 4111 1111 1117 end","card 4111 1111 1117 end","card 4111 1111 1117 end","id/card :id :id :id end","card 4111 1111 1117 end","/a/card 4111 1111 1117 end/b","card 4111 1111 1117 end"],
            ["422222222222","422222222222","422222222222","id/:id",":id","/a/:id/b","422222222222"],
            ["x422222222222","x422222222222","x422222222222","id/x422222222222","x422222222222","/a/x422222222222/b","x422222222222"],
            ["422%20222%20222%20222","422%20222%20222%20222","422%20222%20222%20222","id/422 222 222 222","422 222 222 222","/a/422 222 222 222/b","422%20222%20222%20222"],
            ["card 4222 2222 2222 end","card 4222 2222 2222 end","card 4222 2222 2222 end","id/card :id :id :id end","card 4222 2222 2222 end","/a/card 4222 2222 2222 end/b","card 4222 2222 2222 end"],
            ["4111111111119","[REDACTED]",null,"id/:redacted",":redacted","/a/:redacted/b","[REDACTED]"],
            ["x4111111111119","x[REDACTED]",null,"id/x:redacted",":redacted","/a/:redacted/b","x[REDACTED]"],
            ["411%20111%20111%20111%209","[REDACTED]",null,"id/:redacted",":redacted","/a/:redacted/b","[REDACTED]"],
            ["card 4111 1111 1111 9 end","card [REDACTED] end",null,"id/card :redacted end",":redacted","/a/:redacted/b","card [REDACTED] end"],
            ["4222222222222","[REDACTED]",null,"id/:redacted",":redacted","/a/:redacted/b","[REDACTED]"],
            ["x4222222222222","x[REDACTED]",null,"id/x:redacted",":redacted","/a/:redacted/b","x[REDACTED]"],
            ["422%20222%20222%20222%202","[REDACTED]",null,"id/:redacted",":redacted","/a/:redacted/b","[REDACTED]"],
            ["card 4222 2222 2222 2 end","card [REDACTED] end",null,"id/card :redacted end",":redacted","/a/:redacted/b","card [REDACTED] end"],
            ["4111111111111111110","[REDACTED]",null,"id/:redacted",":redacted","/a/:redacted/b","[REDACTED]"],
            ["x4111111111111111110","x[REDACTED]",null,"id/x:redacted",":redacted","/a/:redacted/b","x[REDACTED]"],
            ["411%20111%20111%20111%20111%20111%200","[REDACTED]",null,"id/:redacted",":redacted","/a/:redacted/b","[REDACTED]"],
            ["card 4111 1111 1111 1111 110 end","card [REDACTED] 110 end",null,"id/card :redacted 110 end",":redacted","/a/:redacted/b","card [REDACTED] 110 end"],
            ["4222222222222222224","[REDACTED]",null,"id/:redacted",":redacted","/a/:redacted/b","[REDACTED]"],
            ["x4222222222222222224","x[REDACTED]",null,"id/x:redacted",":redacted","/a/:redacted/b","x[REDACTED]"],
            ["422%20222%20222%20222%20222%20222%204","[REDACTED]",null,"id/:redacted",":redacted","/a/:redacted/b","[REDACTED]"],
            ["card 4222 2222 2222 2222 224 end","card [REDACTED] end",null,"id/card :redacted end",":redacted","/a/:redacted/b","card [REDACTED] end"],
            ["41111111111111111115","41111111111111111115","41111111111111111115","id/:id",":id","/a/:id/b","41111111111111111115"],
            ["x41111111111111111115","x41111111111111111115","x41111111111111111115","id/:id",":id","/a/:id/b","x41111111111111111115"],
            ["411%20111%20111%20111%20111%20111%2015","411%20111%20111%20111%20111%20111%2015","411%20111%20111%20111%20111%20111%2015","id/411 111 111 111 111 111 15","411 111 111 111 111 111 15","/a/411 111 111 111 111 111 15/b","411%20111%20111%20111%20111%20111%2015"],
            ["card 4111 1111 1111 1111 1115 end","card [REDACTED] 1115 end",null,"id/card :redacted :id end",":redacted","/a/:redacted/b","card [REDACTED] 1115 end"],
            ["42222222222222222228","42222222222222222228","42222222222222222228","id/:id",":id","/a/:id/b","42222222222222222228"],
            ["x42222222222222222228","x42222222222222222228","x42222222222222222228","id/:id",":id","/a/:id/b","x42222222222222222228"],
            ["422%20222%20222%20222%20222%20222%2028","422%20222%20222%[REDACTED]",null,"id/422 222 222 222 222 222 28","422 222 222 222 222 222 28","/a/422 222 222 222 222 222 28/b","422%20222%20222%[REDACTED]"],
            ["card 4222 2222 2222 2222 2228 end","card 4222 2222 2222 2222 2228 end","card 4222 2222 2222 2222 2228 end","id/card :id :id :id :id :id end","card 4222 2222 2222 2222 2228 end","/a/card 4222 2222 2222 2222 2228 end/b","card 4222 2222 2222 2222 2228 end"]
        ]"""
        val rows = (dev.bugcapsule.android.core.Json.parse(want) as List<*>).map { (it as List<*>) }
        val inputs = ArrayList<String>()
        for (len in listOf(12, 13, 19, 20)) for (fill in listOf('1', '2')) {
            val c = withCheckDigit("4" + fill.toString().repeat(len - 2))
            inputs += listOf(c, "x$c", c.chunked(3).joinToString("%20"), "card " + c.chunked(4).joinToString(" ") + " end")
        }
        assertEquals(inputs, rows.map { it[0] })
        for ((i, v) in inputs.withIndex()) {
            val prop = EaNormalize.cleanProps(mapOf("p" to v), setOf("p"), core::scrubTextAfterShared, core::isSensitiveKey).first["p"]
            val got = listOf(v, prop, EaNormalize.label(v, core::scrubTextAfterShared), EaNormalize.elementKey("id/$v"), EaNormalize.screenKey(v),
                EaNormalize.screenKey("/a/$v/b"), EaPrivacy.scrubText(v))
            assertEquals(v, rows[i], got)
        }
        // The plain bounds, stated: 12 kept everywhere, 13 and 19 masked everywhere.
        for (row in rows) {
            val digits = (row[0] as String).count { it in '0'..'9' }
            if (digits == 12) assertEquals(row[0] as String, row[0], row[6])
            if (digits == 13 || digits == 19) {
                assertTrue(row.toString(), row.drop(1).all { it == null || it.toString().contains("REDACTED") || it.toString().contains(":redacted") })
            }
        }
    }

    /** D72 e: code words and auth names before long space, Cf or mixed runs, up to the capture cap. */
    private fun d72eInputs(): List<String> {
        val heads = listOf("otp", "pin", "cvv", "cvc", "code", "passcode", "OTP", "my otp", "otp is", "authorization", "Authorization:",
            "proxy-authorization", "authorization=", "bearer", "password", "secret", "token", "x", "a".repeat(128), "\"pw\"")
        val runs = listOf(" ", "\t", "\u00a0", "\u2003", "\u3000", "\u200b", "\u00ad", "\u200f", " \u200b", " is", ":", "=", " :", "\n", " #", "\"", "'", "\\", "]", "[", "\"]", "[\"", "\\\"", "\uFEFF", "\u2028", " \uFEFF")
        val tails = listOf("", "x", "12", ":", "#")
        val out = ArrayList<String>()
        for (h in heads) for (r in runs) for (t in tails) {
            for (cap in listOf(1024, 1025)) {
                val n = (cap - h.length - t.length) / r.length
                out += h + r.repeat(n) + t
            }
        }
        return out
    }

    /** D72 e: the rewritten rules find the same matches and groups as the patterns they replaced. */
    @Test
    fun d72eRulesMatchTheirOldPatterns() {
        val rnd = java.util.Random(72)
        val parts = listOf("otp", "PIN", "code", "passcode", "cvv", "authorization", "proxy-", "Bearer", " ", "  ", "\t", "\u00a0", "\u200b", "\u00ad",
            ":", "=", "#", ",", "=>", "->", "\"", "'", "\\", "[", "]", "is", "was", " are", "123", "4567", "12345678", "123456789", "x", "abc_def",
            "[REDACTED]", "\n", ":redacted", ":REDACTED", "redacted", "/", ">", "\uFEFF", "Authorization", "-", "=>x", "\u2028")
        val inputs = ArrayList<String>(corpus())
        repeat(30000) {
            val b = StringBuilder()
            repeat(1 + rnd.nextInt(10)) { b.append(parts[rnd.nextInt(parts.size)]) }
            inputs += b.toString()
        }
        inputs += d72eInputs()
        // The B-A1 family at the cap is left out here: the old AUTH_CONTEXT patterns take 60-185 ms on each of those
        // values (B-A1 itself). ea20nAuthContextMatchesItsOldPatterns covers that family at run lengths up to 200.
        inputs += d73dInputs(bA1 = false)
        // D73 d: a key Authorization value found only by a shorter quote run (the value may not start with `/` or `>`).
        for (h in listOf("authorization", "Authorization", "proxy-authorization")) for (q in listOf("\"", "'", "\\\"", "]\"", "\"\"", "\"]", "'\"'"))
            for (t in listOf("", "/", "/x", ">", ">x", "x")) inputs += h + q + t
        var checks = 0
        for ((name, now, old) in EaPrivacy.d72eRulesForTest) for (s in inputs) {
            val want = old.findAll(s).map { m -> listOf(m.range) + m.groups.map { it?.range } }.toList()
            val got = now.findAll(s).map { m -> listOf(m.range) + m.groups.map { it?.range } }.toList()
            assertEquals("$name ${dev.bugcapsule.android.core.Json.stringify(s)}", want, got)
            checks++
        }
        println("D72 e rule differential: ${inputs.size} inputs × ${EaPrivacy.d72eRulesForTest.size} rules, $checks checks, 0 differences")
    }

    /** D72 e gate: ≤ 10 ms per value (best of 3) on every surface, for every head, run and tail at the cap. */
    @Test
    fun d72eLongRunsAfterCodeWordsAreLinear() {
        var worst = 0.0
        var worstAt = ""
        val slow = ArrayList<String>()
        for (s in d72eInputs()) for ((surface, f) in surfaces(s)) {
            val t = ms(f)
            if (t > worst) {
                worst = t
                worstAt = "$surface ${dev.bugcapsule.android.core.Json.stringify(s.take(24))}…(${s.length})"
            }
            if (t > 10.0) slow += "$surface ${dev.bugcapsule.android.core.Json.stringify(s.take(24))}…(${s.length}) ${"%.1f".format(t)} ms"
        }
        println("D72 e gate: ${d72eInputs().size} values × ${surfaces("").size} surfaces, worst ${"%.2f".format(worst)} ms at $worstAt, ${slow.size} over 10 ms")
        assertTrue(slow.take(20).joinToString("\n"), slow.isEmpty())
    }

    /** D73 d (iOS QA EA-34c/d shapes), each at the 1,024- and 1,025-unit caps. */
    private fun d73dInputs(bA1: Boolean = true): List<String> {
        val out = ArrayList<String>()
        fun fill(head: String, run: String, tail: String) {
            for (cap in listOf(1024, 1025)) out += head + run.repeat(maxOf(0, (cap - head.length - tail.length) / run.length)) + tail
        }
        // EA-20n (QA EA-36b B-A1, D73q): a quote or backslash run after an Authorization name, then a tail on which
        // the rule fails later.
        if (bA1) for (head in B_A1_HEADS) for (run in B_A1_RUNS) for (tail in B_A1_TAILS) fill(head, run, tail)
        // EA-20p (QA EA-36h R-36h-A1): chained heads at the cap, on every surface.
        if (bA1) for (unit in CHAIN_UNITS.take(2)) for (k in listOf(1, 4, 8, 24)) for (mark in CHAIN_MARKS) for (run in CHAIN_RUNS)
            for (tail in CHAIN_TAILS) fill(chain(unit, k, mark), run, tail)
        // EA-20o (QA EA-36g R-36g-A1): the key family, raw at the cap on `elementKeyRaw`.
        if (bA1) for (head in KEY_A1_HEADS) for (run in KEY_A1_RUNS + KEY_WS_RUNS) for (tail in KEY_A1_TAILS) fill(head, run, tail)
        fill("authorization", "\uFEFF", "=x")
        fill("Authorization", "\uFEFF", ": x")
        for (run in listOf(" ", "\t", "\u00a0", "\u2028", "\u200b", "\u00ad", "\uFEFF", "\u200f", "\"", "'", "\\\"", " \"", "\" ", "'\uFEFF", " \uFEFF"))
            for (tail in listOf("", "x", "=x", ": x", "\"x\"")) {
                fill("authorization", run, tail)
                fill("proxy-authorization:", run, tail)
            }
        for (tail in listOf("@", "@c", "@c.de", "x", "")) fill("a@b", ".", tail)
        fill("x a@b", ".", "@")
        for (w in listOf("cvv", "otp", "code", "CVV", "my otp")) for (run in listOf("\uFEFF", "\u2028", " \uFEFF", "\uFEFF ", "\u2028 "))
            for (tail in listOf("x 123", "123", ":123", "")) fill(w, run, tail)
        for (head in listOf("password", "token=", "pw:", "secret_", "\"password\"", "x.password", "pw[0]", "api_key", "q:"))
            for (tail in listOf("=x", ":x", "", "x", "->x", "\"x\"", "-\"x\"", ":\"x\"", "'x'", "&x"))
                for (run in listOf("\u00ad\uFEFF", "\u00ad", "\u00ad \uFEFF", "\u00ad\u200b")) fill(head, run, tail)
        for (run in listOf(" ", "\"", "\uFEFF", "\u00ad")) for (tail in listOf(":redacted", "/", ">", "/x")) {
            fill("authorization", run, tail)
            fill("Authorization:", run, tail)
        }
        return out
    }

    /**
     * EA-20n (QA EA-36b B-A1): the [B_A1_HEADS] × [B_A1_RUNS] × [B_A1_TAILS] family grows linearly: the time at
     * 960 units over the time at 240 (best of 5 each, interleaved so load hits both) stays under 8 (a linear rule
     * gives about 4, the old quadratic one 16 or more). Both sizes stay under the 1,024-unit cap on every surface
     * (`route` adds 5 units), so both take the same path; the cap itself is gated in [d73dShapesAreLinear]. Values
     * under 0.5 ms at 960 are too short to compare; any value over 10 ms fails. EA-20o: QA's EA-36g key family and
     * [KEY_WS_RUNS] are timed the same way on the raw key (`elementKeyRaw`).
     */
    @Test
    fun bA1QuoteRunsAfterAuthorizationGrowLinearly() {
        val bad = ArrayList<String>()
        var worst = 0.0
        var worstAt = ""
        var shapes = 0
        fun measure(head: String, run: String, tail: String, only: String?, value: ((Int) -> String)? = null) {
            shapes++
            fun v(cap: Int) = value?.invoke(cap) ?: (head + run.repeat((cap - head.length - tail.length) / run.length) + tail)
            val small = v(240)
            val big = v(960)
            for ((surface, f) in surfaces(big)) {
                if (only != null && surface != only) continue
                val g = surfaces(small).getValue(surface)
                f(); g()
                var tBig = Double.MAX_VALUE
                var tSmall = Double.MAX_VALUE
                repeat(5) {
                    var a = System.nanoTime(); g(); tSmall = minOf(tSmall, (System.nanoTime() - a) / 1e6)
                    a = System.nanoTime(); f(); tBig = minOf(tBig, (System.nanoTime() - a) / 1e6)
                }
                val ratio = tBig / maxOf(tSmall, 1e-3)
                val at = "$surface ${dev.bugcapsule.android.core.Json.stringify(big.take(24))}…${dev.bugcapsule.android.core.Json.stringify(tail)}"
                if (tBig > worst) {
                    worst = tBig
                    worstAt = at
                }
                if (tBig > 10.0 || (tBig >= 0.5 && ratio > 8.0)) bad += "$at ${"%.2f".format(tSmall)} → ${"%.2f".format(tBig)} ms (×${"%.1f".format(ratio)})"
            }
        }
        for (head in B_A1_HEADS) for (run in B_A1_RUNS) for (tail in B_A1_TAILS) measure(head, run, tail, null)
        // EA-20o (QA EA-36g R-36g-A1): QA's key family and the key space runs on the raw key.
        for (head in KEY_A1_HEADS) for (run in KEY_A1_RUNS + KEY_WS_RUNS) for (tail in KEY_A1_TAILS) measure(head, run, tail, "elementKeyRaw")
        for (head in B_A1_HEADS) for (run in KEY_WS_RUNS) for (tail in B_A1_TAILS) measure(head, run, tail, "elementKeyRaw")
        // EA-20p (QA EA-36h R-36h-A1): a chain an eighth of the value long (so both sizes stay under 128 starts), then
        // the run, on every surface. O(heads × run) grows ×16 here; linear ×4.
        for (unit in CHAIN_UNITS) for (mark in CHAIN_MARKS) for (run in CHAIN_RUNS) for (tail in CHAIN_TAILS)
            measure(chain(unit, 1, mark), run, tail, null) { cap ->
                val h = chain(unit, maxOf(1, cap / 8 / unit.length), mark)
                h + run.repeat((cap - h.length - tail.length) / run.length) + tail
            }
        println("B-A1 growth: $shapes shapes (${B_A1_HEADS.size * B_A1_RUNS.size * B_A1_TAILS.size} × ${surfaces("").size} surfaces, the rest on the raw key), worst ${"%.2f".format(worst)} ms at $worstAt, ${bad.size} over")
        assertTrue(bad.take(30).joinToString("\n"), bad.isEmpty())
    }

    /**
     * EA-20n: the rewritten [EaPrivacy] AUTH_CONTEXT head against the EA-20m rule and the original one: QA's B-A1
     * family, every UTF-16 unit in each class position of the head, and random strings (`EA20N_DIFF_N`, default
     * 200,000; the evidence run used 1,200,000).
     */
    @Test
    fun ea20nAuthContextMatchesItsOldPatterns() {
        val rules = EaPrivacy.d72eRulesForTest.filter { it.first == "AUTH_CONTEXT" || it.first == "AUTH_CONTEXT_EA20M" }
        assertEquals(2, rules.size)
        val now = rules[0].second
        val olds = rules.map { it.third }
        fun groups(r: Regex, s: String) = r.findAll(s).map { m -> listOf(m.range) + m.groups.map { it?.range } }.toList()
        var checks = 0L
        fun check(s: String) {
            val got = groups(now, s)
            for (old in olds) {
                assertEquals(dev.bugcapsule.android.core.Json.stringify(s), groups(old, s), got)
                checks++
            }
        }
        // Every UTF-16 unit in each class position: after the name, inside and after the first quote run, around the
        // separator, inside the second quote run, as the value lead, and before the name.
        val templates = listOf(
            "authorization#x", "authorization\"#\"Bearer abc", "authorization\"\"#Bearer", "authorization#: \"tok",
            "authorization: #\"tok", "authorization=#[x", "Authorization:\"\"#==x", "proxy-authorization\\#REDACTED]",
            "x#authorization: tok", "authorization #Bearer abcdefgh1", "authorization\"#", "authorization=>#tok",
        )
        var units = 0
        for (t in templates) for (u in 0..0xFFFF) {
            check(t.replace("#", u.toChar().toString()))
            units++
        }
        val parts = listOf("authorization", "Authorization", "AUTHORIZATION", "proxy-", "proxy-authorization", "\"", "'", "\\", "\\\"", "]", "[",
            " ", "  ", "\t", "\u00a0", "\u3000", "\uFEFF", "\u200b", ":", "=", ",", "=>", "->", "==", "-", ">", "Bearer", "bearer", "basic",
            "token", "digest", "apikey", " Bearer", "x", "abc", "abcdefgh12345", "REDACTED]", "[REDACTED]", ":redacted", "/", "&", ";", "}",
            "=\"v\"", "'v'", "\n", "é", "\uD83D\uDE00", "ı", "K")
        val n = System.getenv("EA20N_DIFF_N")?.toIntOrNull() ?: 200_000
        val rnd = java.util.Random(2026_1223)
        repeat(n) {
            val b = StringBuilder()
            repeat(1 + rnd.nextInt(9)) { b.append(parts[rnd.nextInt(parts.size)]) }
            check(b.toString())
        }
        var family = 0
        for (head in B_A1_HEADS) for (run in B_A1_RUNS) for (tail in B_A1_TAILS) for (k in listOf(0, 1, 2, 3, 7, 40, 200)) {
            check(head + run.repeat(k) + tail)
            check(" " + head + run.repeat(k) + tail + " x")
            family += 2
        }
        println("EA-20n AUTH_CONTEXT differential: $units unit-position strings, $n random, $family B-A1 family; $checks checks vs 2 old rules, 0 differences")
    }

    /**
     * EA-20o (QA EA-36g R-36g-A1): the [EaPrivacy] KEY_AUTH_CONTEXT rule with the `:redacted` test after an arrow,
     * against the EA-20n rule and the original one, on match and group ranges: every word of up to `EA20O_WORD_LEN`
     * tokens (default 5; the evidence run used 6) over the separator, quote and bracket alphabet after a name, every
     * UTF-16 unit in each class position, random strings (`EA20O_DIFF_N`, default 100,000) and QA's key family. The
     * family at the cap is compared with the EA-20n rule only (the original one is cubic there).
     */
    @Test
    fun ea20oKeyAuthContextMatchesItsOldPatterns() {
        val rules = EaPrivacy.d72eRulesForTest.filter { it.first == "KEY_AUTH_CONTEXT_EA20N" || it.first == "KEY_AUTH_CONTEXT" }
        assertEquals(2, rules.size)
        val now = rules[0].second
        assertTrue(rules.all { it.second === now })
        val ea20n = rules.single { it.first == "KEY_AUTH_CONTEXT_EA20N" }.third
        val olds = listOf(ea20n, rules.single { it.first == "KEY_AUTH_CONTEXT" }.third)
        fun groups(r: Regex, s: String) = r.findAll(s).map { m -> listOf(m.range) + m.groups.map { it?.range } }.toList()
        var checks = 0L
        fun check(s: String, refs: List<Regex> = olds) {
            val got = groups(now, s)
            for (old in refs) {
                assertEquals(dev.bugcapsule.android.core.Json.stringify(s), groups(old, s), got)
                checks++
            }
        }
        val alphabet = listOf(">", "-", "=", ":", "\"", "'", "\\", "[", "]", " ", "/", "x", "redacted")
        val len = System.getenv("EA20O_WORD_LEN")?.toIntOrNull() ?: 5
        var words = 0L
        val heads = listOf("authorization", "x Authorization")
        fun walk(prefix: String, depth: Int) {
            for (h in heads) check(h + prefix)
            words++
            if (depth == len) return
            for (a in alphabet) walk(prefix + a, depth + 1)
        }
        walk("", 0)
        val templates = listOf(
            "authorization=>#", "authorization=>#:redacted", "authorization ->\"#\":redacted", "authorization=>#\"\":redacted",
            "authorization =>\"\"#redacted", "authorization->[[#", "authorization=>#x", "authorization#=>\":redacted",
            "authorization=#>\":redacted", "authorization: \"\"#x", "authorization=>  #\"'", "authorization\"#=>[:redacted",
        )
        var units = 0
        for (t in templates) for (u in 0..0xFFFF) {
            check(t.replace("#", u.toChar().toString()))
            units++
        }
        val parts = listOf("authorization", "Authorization", "proxy-", "proxy-authorization", "\"", "'", "\\", "]", "[", " ", "  ", "\t",
            "\u00a0", "\uFEFF", "\u200b", "\n", ":", "=", ",", "=>", "->", "-", ">", "/", ":redacted", ":REDACTED", "redacted", "x", "Bearer",
            "abc", "é", "\uD83D\uDE00")
        val n = System.getenv("EA20O_DIFF_N")?.toIntOrNull() ?: 100_000
        val rnd = java.util.Random(2026_1224)
        repeat(n) {
            val b = StringBuilder()
            repeat(1 + rnd.nextInt(10)) { b.append(parts[rnd.nextInt(parts.size)]) }
            check(b.toString())
        }
        var family = 0
        for (head in KEY_A1_HEADS + B_A1_HEADS) for (run in KEY_A1_RUNS + B_A1_RUNS + KEY_WS_RUNS) for (tail in KEY_A1_TAILS + B_A1_TAILS) {
            for (k in listOf(0, 1, 2, 3, 7, 40)) {
                check(head + run.repeat(k) + tail)
                check("id/" + head + run.repeat(k) + tail + "/x")
                family += 2
            }
            check(head + run.repeat((1024 - head.length - tail.length) / run.length) + tail, listOf(ea20n))
            family++
        }
        println("EA-20o KEY_AUTH_CONTEXT differential: $words words (≤ $len tokens) × ${heads.size} heads, $units unit-position strings, $n random, " +
            "$family family; $checks checks, 0 differences")
    }

    /**
     * EA-20p (QA EA-36h R-36h-A1): [EaPrivacy]'s pair starts, which note the name ends where [PAIR] failed, find what
     * `PAIR.find` finds from every start: match range and every group range, with one shared scanner (as `pairs` uses
     * it) in increasing and decreasing start order. `pairs` reads matches only through it, so equal matches give equal
     * output. Inputs: every word of up to `EA20P_FROM_LEN` tokens (default 3) over names, `-`, arrows, marks, space,
     * SHY, BOM, a quote, astral and lone surrogate units; names of 125–131 units before each mark; `EA20P_FROM_N`
     * random strings (default 10,000); every UTF-16 unit in each position of 8 templates; and QA's EA-36h families and
     * the chained heads with short runs. (The whole output against EA-20o, at the cap too, is compared across builds
     * in the EA-20p evidence.)
     */
    @Test
    fun ea20pPairStartsMatchTheRegex() {
        // The hook is private (the public API stays unchanged), so it is reached by reflection.
        val shared = EaPrivacy::class.java.getDeclaredMethod("pairMatchesSharedForTest", String::class.java,
            Boolean::class.javaPrimitiveType, Boolean::class.javaPrimitiveType).apply { isAccessible = true }
        fun matches(s: String, reverse: Boolean, reference: Boolean) = shared.invoke(EaPrivacy, s, reverse, reference)
        val tokens = listOf("Proxy-Authorization", "authorization", "-", "->", "=>", ">", "=", ":", " ", "\u00ad", "\uFEFF", "\"", "x",
            "\uD83D\uDE00", "\uD800", "\uDC00", "_")
        var checks = 0L
        fun check(s: String, orders: List<Boolean> = listOf(false, true)) {
            val want = matches(s, false, true)
            for (reverse in orders) {
                assertEquals("${dev.bugcapsule.android.core.Json.stringify(s)} reverse=$reverse", want, matches(s, reverse, false))
                checks += s.length + 1
            }
        }
        val fromLen = System.getenv("EA20P_FROM_LEN")?.toIntOrNull() ?: 3
        var words = 0L
        fun walk(prefix: String, depth: Int) {
            check(prefix)
            words++
            if (depth == fromLen) return
            for (t in tokens) walk(prefix + t, depth + 1)
        }
        walk("", 0)
        // Names around the 128-unit limit, before each mark and run (both candidate ends in and out of reach).
        for (len in 125..131) for (lead in listOf("", "a-", "\"")) for (mark in CHAIN_MARKS + listOf(":", "=", "-\uFEFF>"))
            for (tail in listOf("", "x", "\"\"x", "\"v\"", " x")) check(lead + "a".repeat(len - 2) + "-b" + mark + " \u00ad ".repeat(3) + tail)
        val rnd = java.util.Random(2026_1224_20)
        repeat(System.getenv("EA20P_FROM_N")?.toIntOrNull() ?: 10_000) {
            val b = StringBuilder()
            repeat(1 + rnd.nextInt(8)) { b.append(tokens[rnd.nextInt(tokens.size)]) }
            check(b.toString())
        }
        var units = 0
        val templates = listOf("Proxy-Authorization-#->  \"", "a-b#-> \u00adx", "authorization->#  \"\"x", "a-#> x", "authorization-authorization -> #x",
            "x#authorization=>  x", "a_b.c#=  \"\"x", "Proxy-Authorization-Proxy#Authorization->\uFEFF x")
        for (t in templates) for (u in 0..0xFFFF) {
            check(t.replace("#", u.toChar().toString()), listOf(false))
            units++
        }
        // QA's EA-36h families (`gen_f1_36h.py`, `gen_f1focus.py`, the heads probe) and the chained heads, short runs.
        val names = listOf("Proxy-Authorization", "authorization", "PASSWORD", "password", "x-api-key", "api_key", "token", "secret", "client_secret",
            "proxy-authorization-token", "Proxy-Authorization-Proxy-Authorization", "access_token", "set-cookie")
        val arrows = listOf("->", "=>", " ->", "-->", "->>", "= >")
        val runs = listOf(" ", " \uFEFF", "\uFEFF", "\u00ad", " \u00ad", "\u200b ", "\t", "\u3000")
        val tails = listOf("", "\"", "x", "\"v\"", ":redacted", "\"\"x")
        var family = 0
        for (nm in names) for (ar in arrows) for (r in runs) for (t in tails) for (k in listOf(0, 3)) {
            check(nm + ar + r.repeat(k) + t)
            family++
        }
        for (unit in CHAIN_UNITS + "x-") for (k in listOf(1, 2, 3, 6)) for (mark in CHAIN_MARKS + "-\uFEFF>")
            for (run in CHAIN_RUNS + "\u00ad") for (tail in CHAIN_TAILS + "x") {
                check(chain(unit, k, mark) + run.repeat(3) + tail)
                family++
            }
        println("EA-20p pair-start differential: $words words (≤ $fromLen tokens), $units unit-position strings, $family family; " +
            "$checks start checks vs PAIR, 0 differences")
    }

    /** D73 d gate: ≤ 10 ms per value (best of 3) on every surface, the property key included. */
    @Test
    fun d73dShapesAreLinear() {
        var worst = 0.0
        var worstAt = ""
        val slow = ArrayList<String>()
        val inputs = d73dInputs()
        fun all(s: String) = surfaces(s) + ("propKey" to { EaNormalize.cleanProps(mapOf(s to "v"), setOf(s), core::scrubTextAfterShared, core::isSensitiveKey) })
        // One untimed pass first: the last families reach paths nothing earlier compiled, and an interpreted first pass
        // over 1,024 units measured 10–11 ms where the compiled one takes under 1 ms. The bound itself is unchanged.
        for (s in inputs) for ((_, f) in all(s)) f()
        for (s in inputs) {
            for ((surface, f) in all(s)) {
                val t = ms(f)
                val at = "$surface ${dev.bugcapsule.android.core.Json.stringify(s.take(24))}…(${s.length})"
                if (t > worst) {
                    worst = t
                    worstAt = at
                }
                if (t > 10.0) slow += "$at ${"%.1f".format(t)} ms"
            }
        }
        println("D73 d gate: ${inputs.size} values × ${surfaces("").size + 1} surfaces, worst ${"%.2f".format(worst)} ms at $worstAt, ${slow.size} over 10 ms")
        assertTrue(slow.take(30).joinToString("\n"), slow.isEmpty())
    }

    /** D73 d: the linear email pattern accepts exactly what the old one did, searched and matched whole. */
    @Test
    fun d73dIdEmailMatchesItsOldPattern() {
        val (now, old) = EaPrivacy.idEmailForTest
        val rnd = java.util.Random(73)
        val alphabet = "ab.@ \n\r\u0085\u2028\u00a0\uFEFF-x"
        val inputs = ArrayList<String>(corpus())
        repeat(60_000) { inputs += String(CharArray(1 + rnd.nextInt(12)) { alphabet[rnd.nextInt(alphabet.length)] }) }
        for (n in listOf(1, 2, 3, 50, 1020)) for (t in listOf("", "@", "x", ".", "\n", "\u0085", ".x", "x\n", " ", "\r\n"))
            for (h in listOf("a@b", "a@", "a@.", "@b", "a@b.c", "a@b\u0085")) inputs += h + ".".repeat(n) + t
        var diffs = 0
        for (s in inputs) if (now.containsMatchIn(s) != old.containsMatchIn(s) || now.matches(s) != old.matches(s)) {
            diffs++
            if (diffs < 5) println("ID_EMAIL diff ${dev.bugcapsule.android.core.Json.stringify(s)}")
        }
        println("D73 d email differential: ${inputs.size} inputs × 2 modes, $diffs differences")
        assertEquals(0, diffs)
    }

    /** D73 d: the no-mark cache in redactSecretPairs changes no output or count, in every mode. */
    @Test
    fun d73dSecretPairsNoMarkCacheIsExact() {
        val rnd = java.util.Random(731)
        val alphabet = "pw\u00ad\uFEFF\u200b :=->\"'x&[0]#\\%3D;"
        val inputs = ArrayList<String>(corpus())
        inputs += d73dInputs()
        repeat(30_000) { inputs += String(CharArray(1 + rnd.nextInt(24)) { alphabet[rnd.nextInt(alphabet.length)] }) }
        var diffs = 0
        var checks = 0
        try {
            for (s in inputs) for (mode in listOf("text", "element", "segment")) {
                EaPrivacy.secretPairsNoMarkCacheForTest = true
                val c1 = EaPrivacy.Count()
                val a = EaPrivacy.redactSecretPairs(s, "[REDACTED]", c1, mode)
                EaPrivacy.secretPairsNoMarkCacheForTest = false
                val c2 = EaPrivacy.Count()
                val b = EaPrivacy.redactSecretPairs(s, "[REDACTED]", c2, mode)
                checks++
                if (a != b || c1.n != c2.n) {
                    diffs++
                    if (diffs < 5) println("SECRET_PAIRS diff $mode ${dev.bugcapsule.android.core.Json.stringify(s.take(80))}")
                }
            }
        } finally {
            EaPrivacy.secretPairsNoMarkCacheForTest = true
        }
        println("D73 d secret-pairs differential: ${inputs.size} inputs × 3 modes, $checks checks, $diffs differences")
        assertEquals(0, diffs)
        // In keys a semantic prefix before a single `:` is not a pair; any longer separator run still is (pinned).
        for ((input, mode, out) in listOf(
            Triple("key:v4lue", "element", "key:v4lue"), Triple("key:v4lue", "segment", "key:v4lue"), Triple("key:v4lue", "text", "key::redacted"),
            Triple("key: v4lue", "element", "key::redacted"), Triple("key::v4lue", "segment", "key:::redacted"),
            Triple("key:=v4lue", "element", "key:=:redacted"), Triple("key:\u200bv4lue", "segment", "key::redacted"),
            Triple("token:v4lue", "element", "token::redacted"),
        )) assertEquals("$input $mode", out, EaPrivacy.redactSecretPairs(input, ":redacted", null, mode))
    }
}
