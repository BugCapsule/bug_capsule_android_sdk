package dev.bugcapsule.android.experience

import dev.bugcapsule.android.core.J
import dev.bugcapsule.android.core.Json
import dev.bugcapsule.android.core.Redactor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * EA-20c: the shared privacy and screen-key vectors (decisions D44, D45,
 * D46, D47; backend `test/fixtures/experience/privacy-vectors.json`, copied
 * to `src/test/resources/experience/`), QA EA-17 N-4 and N-6.
 */
class ExperiencePrivacyVectorsTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val text: String by lazy {
        ExperiencePrivacyVectorsTest::class.java.getResourceAsStream("/experience/privacy-vectors.json")!!.readBytes().toString(Charsets.UTF_8)
    }
    private val doc: Map<String, Any?> by lazy { J.obj(Json.parse(text))!! }
    private fun list(name: String): List<Map<String, Any?>> = J.list(doc[name])!!.map { J.obj(it)!! }
    private fun q(s: String?) = Json.stringify(s)

    /** Fails with every mismatch at once, so a drift shows the whole picture. */
    private fun check(what: String, cases: List<Pair<String, Boolean>>) {
        val bad = cases.filter { !it.second }.map { it.first }
        assertTrue("$what: ${bad.size} mismatches:\n${bad.joinToString("\n")}", bad.isEmpty())
    }

    @Test
    fun vendoredVectorsMatchTheBackendCopy() {
        val upstream = File("../../bug_capsule_backend/test/fixtures/experience/privacy-vectors.json")
        assumeTrue("backend checkout not next to this repo", upstream.isFile)
        assertEquals("privacy-vectors.json differs from the backend's; copy it again", upstream.readText(), text)
    }

    @Test
    fun vectorFileHasEveryCategory() {
        assertTrue("vector file v9 or later", (doc["version"] as Number).toInt() >= 9)
        for (k in listOf("secretNames", "secretRoutes", "keptNames", "routes", "elementKeys", "propertyValues", "deviceModels", "idempotence", "labels", "redactionCounts", "numericPropertyValues")) {
            assertTrue("$k is empty", list(k).isNotEmpty())
        }
    }

    @Test
    fun secretNamesAndRoutesAreRedactedOnTheDevice() {
        val cases = (list("secretNames") + list("secretRoutes")).flatMap { v ->
            val input = v["input"] as String
            val want = v["expected"] as String
            listOf(
                "port ${q(input)} -> ${q(EaPrivacy.normalizeScreenKey(input))} want ${q(want)}" to (EaPrivacy.normalizeScreenKey(input) == want),
                "screenKey ${q(input)} -> ${q(EaNormalize.screenKey(input))} want ${q(want)}" to (EaNormalize.screenKey(input) == want),
            )
        }
        check("secrets", cases)
        val segs = list("secretNames").filter { it["isSecretSegment"] != null }.map { v ->
            val input = v["input"] as String
            "isSecretSegment ${q(input)}" to (EaPrivacy.isSecretSegment(EaPrivacy.percentDecode(input)) == v["isSecretSegment"])
        }
        check("isSecretSegment", segs)
    }

    @Test
    fun legitimateNamesAreKeptD45() {
        val cases = list("keptNames").flatMap { v ->
            val input = v["input"] as String
            val want = v["expected"] as String
            listOf(
                "port ${q(input)} -> ${q(EaPrivacy.normalizeScreenKey(input))}" to (EaPrivacy.normalizeScreenKey(input) == want),
                "screenKey ${q(input)} -> ${q(EaNormalize.screenKey(input))}" to (EaNormalize.screenKey(input) == want),
            )
        }
        check("kept names", cases)
    }

    @Test
    fun routesFollowTheCanonicalNormalizationD46() {
        val cases = list("routes").flatMap { v ->
            val input = v["input"] as String
            val mode = v["routeMode"] as String?
            val want = v["expected"] as String
            val out = EaPrivacy.normalizeScreenKey(input, mode)
            val sdk = EaNormalize.screenKey(input)
            val res = mutableListOf("port ${q(input)} mode=$mode -> ${q(out)} want ${q(want)}" to (out == want))
            // What the SDK sends (routeMode native) is a fixed point of the backend.
            if (sdk != null) res.add("fixed point ${q(input)} -> ${q(sdk)}" to (EaPrivacy.normalizeScreenKey(sdk, EaPrivacy.ROUTE_MODE_NATIVE) == sdk))
            // Without a hash route, native gives the backend's answer directly.
            val hashInferred = mode == "hash" || (mode == null && Regex("#!?/").containsMatchIn(input))
            if (!hashInferred && input.isNotBlank()) res.add("screenKey ${q(input)} -> ${q(sdk)} want ${q(want)}" to (sdk == want))
            res
        }
        check("routes", cases)
        assertNull("a blank name is ignored on the device", EaNormalize.screenKey(""))
    }

    @Test
    fun everyKeyTheSdkSendsIsABackendFixedPoint() {
        val inputs = (list("secretNames") + list("secretRoutes") + list("keptNames") + list("routes")).map { it["input"] as String }
        val cases = inputs.mapNotNull { input ->
            val k = EaNormalize.screenKey(input) ?: return@mapNotNull null
            "${q(input)} -> ${q(k)} -> ${q(EaPrivacy.normalizeScreenKey(k, "native"))}" to (EaPrivacy.normalizeScreenKey(k, "native") == k && !k.contains('\n'))
        }
        check("fixed point", cases)
    }

    @Test
    fun elementKeysMatchTheBackend() {
        val cases = list("elementKeys").map { v ->
            val input = v["input"] as String
            val out = EaNormalize.elementKey(input)
            "${q(input)} -> ${q(out)} want ${q(v["expected"] as String)}" to (out == v["expected"])
        }
        check("element keys", cases)
    }

    @Test
    fun propertyValuesAreScrubbedN4() {
        val core = Redactor()
        val cases = list("propertyValues").flatMap { v ->
            val input = v["input"] as String
            val want = v["expected"] as String
            val out = EaPrivacy.scrubText(input)
            val (props, _) = EaNormalize.cleanProps(mapOf("plan" to input), setOf("plan"), core::scrubTextAfterShared, core::isSensitiveKey)
            listOf(
                "scrub ${q(input)} -> ${q(out)} want ${q(want)}" to (out == want),
                "sensitive ${q(input)}" to (EaPrivacy.looksSensitive(input) == v["sensitive"]),
                "cleanProps ${q(input)} -> ${q(props["plan"] as String)}" to (props["plan"] == want),
            )
        }
        check("property values", cases)
    }

    /** D49 d: integers that are card numbers are redacted; other numbers stay numbers (v2 vectors). */
    @Test
    fun numericPropertyValuesAreCheckedD49() {
        val vectors = J.list(doc["numericPropertyValues"]).orEmpty().map { J.obj(it)!! }
        assumeTrue("vector file has no numericPropertyValues (v1)", vectors.isNotEmpty())
        val core = Redactor()
        fun same(a: Any?, b: Any?) = if (a is Number && b is Number) a.toDouble() == b.toDouble() && (a is Double) == (b is Double) else a == b
        val cases = vectors.flatMap { v ->
            val input = v["input"] as Number
            val want = v["expected"]
            val out = EaPrivacy.scrubNumber(input)
            val (props, _) = EaNormalize.cleanProps(mapOf("amount" to input), setOf("amount"), core::scrubTextAfterShared, core::isSensitiveKey)
            listOf(
                "scrubNumber $input (${input.javaClass.simpleName}) -> $out want $want" to same(out, want),
                "cleanProps $input -> ${props["amount"]} want $want" to same(props["amount"], want),
            )
        }
        check("numeric values", cases)
    }

    /** D51 (v4): how many redactions each surface counts; an already-redacted value counts 0. */
    @Test
    fun redactionCountsMatchTheBackendD51() {
        val vectors = J.list(doc["redactionCounts"]).orEmpty().map { J.obj(it)!! }
        assumeTrue("vector file has no redactionCounts (before v4)", vectors.isNotEmpty())
        val cases = vectors.map { v ->
            val input = v["input"] as String
            val want = (v["redactions"] as Number).toInt()
            val got = when (v["surface"]) {
                "elementKey" -> EaPrivacy.Count().also { EaPrivacy.normalizeElementKey(input, it) }.n
                "screenKey" -> EaPrivacy.Count().also { EaPrivacy.normalizeScreenKey(input, v["routeMode"] as String?, it) }.n
                "propertyValue" -> EaPrivacy.scrubTextCounted(input).second
                else -> -1
            }
            "${v["surface"]} ${q(input)} counted $got want $want" to (got == want)
        }
        check("redaction counts", cases)
    }

    private fun normalize(surface: Any?, input: String, mode: String?): Pair<String, Int> {
        val c = EaPrivacy.Count()
        val out = when (surface) {
            "screenKey" -> EaPrivacy.normalizeScreenKey(input, mode, c)
            "elementKey" -> EaPrivacy.normalizeElementKey(input, c)
            "propertyValue" -> EaPrivacy.scrubTextCounted(input).also { c.n = it.second }.first
            else -> error("surface $surface")
        }
        return out to c.n
    }

    /** D56 d (v6): labels as the backend stores them, pure and through the production label path. */
    @Test
    fun labelsMatchTheBackendD56() {
        val core = Redactor()
        val cases = list("labels").flatMap { v ->
            val input = v["input"] as String
            val want = v["expected"] as String?
            val pure = EaPrivacy.safeLabel(input)
            val count = if (EaPrivacy.looksSensitive(input)) 1 else 0
            val sent = EaNormalize.label(input, core::scrubTextAfterShared)
            listOf(
                "safeLabel ${q(input)} -> ${q(pure)} want ${q(want)}" to (pure == want),
                "count ${q(input)} $count want ${v["redactions"]}" to (count == (v["redactions"] as Number).toInt()),
                "sent ${q(input)} -> ${q(sent)} want ${q(want)}" to (sent == want),
                "stored ${q(sent)}" to (sent == null || EaPrivacy.safeLabel(sent) == sent),
            )
        }
        check("labels", cases)
    }

    /** X-P3-5 a/b: idempotence and property rows through the device step stay canonical, stable and merged. */
    @Test
    fun propRowsThroughTheDeviceStepStayCanonical() {
        val core = Redactor()
        val rows = list("idempotence").filter { it["surface"] == "propertyValue" } + list("propertyValues")
        val cases = rows.flatMap { v ->
            val input = v["input"] as String
            val want = v["expected"] as String?
            val (p, dropped) = EaNormalize.cleanProps(mapOf("plan" to input), setOf("plan"), core::scrubTextAfterShared, core::isSensitiveKey)
            val sent = p["plan"] as String?
            val server = sent?.let { EaPrivacy.scrubTextCounted(it) }
            val (p2, _) = EaNormalize.cleanProps(mapOf("plan" to sent), setOf("plan"), core::scrubTextAfterShared, core::isSensitiveKey)
            listOf(
                "cleanProps ${q(input)} -> ${q(sent)} want ${q(want)}" to (dropped.isEmpty() && sent == want),
                "server ${q(sent)} -> ${q(server?.first)} +${server?.second}" to (server != null && server.first == sent && server.second == 0),
                "second pass ${q(sent)} -> ${q(p2["plan"] as String?)}" to (p2["plan"] == sent),
                "merged ${q(sent)}" to (sent?.contains("[REDACTED][REDACTED]") != true),
            )
        }
        check("device step", cases)
    }

    /** A-P3-6, X-P3-5: app extraKeys take a scheme and its token; values that already hold markers are kept. */
    @Test
    fun deviceStepAppRulesSchemesAndMarkers() {
        val app = Redactor(extraKeys = listOf("favcolor"), patterns = listOf(java.util.regex.Pattern.compile("balance")))
        assertEquals("favcolor=[REDACTED]", app.scrubTextAfterShared("favcolor=Token abcdefghij"))
        assertEquals("favcolor: [REDACTED]", app.scrubTextAfterShared("favcolor: Bearer abcdefghij"))
        assertEquals("Token [REDACTED]", app.scrubTextAfterShared("Token balance"))
        val core = Redactor()
        assertEquals("Token balance", core.scrubTextAfterShared("Token balance"))
        assertEquals("password==[REDACTED]", core.scrubTextAfterShared("password==[REDACTED]"))
        val chained = "user[password]=[REDACTED]/password==[REDACTED]/checkout"
        assertEquals(chained, core.scrubTextAfterShared(chained))
        assertEquals("API_KEY :[REDACTED]'", core.scrubTextAfterShared("API_KEY :[REDACTED][REDACTED]'"))
        for (x in listOf("API_KEY :'x'", "API_KEY :'hunter2x' b", "secret=a[REDACTED]b c")) {
            val once = core.scrubTextAfterShared(x)
            assertEquals(x, once, core.scrubTextAfterShared(once))
            assertFalse(x, once.contains("[REDACTED][REDACTED]"))
        }
        // Public capsule scrubbing is unchanged (stricter): its scheme rule still runs.
        assertEquals("Token [REDACTED]", core.scrubText("Token balance"))
        assertEquals("favcolor=[REDACTED] [REDACTED]", app.scrubText("favcolor=Token abcdefghij"))
    }

    /** D58 a-h (v7) spec forms; expectations are the backend's output (`bug_capsule_backend` privacy.ts, 2026-12-22). */
    @Test
    fun d58FormsMatchTheBackend() {
        val rows = listOf(
            "element" to ("id/pay 4111&nbsp;1111&nbsp;1111&nbsp;1111" to "id/pay :redacted"),
            "element" to ("id/a\\u0020b" to "id/a\\u0020b"),
            "element" to ("id/v1&#32;2" to "id/v1&#32;2"),
            "element" to ("testid:password:/x" to "testid:password:/:redacted"),
            "element" to ("id/password:/x/y" to "id/password:/:redacted/y"),
            "element" to ("id/password:/" to "id/password:/"),
            "element" to ("key:/checkout" to "key:/checkout"),
            "element" to ("id/password%25253D\"x\"ok" to "id/password=:redacted"),
            "element" to ("id/pin1234=5678" to "id/:redacted=:redacted"),
            "element" to ("key1:abc123" to "key1::redacted"),
            "element" to ("otp-482913:deadbeef" to ":redacted::redacted"),
            "element" to ("id/password&#61;qaGap30leak" to "id/password&#61;:redacted"),
            "element" to ("id/password\\u003dqaGap30leak" to "id/password\\u003d:redacted"),
            "screen" to ("/fz/password:/x/next" to "/fz/password:/:redacted/next"),
            "screen" to ("Password: /Reset" to "Password:/:redacted"),
            "text" to ("card \u0664\u0661\u0661\u0661\\u0020\u0661\u0661\u0661\u0661\\u0020\u0661\u0661\u0661\u0661\\u0020\u0661\u0661\u0661\u0661" to "card [REDACTED]"),
            "text" to ("see&nbsp;you" to "see&nbsp;you"),
            "text" to ("note password%25253D\"a b\" ok" to "note password=\"[REDACTED]\" ok"),
            "text" to ("100%252525 done" to "100%252525 done"),
            "text" to ("password=\u200f\"x\"" to "password=\u200f\"[REDACTED]\""),
            "text" to ("pin1234=5678" to "pin[REDACTED]=[REDACTED]"),
            "text" to ("otp_1=9" to "otp_1=[REDACTED]"),
            "text" to ("v2=3" to "v2=3"),
            "text" to ("page2=5" to "page2=5"),
            "text" to ("id1=7" to "id1=7"),
            "text" to ("password2: x" to "[REDACTED] [REDACTED]"),
            "text" to ("token-\uff13=abc" to "[REDACTED]"),
            "text" to ("user.pin-1=4821" to "[REDACTED]"),
            "text" to ("pin2026=abc" to "pin[REDACTED]=[REDACTED]"),
            "text" to ("session=\u200f\"bluebirdqx\"" to "session=\u200f\"[REDACTED]\""),
        )
        val cases = rows.map { (surface, io) ->
            val (input, want) = io
            val got = when (surface) {
                "element" -> EaPrivacy.normalizeElementKey(input)
                "screen" -> EaPrivacy.normalizeScreenKey(input, "native")
                else -> EaPrivacy.scrubText(input)
            }
            "$surface ${q(input)} -> ${q(got)} want ${q(want)}" to (got == want)
        }
        check("d58 forms", cases)
    }

    /**
     * QA EA-29 `rlm-repro29`: the 72 minimal cases (6 marks x 4 values x 3 shapes), as a prop and as a label, on the
     * production path. The value never leaves the device, and the prop equals the shared (backend) output.
     */
    @Test
    fun rlmRepro29GridNeverLeaks() {
        val core = Redactor()
        val marks = listOf("\u200f", "\u200e", "\u200b", "\u2060", "\u061c", "")
        val values = listOf("bluebirdq", "hunter2x", "ab12", "CorrectHorseBatteryStaple")
        val cases = ArrayList<Pair<String, Boolean>>()
        var n = 0
        for (m in marks) for (v in values) for (x in listOf("password=$m\"$v\"", "pwd:$m'$v'", "note token=$m\"$v\" end")) {
            n++
            val (p, _) = EaNormalize.cleanProps(mapOf("plan" to x), setOf("plan"), core::scrubTextAfterShared, core::isSensitiveKey)
            val prop = p["plan"] as String
            val label = EaNormalize.label("Pay $x", core::scrubTextAfterShared)
            cases += "prop ${q(x)} -> ${q(prop)}" to (!prop.contains(v) && prop == EaPrivacy.scrubText(x))
            cases += "label ${q(x)} -> ${q(label)}" to (label == null || !label.contains(v))
        }
        assertEquals(72, n)
        check("rlm-repro29", cases)
    }

    /**
     * D58 f (spec item 10): on the device-step output and on the stored output, no `[REDACTED]` or `:redacted` is
     * followed (through a backslash, spaces or Cf characters) by a quote and then a value the input held, over the v7
     * propertyValues, labels, elementKeys and routes, plus app-only pairs (extraKeys) in the X-P2-3 shape.
     */
    @Test
    fun markerIsNeverFollowedByTheValueItHid() {
        val core = Redactor()
        val app = Redactor(extraKeys = listOf("favcolor", "member_ref"))
        val quoted = Regex("\"([^\"]{2,})\"|'([^']{2,})'")
        fun hidden(input: String) = quoted.findAll(input).map { it.groupValues[1].ifEmpty { it.groupValues[2] } }.filter { !it.contains("REDACTED") && it != ":redacted" }.toList()
        // v8 checker (spec item 7): a marker not itself inside quotes, then an optional backslash, spaces or Cf, a quote
        // and text taken from a secret value. Exempt (D60 note): a quoted secret *name* that keys the next pair (a
        // separator follows its closing quote), e.g. `Bearer [REDACTED] "Authorization": "[REDACTED]"`.
        val after = Regex("(?<![\"']\\\\?)(?:\\[REDACTED\\]|:redacted)\\\\?(?:\\s|\\p{Cf})*([\"'])([^\"'\\s]+)")
        val keyAfter = Regex("^(?:\\s|\\p{Cf})*(?:=>|->|[:=\uFF1A\uFF1D])")
        fun follows(out: String?, values: List<String>): Boolean = out != null && after.findAll(out).any { m ->
            val tok = m.groupValues[2]
            val fromSecret = tok.any { it.isLetterOrDigit() } && values.any { it.contains(tok) }
            val rest = out.substring(m.range.last + 1)
            val keysNextPair = rest.startsWith(m.groupValues[1]) && keyAfter.containsMatchIn(rest.substring(1)) && EaPrivacy.isSecretName(tok)
            fromSecret && !keysNextPair
        }
        val extra = listOf("favcolor=\u200f\"blue sky\" ok", "favcolor=\u200f\"bluebirdqx\"", "member_ref:\u200e'qzsccnxrnw'", "session=\u200f\"bluebirdqx\"", "Pay session=\u200f\"bluebirdqx\"", "key=\u200f\"x9\"")
        val cases = ArrayList<Pair<String, Boolean>>()
        val props = list("propertyValues").map { it["input"] as String } + extra
        for (x in props) for (r in listOf(core, app)) {
            val v = hidden(x)
            val (p, _) = EaNormalize.cleanProps(mapOf("plan" to x), setOf("plan"), r::scrubTextAfterShared, r::isSensitiveKey)
            val sent = p["plan"] as String?
            val stored = sent?.let { EaPrivacy.scrubText(it) }
            cases += "prop ${q(x)} sent ${q(sent)} stored ${q(stored)}" to !(follows(sent, v) || follows(stored, v))
        }
        for (x in list("labels").map { it["input"] as String } + extra) for (r in listOf(core, app)) {
            val v = hidden(x)
            val sent = EaNormalize.label(x, r::scrubTextAfterShared)
            val stored = sent?.let { EaPrivacy.safeLabel(it) }
            cases += "label ${q(x)} sent ${q(sent)}" to !(follows(sent, v) || follows(stored, v))
        }
        for (x in list("elementKeys").map { it["input"] as String }) {
            val sent = EaNormalize.elementKey(x)
            cases += "element ${q(x)} sent ${q(sent)}" to !(follows(sent, hidden(x)) || follows(sent?.let { EaPrivacy.normalizeElementKey(it) }, hidden(x)))
        }
        for (x in list("routes").map { it["input"] as String }) {
            val sent = EaNormalize.screenKey(x)
            cases += "route ${q(x)} sent ${q(sent)}" to !(follows(sent, hidden(x)) || follows(sent?.let { EaPrivacy.normalizeScreenKey(it, "native") }, hidden(x)))
        }
        assertTrue(cases.size > 1000)
        check("item 10", cases)
    }

    /** D53 c (v5): normalize(normalize(x)) == normalize(x) with 0 new redactions, on every surface. */
    @Test
    fun idempotenceRowsAreFixedPointsD53() {
        val vectors = J.list(doc["idempotence"]).orEmpty().map { J.obj(it)!! }
        assumeTrue("vector file has no idempotence list (before v5)", vectors.isNotEmpty())
        val cases = vectors.flatMap { v ->
            val input = v["input"] as String
            val mode = v["routeMode"] as String?
            val want = v["expected"] as String
            val (out, n) = normalize(v["surface"], input, mode)
            val (again, n2) = normalize(v["surface"], want, mode)
            listOf(
                "${v["surface"]} ${q(input)} -> ${q(out)} want ${q(want)}" to (out == want),
                "${v["surface"]} ${q(input)} counted $n want ${v["redactions"]}" to (v["redactions"] == null || n == (v["redactions"] as Number).toInt()),
                "${v["surface"]} again ${q(want)} -> ${q(again)} +$n2" to (again == want && n2 == 0),
                "${v["surface"]} no partial marker ${q(out)}" to !Regex(":redact(?!ed)|\\[REDAC(?!TED\\])").containsMatchIn(out),
            )
        }
        check("idempotence", cases)
    }

    /** D53 c on the SDK path itself: what EaNormalize sends is stable under a second pass. */
    @Test
    fun sdkOutputIsStableOnEveryVectorInput() {
        val core = Redactor()
        val inputs = listOf("secretNames", "secretRoutes", "keptNames", "routes", "elementKeys", "propertyValues", "idempotence")
            .flatMap { list(it) }.map { it["input"] }.filterIsInstance<String>().distinct()
        val cases = inputs.flatMap { x ->
            val k = EaNormalize.screenKey(x)
            val e = EaNormalize.elementKey(x)
            val (p, _) = EaNormalize.cleanProps(mapOf("plan" to x), setOf("plan"), core::scrubTextAfterShared, core::isSensitiveKey)
            val v = p["plan"] as String
            val (p2, _) = EaNormalize.cleanProps(mapOf("plan" to v), setOf("plan"), core::scrubTextAfterShared, core::isSensitiveKey)
            listOfNotNull(
                k?.let { "screen ${q(x)} -> ${q(it)}" to (EaNormalize.screenKey(it) == it) },
                e?.let { "element ${q(x)} -> ${q(it)}" to (EaNormalize.elementKey(it) == it) },
                "prop ${q(x)} -> ${q(v)} -> ${q(p2["plan"] as String)}" to (p2["plan"] == v),
            )
        }
        check("sdk fixed point", cases)
    }

    @Test
    fun d53PairSpellingsAuthSchemesAndLabelMarkers() {
        for (k in listOf("id/password=\"qaGap7leak\"", "id/user[password]=qaGap7leak", "input[user%5Bpassword%5D=qaGap7leak]", "id/password＝qaGap7leak", "id/password==qaGap7leak", "testid:password:qaGap7leak")) {
            val out = EaNormalize.elementKey(k)!!
            assertFalse("$k -> $out", out.contains("qaGap7leak"))
        }
        assertEquals("testid:checkout", EaNormalize.elementKey("testid:checkout"))
        assertEquals("Token balance", EaPrivacy.scrubText("Token balance"))
        assertEquals("Bearer [REDACTED]", EaPrivacy.scrubText("Bearer abc123def456"))
        assertEquals("Proxy-Authorization=[REDACTED]", EaPrivacy.scrubText("Proxy-Authorization=Basic abcdefgh"))
        // Device rules after the shared ones: crash-report scrubbing is unchanged, app rules still apply to Experience text.
        val dev = Redactor(extraKeys = listOf("member_ref"), patterns = listOf(java.util.regex.Pattern.compile("ZX-[0-9]{4}")))
        assertEquals("Token [REDACTED]", dev.scrubText("Token balance"))
        assertEquals("Token balance", dev.scrubTextAfterShared("Token balance"))
        assertEquals("password==[REDACTED]", dev.scrubTextAfterShared("password==[REDACTED]"))
        assertEquals("ref [REDACTED] member_ref=[REDACTED] key=[REDACTED]", dev.scrubTextAfterShared("ref ZX-1234 member_ref=abc key=abcdef"))
        // The label path keeps a literal marker (QA EA-26: Android used to turn it into [REDACTED]).
        val r = EngineRig(tmp.newFolder(), ExperienceOptions.builder().captureElementText(true).build())
        r.host.remote(BackendConfig.enabled { it["capture"] = linkedMapOf("elementText" to true) })
        r.start()
        r.screen("checkout")
        r.tap(label = "PASSWORD=:redacted")
        r.flush()
        assertEquals("PASSWORD=:redacted", J.obj(r.transport.events().first { it["type"] == "ui.tap" }["element"])!!["label"])
    }

    @Test
    fun secretPairsAreRedactedOnEverySurfaceD51() {
        assertEquals("id/password=:redacted", EaNormalize.elementKey("id/password=hunter2x"))
        assertEquals("id/password", EaNormalize.elementKey("id/password"))
        assertEquals("password=[REDACTED]", EaPrivacy.scrubText("password=hunter2x"))
        assertFalse("a marker is not a new secret", EaNormalize.looksSensitive("token=[REDACTED]"))
        assertFalse(EaNormalize.looksSensitive("mode=dark"))
        assertEquals("/reset/password=:redacted", EaNormalize.screenKey("/reset/password=hunter2x"))
    }

    @Test
    fun keysAreCutAt200Utf16UnitsWithoutSplittingSurrogates() {
        val emoji = "\uD83D\uDE00"
        val k = EaNormalize.screenKey("a" + emoji.repeat(199))!!
        assertEquals(199, k.length)
        assertFalse(Character.isHighSurrogate(k.last()))
        assertEquals("cut exposes trailing spaces", "x".repeat(199), EaNormalize.screenKey("x".repeat(199) + " " + "y".repeat(10)))
        assertEquals("element keys too", "k".repeat(199), EaNormalize.elementKey("k".repeat(199) + " " + "z".repeat(10)))
        val slash = EaNormalize.screenKey("/" + "a".repeat(198) + "/bbbbbb")!!
        assertEquals("/" + "a".repeat(198), slash)
        assertEquals("button:1a2b3c4d", EaNormalize.elementKey("button:1a2b3c4d"))
        assertEquals("a[link]:0f3e9b21", EaNormalize.elementKey("a[link]:0f3e9b21"))
    }

    /** Device models are negatives for the SDK: the free-text rule is unchanged, Android models are not flagged. */
    @Test
    fun deviceModelsAgreeWithTheFreeTextRule() {
        val cases = list("deviceModels").map { v ->
            val input = v["input"] as String
            "${q(input)} sensitiveAsFreeText=${EaPrivacy.looksSensitive(input)}" to (EaPrivacy.looksSensitive(input) == v["sensitiveAsFreeText"])
        }
        check("device models", cases)
    }

    // ---------------------------------------------------------- D44 everywhere

    private val cardSpellings = listOf(
        "4111 1111 1111 1111", "4111-1111-1111-1111", "4111111111111111", "4111.1111.1111.1111", "4111+1111+1111+1111",
        "4111–1111–1111–1111", "4111—1111—1111—1111", "4111  1111  1111  1111", "4111\t1111\t1111\t1111",
        "4111\u00a01111\u00a01111\u00a01111", "4111\u20091111\u20091111\u20091111", "4111\u3000" + "1111\u3000" + "1111\u3000" + "1111",
        "4111%C2%A01111%C2%A01111%C2%A01111", "4111%201111%201111%201111", "4111 - 1111 - 1111 - 1111",
    )

    private fun noDigitsOfTheCard(s: String?) = s == null || !s.replace(Regex("[^0-9]"), "").contains("41111111")

    @Test
    fun cardsWithAnySeparatorAreCaughtInEveryFieldD44() {
        val cases = cardSpellings.flatMap { c ->
            listOf(
                "route ${q(c)} -> ${EaNormalize.screenKey("pay/$c")}" to (EaNormalize.screenKey("pay/$c") == "pay/:redacted"),
                "name ${q(c)}" to (EaNormalize.screenKey("Card $c") == ":redacted"),
                "element ${q(c)} -> ${EaNormalize.elementKey("key:pay $c")}" to noDigitsOfTheCard(EaNormalize.elementKey("key:pay $c")),
                "event name ${q(c)}" to EaNormalize.looksSensitive("pay $c"),
                "value ${q(c)} -> ${EaPrivacy.scrubText("card $c")}" to noDigitsOfTheCard(EaPrivacy.scrubText("card $c")),
            )
        }
        check("cards", cases)
        // Negatives: not Luhn, or too short.
        assertFalse(EaNormalize.looksSensitive("1234 5678 9012 3456"))
        assertEquals("order 12 of 40", EaPrivacy.scrubText("order 12 of 40"))
    }

    @Test
    fun secretsNeverLeaveInPropsNamesLabelsOrKeysAndBatchesSayNative() {
        val r = EngineRig(tmp.newFolder(), ExperienceOptions.builder().captureElementText(true).build())
        r.host.remote(BackendConfig.enabled { it["capture"] = linkedMapOf("elementText" to true) })
        r.start()
        r.engine.setScreenName("Step 2: Payment", r.m(), r.w())
        r.engine.setScreenName("Card 4111\u00a01111\u00a01111\u00a01111", r.m(), r.w())
        r.engine.setScreenName("Order #A12 Summary", r.m(), r.w())
        r.engine.track("checkout_step", linkedMapOf("plan" to "pw ${Canaries.PASSWORD}", "step" to "4111.1111.1111.1111"), r.m(), r.w())
        r.engine.track("pay 4111.1111.1111.1111", null, r.m(), r.w()) // refused: the backend would reject the batch
        r.engine.outcome("pay-4111-1111-1111-1111", OutcomeStatus.SUCCESS, null, r.m(), r.w())
        r.engine.outcome("checkout", OutcomeStatus.FAILURE, mapOf("plan" to "otp 482913"), r.m(), r.w())
        r.tap(key = "key:pay.4111.1111.1111.1111", label = "Pay ${Canaries.PASSWORD}")
        r.flush()
        assertTrue(r.transport.batches.isNotEmpty())
        for (b in r.transport.batches) {
            Canaries.assertAbsent("batch", b)
            for (c in cardSpellings + "Pa55word") check(!b.contains(c)) { "leak of ${q(c)}" }
        }
        for (d in r.transport.docs()) assertEquals("native", d["routeMode"])
        val ev = r.transport.events()
        val views = ev.filter { it["type"] == "screen.view" }.map { it["screenKey"] }
        assertEquals(listOf("Step 2: Payment", ":redacted", "Order #A12 Summary"), views)
        val custom = ev.filter { it["type"] == "custom" }.map { J.obj(it["props"])!! }
        assertEquals(listOf("checkout_step"), custom.map { it["name"] })
        assertEquals("pw [REDACTED]", custom[0]["plan"])
        assertEquals("[REDACTED]", custom[0]["step"])
        val outcomes = ev.filter { it["type"] == "outcome" }.map { J.obj(it["props"])!! }
        assertEquals(listOf("checkout"), outcomes.map { it["name"] })
        assertEquals("otp [REDACTED]", outcomes[0]["plan"])
        val tap = J.obj(ev.first { it["type"] == "ui.tap" }["element"])!!
        assertEquals("key:pay.:redacted", tap["key"])
        // D56 d (v6): a label that carries a secret is not sent at all.
        assertNull(tap["label"])
        r.transport.batches.forEachIndexed { i, b -> ContractFixtures.write("batch-ea20c-privacy-$i.json", b) }
    }

    @Test
    fun d49DigitsInAnyScriptDoubleEncodingNumbersAndLongTextNeverLeave() {
        val r = EngineRig(tmp.newFolder())
        r.start()
        r.engine.setScreenName("pay/٤١١١ ١١١١ ١١١١ ١١١١", r.m(), r.w())
        r.engine.setScreenName("card/4111%25201111%25201111%25201111", r.m(), r.w())
        r.engine.setScreenName("طلب رقم ١٢٣٤٥", r.m(), r.w())
        val long = "Order notes ".repeat(20) + "ref. card 4111 1111 1111 1111 end"
        r.engine.track(
            "checkout_step",
            linkedMapOf("plan" to long, "step" to "۴۱۱۱-۱۱۱۱-۱۱۱۱-۱۱۱۱", "amount" to 4111111111111111L, "coupon_applied" to "pay 4111%25C2%25A01111%25C2%25A01111%25C2%25A01111"),
            r.m(), r.w(),
        )
        r.engine.track("order_total", linkedMapOf("amount" to 1734567890123L), r.m(), r.w())
        r.flush()
        val ev = r.transport.events()
        assertEquals(listOf("pay/:redacted", "card/:redacted", "طلب رقم ١٢٣٤٥"), ev.filter { it["type"] == "screen.view" }.map { it["screenKey"] })
        val props = ev.filter { it["type"] == "custom" }.map { J.obj(it["props"])!! }
        // D53 c: the cut drops a marker it would split, so the value ends before it (backend: 250 units).
        assertEquals("Order notes ".repeat(20) + "ref. card ", props[0]["plan"])
        assertEquals("[REDACTED]", props[0]["step"])
        assertEquals("[REDACTED]", props[0]["amount"])
        assertEquals("pay [REDACTED]", props[0]["coupon_applied"])
        assertEquals("a timestamp-like integer that fails Luhn stays a number", 1734567890123L, (props[1]["amount"] as Number).toLong())
        for (b in r.transport.batches) {
            check(!EaPrivacy.asciiDigits(b).contains("4111111111111111")) { "card digits leaked" }
            check(!b.contains("4111%25") && !b.contains("٤١١١") && !b.contains("۴۱۱۱")) { "encoded or non-ASCII card leaked" }
        }
        r.transport.batches.forEachIndexed { i, b -> ContractFixtures.write("batch-ea20c-d49-$i.json", b) }
    }

    @Test
    fun labelsNeedElementTextEvenFromCustomResolvers() {
        val r = EngineRig(tmp.newFolder()) // backend default: elementText off
        r.start()
        r.screen("checkout")
        r.tap(label = "Pay now")
        r.flush()
        val tap = J.obj(r.transport.events().first { it["type"] == "ui.tap" }["element"])!!
        assertNull(tap["label"])
    }

    // ---------------------------------------------------------- N-6

    @Test
    fun retryAfterParsesSecondsAndHttpDatesN6() {
        val now = 1_766_100_000_000L
        fun fmt(pattern: String, at: Long) = SimpleDateFormat(pattern, Locale.US).apply { timeZone = TimeZone.getTimeZone("GMT") }.format(Date(at))
        val imf = fmt("EEE, dd MMM yyyy HH:mm:ss 'GMT'", now + 120_000)
        assertEquals(120_000L, EaSendResult.retryAfterMs(imf, now))
        assertEquals(90_000L, EaSendResult.retryAfterMs(fmt("EEEE, dd-MMM-yy HH:mm:ss 'GMT'", now + 90_000), now))
        assertEquals(30_000L, EaSendResult.retryAfterMs(fmt("EEE MMM d HH:mm:ss yyyy", now + 30_000).replace(Regex(" (\\d) "), "  $1 "), now))
        assertEquals("a past date means retry now", 0L, EaSendResult.retryAfterMs(fmt("EEE, dd MMM yyyy HH:mm:ss 'GMT'", now - 600_000), now))
        assertEquals("capped at one day", 86_400_000L, EaSendResult.retryAfterMs(fmt("EEE, dd MMM yyyy HH:mm:ss 'GMT'", now + 30L * 86_400_000), now))
        assertEquals(7_000L, EaSendResult.retryAfterMs(" 7 ", now))
        assertEquals(0L, EaSendResult.retryAfterMs("0", now))
        assertEquals(86_400_000L, EaSendResult.retryAfterMs("999999999999999999999999", now))
        assertNull(EaSendResult.retryAfterMs(null, now))
        assertNull(EaSendResult.retryAfterMs("", now))
        assertNull(EaSendResult.retryAfterMs("-5", now))
        assertNull(EaSendResult.retryAfterMs("1.5", now))
        assertNull(EaSendResult.retryAfterMs("soon", now))
        assertNull(EaSendResult.retryAfterMs("Fri, 19 Dec 2026 10:00:00 GMT trailing", now))
        // classify keeps a parsed 0 (retry now) instead of the 30 s session_unknown default.
        assertEquals(EaSendResult.Retry("session_unknown", 0L), EaSendResult.classify(409, mapOf("reason" to "session_unknown"), 0L))
    }

    @Test
    fun httpDateRetryAfterDelaysTheNextUploadN6() {
        val r = EngineRig(tmp.newFolder())
        val later = SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss 'GMT'", Locale.US).apply { timeZone = TimeZone.getTimeZone("GMT") }
            .format(Date(r.clock.wallMs + 600_000))
        r.transport.defaultBatch = { EaSendResult.Retry("rate_limited", EaSendResult.retryAfterMs(later, r.clock.wallMs)) }
        r.start()
        r.screen("home")
        r.flush()
        val backoff = r.engine.backoffMs(QueueKind.BATCH)
        assertTrue("backoff $backoff follows the HTTP date", backoff in 599_000L..600_000L)
    }

    /**
     * D60 (v8 spec item 7) as a permanent test: the backend's generated chains, with the same fixed seed (0xd60) and
     * generator, so the 3,000 inputs are the backend's. Shared surfaces (prop, label, element, screen) and the Android
     * device-step surfaces (props and labels through the core and an app Redactor): no secret value survives, a
     * marker is never followed by a quote and secret text, and results are fixed points with 0 new counts.
     */
    @Test
    fun d60GeneratedChainsNeverLeak() {
        var seed = 0xd60
        fun rand(): Double {
            seed += 0x6d2b79f5
            var t = (seed xor (seed ushr 15)) * (1 or seed)
            t = (t + (t xor (t ushr 7)) * (61 or t)) xor t
            return ((t xor (t ushr 14)).toLong() and 0xffffffffL) / 4294967296.0
        }
        fun <T> pick(a: List<T>): T = a[(rand() * a.size).toInt()]
        val names = listOf("password", "pwd", "token", "secret", "pin", "otp", "api_key", "session_id", "cvv", "pin1234", "refresh_token", "mode", "page", "Authorization")
        val seps = listOf("=", ":", "==", ": ", "=\u200f", ":=", "=>", "&#61;", "\uff1d")
        val between = listOf("/", "=", ":", ">", ";", "\u200f", "\u2060", "/\u200b", " ", "&", ",", " and ")
        val ws = "\\s\\u00a0\\u1680\\u2000-\\u200a\\u2028\\u2029\\u202f\\u205f\\u3000\\ufeff"
        val after = Regex("(?<![\"']\\\\?)(?:\\[REDACTED\\]|:redacted)\\\\?(?:[$ws]|\\p{Cf})*[\"']([^\"'$ws]+)")
        val core = Redactor()
        val app = Redactor(extraKeys = listOf("favcolor", "member_ref"))
        val failures = mutableListOf<String>()
        var checks = 0
        for (i in 0 until 3000) {
            val secrets = mutableListOf<String>()
            var x = pick(listOf("", "note ", "x/"))
            var glued = false
            val n = 2 + (rand() * 3).toInt()
            for (j in 0 until n) {
                val name = pick(names)
                val v = "Qz${i}k${j}leak"
                if (name != "mode" && name != "page") secrets += v
                val value = pick(listOf(v, "\"$v\"", "'$v two'", "\\\"$v\\\"", "Bearer ${v}9x"))
                val glue = if (j > 0) pick(if (Regex("^\\\\?[\"']").containsMatchIn(value)) between + listOf("", "") else between) else ""
                if (j > 0 && glue.isEmpty()) glued = true
                x += glue + name + pick(seps) + value
            }
            val surfaces = mutableListOf(
                "prop" to EaPrivacy.scrubText(x),
                "label" to EaPrivacy.safeLabel("Pay $x"),
                "element" to EaPrivacy.normalizeElementKey("id/$x"),
                "screen" to EaPrivacy.normalizeScreenKey("/a/$x"),
            )
            for ((rn, r) in listOf("core" to core, "app" to app)) {
                val sent = EaNormalize.cleanProps(mapOf("plan" to x), setOf("plan"), r::scrubTextAfterShared, r::isSensitiveKey).first["plan"] as String?
                surfaces += "device-prop-$rn" to sent
                surfaces += "device-label-$rn" to EaNormalize.label("Pay $x", r::scrubTextAfterShared)
                // The server stores what the device sent unchanged (0 re-scrubs).
                if (sent != null && EaPrivacy.scrubText(sent) != sent) failures += "device-prop-$rn re-scrubbed: ${q(x)} -> ${q(sent)}"
            }
            for ((surface, out) in surfaces) {
                checks++
                // D60 is a text rule: a secret name glued to the previous value is not a pair in element keys or routes.
                if (out == null || (glued && (surface == "element" || surface == "screen"))) continue
                for (v in secrets) if (out.contains(v)) failures += "$surface keeps $v: ${q(x)} -> ${q(out)}"
                for (m in after.findAll(out)) if (secrets.any { m.groupValues[1].contains(it) }) failures += "$surface marker then value: ${q(out)}"
            }
            val once = EaPrivacy.scrubText(x)
            val (twice, count) = EaPrivacy.scrubTextCounted(once)
            if (twice != once || count != 0) failures += "prop not a fixed point ($count): ${q(x)} -> ${q(once)} -> ${q(twice)}"
        }
        assertEquals(3000 * 8, checks)
        assertTrue("D60 fuzz: ${failures.size} failures:\n" + failures.take(20).joinToString("\n"), failures.isEmpty())
    }
}
