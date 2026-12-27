package dev.bugcapsule.android.experience

import dev.bugcapsule.android.core.Json
import java.security.MessageDigest

/**
 * Experience Analytics wire model (contract v1 with run decisions D19–D29:
 * visual media is "recording", never "replay"). Mirrors what the backend's
 * `src/experience/validate.ts` and `recording.ts` accept. Additive: nothing in
 * the capsule or monitoring protocols changes.
 */
internal object Ea {
    const val SCHEMA = 1
    const val PLATFORM = "android"

    // Contract §2.1 limits (backend BATCH_LIMITS / RECORDING_LIMITS).
    const val MAX_EVENTS_PER_BATCH = 500
    const val MAX_EVENT_BYTES = 8 * 1024
    const val MAX_BATCH_RAW_BYTES = 1024 * 1024
    const val MAX_CHUNK_WIRE_BYTES = 1024 * 1024
    const val MAX_FRAMES_PER_CHUNK = 20
    const val MAX_FRAME_BYTES = 200 * 1024
    const val MAX_PROP_KEYS = 50
    const val MAX_PROP_STRING = 256
    const val MAX_SCREEN_KEY = 200
    const val MAX_ELEMENT_KEY = 200

    /** Events buffered in memory before they are sealed into a persisted batch. */
    const val SEAL_AT = 50

    /** Events kept while waiting for the project config (nothing leaves the device meanwhile). */
    const val MAX_PENDING = 200

    /** Idle gaps longer than this do not count as active dwell (product spec §5.4). */
    const val IDLE_MS = 30_000L

    val EVENT_TYPES = setOf(
        "session.start", "session.end", "app.lifecycle", "screen.view", "screen.leave",
        "ui.tap", "ui.double_tap", "ui.long_press", "ui.swipe", "ui.scroll", "ui.input", "ui.response",
        "nav.change", "nav.reload", "error", "freeze", "custom", "outcome", "identity.identify", "identity.reset",
    )

    /** Session-level events that are kept even when the per-session event budget is used up. */
    fun isControl(type: String) = type.startsWith("session.") || type.startsWith("identity.")
}

/** Recording states a device may report (backend CLIENT_RECORDING_STATES). */
internal enum class RecordingState(val wire: String) {
    RECORDING("recording"),
    RECORDED("recorded"),
    PARTIAL("partial"),
    NOT_SAMPLED("not_sampled"),
    RULE_SKIPPED("rule_skipped"),
    DISABLED("disabled"),
    CONSENT_DENIED("consent_denied"),
    UNSUPPORTED_PLATFORM("unsupported_platform"),
    UPLOAD_FAILED("upload_failed"),

    /** Device budget (sessions per day, bytes per session) or a server `stop`: reported as not_sampled/partial. */
    BUDGET_EXCEEDED("budget_exceeded"),
    ;

    companion object {
        fun of(wire: String?): RecordingState? = entries.firstOrNull { it.wire == wire }
    }
}

/** One event (contract §3.1). [seq] is assigned when the event enters the session. */
internal class EaEvent(
    val eventId: String,
    val type: String,
    /** `SystemClock.elapsedRealtime()` at the event (session clock source). */
    val mono: Long,
    var ts: Long,
) {
    var seq: Int = -1
    var t: Long = 0
    var screenKey: String? = null
    var screenVisitId: String? = null
    var element: Map<String, Any?>? = null
    var layoutRev: String? = null
    var pos: Map<String, Any?>? = null
    var view: Map<String, Any?>? = null
    var errorEventId: String? = null
    var traceId: String? = null
    var capsuleId: String? = null
    var props: LinkedHashMap<String, Any?>? = null

    /** `identity.identify` buffered while capture was pending: the user it links from here on (never serialized). */
    var pendingUser: String? = null

    fun toJson(): Map<String, Any?> {
        val m = LinkedHashMap<String, Any?>()
        m["eventId"] = eventId
        m["seq"] = seq
        m["type"] = type
        m["t"] = t
        m["ts"] = ts
        screenKey?.let { m["screenKey"] = it }
        screenVisitId?.let { m["screenVisitId"] = it }
        element?.let { m["element"] = it }
        layoutRev?.let { m["layoutRev"] = it }
        pos?.let { m["pos"] = it }
        view?.let { m["view"] = it }
        errorEventId?.let { m["errorEventId"] = it }
        traceId?.let { m["traceId"] = it }
        capsuleId?.let { m["capsuleId"] = it }
        props?.takeIf { it.isNotEmpty() }?.let { m["props"] = it }
        return m
    }

    fun json(): String = Json.stringify(toJson())
}

/** Normalization shared by autocapture and the public API (contract §3.2, §3.5, §3.6). */
internal object EaNormalize {
    /** Id-like segments: the backend's rules (UUID, number, hex, email, date, opaque token). */
    fun isIdLike(segment: String) = EaPrivacy.isIdLike(segment)

    /** A segment or name carrying a secret (D40, D44, D45; backend `isSecretSegment`). */
    fun isSecretSegment(segment: String): Boolean = EaPrivacy.isSecretSegment(segment)

    /** True when the backend's free-text scrubber would change [text] (D44, D45). */
    // D62 g: a name that cannot be checked is treated as sensitive (the event is refused).
    fun looksSensitive(text: String): Boolean = guarded("name", true) { EaPrivacy.looksSensitive(text) }

    private val PROP_KEY = Regex("^[A-Za-z_][A-Za-z0-9_.]{0,63}$")
    private val EVENT_NAME = Regex("^[A-Za-z0-9_.:\\- ]{1,100}$")
    private val OUTCOME_NAME = Regex("^[A-Za-z0-9_.:-]{1,100}$")
    private val TAG = Regex("^[A-Za-z][A-Za-z0-9_.:-]{0,29}$")
    private val ROLE = Regex("^[A-Za-z][A-Za-z0-9_-]{0,29}$")
    val RESERVED_PROP_KEYS = setOf("value", "currency", "step")

    /** Free text longer than this is cut before it is scrubbed (then cut again to its field limit). */
    const val MAX_SCRUB_INPUT = 64 * 1024

    fun isEventName(name: String?) = name != null && EVENT_NAME.matches(name) && name.trim() == name
    fun isOutcomeName(name: String?) = name != null && OUTCOME_NAME.matches(name)
    fun isPropKey(key: String) = PROP_KEY.matches(key)

    private val TEMPLATE_ARG = Regex("\\{[^{}/]*\\}")

    /**
     * A route / screen name in the backend's canonical form (D46, D47;
     * `normalizeScreenKey` with `routeMode: native`): URL-shaped routes keep
     * their path only, plain names keep `#` and `?` as text; every `/`
     * segment is percent-decoded, NFC, whitespace-collapsed to one space
     * (never `-`), case kept; secrets become `:redacted`, ids and `{arg}`
     * placeholders `:id`. The backend re-normalizes it to the same key. Null
     * when nothing is left.
     */
    /**
     * D62 g: every normalizer entry point catches any [Throwable] (a `StackOverflowError` included) and fails closed:
     * a key that cannot be normalized drops its event, a property value or label that cannot be scrubbed is dropped.
     * The calling thread (the main thread for screens) never crashes. [faultForTest] injects a failure in tests.
     */
    @Volatile
    internal var faultForTest: ((String) -> Unit)? = null

    /**
     * D68 c (was D66 b's 50 ms): the scrub budget per event on the EA executor (`track`, `outcome`, taps, screens).
     * The main thread no longer scrubs anything, so it has no budget.
     */
    const val EXECUTOR_BUDGET_MS = 250L

    /**
     * D68 c: the most UTF-16 units of an app string the main thread keeps (it only copies, caps and enqueues). One unit
     * over the D62 f cap, so a longer value is still replaced whole by `[REDACTED]` on the executor.
     */
    const val CAPTURE_UNITS = EaPrivacy.MAX_TEXT_UNITS + 1

    /** D68 c: an app string as captured on the main thread: copied and capped, no rule applied. */
    fun capture(s: String): String = EaPrivacy.cutUnits(s, CAPTURE_UNITS)

    /** D68 c: event properties as captured on the main thread: a copy with every text value capped (no rule applied). */
    fun captureProps(props: Map<String, Any?>?): LinkedHashMap<String, Any?>? {
        if (props == null) return null
        val out = LinkedHashMap<String, Any?>(props.size)
        for ((k, v) in props) out[k] = if (v is CharSequence) capture(v.toString()) else v
        return out
    }

    /** Element map field: the key to use when the resolver's key normalizes to nothing (never sent). */
    const val FALLBACK_KEY_FIELD = "\u0000fallbackKey"

    /** D66 b: the local diagnostic that counts what the budget dropped (properties, labels and whole events). */
    const val BUDGET_DIAGNOSTIC = "ea_props_dropped_budget"
    private val budgetDrops = java.util.concurrent.atomic.AtomicLong()

    /** The process-wide [BUDGET_DIAGNOSTIC] count (local only; never sent). */
    fun budgetDropCount(): Long = budgetDrops.get()

    /** Replaces the budget clock (nanoseconds) in tests. */
    @Volatile
    internal var budgetClockForTest: (() -> Long)? = null

    /**
     * D66 b: a deterministic per-event cost bound. It is checked before and after each property value, label and key:
     * once [limitMs] has passed, what remains is dropped (fail closed) and counted. The cost of an event is at most
     * the budget plus one value, and one value is bounded by the 1,024-unit cap (D62 f).
     */
    class ScrubBudget(private val limitMs: Long) {
        private val clock: () -> Long = budgetClockForTest ?: System::nanoTime
        private val start = clock()
        var dropped = 0
            private set

        fun exceeded(): Boolean = clock() - start >= limitMs * 1_000_000L

        fun drop() {
            dropped++
            budgetDrops.incrementAndGet()
        }
    }

    /** What [elementKey] returns when the normalizer failed: the caller drops the event (D62 g). */
    const val DROPPED_KEY = "\u0000dropped"

    private inline fun <T> guarded(surface: String, failed: T, block: () -> T): T = try {
        faultForTest?.invoke(surface)
        block()
    } catch (_: Throwable) {
        failed
    }

    fun screenKey(raw: String?, budget: ScrubBudget? = null): String? {
        if (raw == null) return null
        if (budget != null && budget.exceeded()) {
            budget.drop()
            return null
        }
        val key = screenKeyUnbudgeted(raw)
        // D66 b: a key that took the event past its budget drops the event.
        if (key != null && budget != null && budget.exceeded()) {
            budget.drop()
            return null
        }
        return key
    }

    private fun screenKeyUnbudgeted(raw: String): String? {
        return guarded("screen", null) {
            // The raw name is bounded before any regex runs (D62 f′; the normalizer cuts it to 1,024 units again).
            val s = EaPrivacy.cutUnits(raw, EaPrivacy.MAX_TEXT_UNITS).replace(TEMPLATE_ARG, ":id")
            if (EaPrivacy.collapseSpaces(s).isEmpty()) null else EaPrivacy.normalizeScreenKey(s, EaPrivacy.ROUTE_MODE_NATIVE)
        }
    }

    /** `ProductActivity` / `ProductFragment` → `Product` stays recognizable; the class simple name is used as is. */
    fun classScreen(simpleName: String?): String? = simpleName?.takeIf { it.isNotBlank() }?.let { screenKey(it) }

    fun tag(name: String?): String? = name?.take(30)?.takeIf { TAG.matches(it) }
    fun role(name: String?): String? = name?.take(30)?.takeIf { ROLE.matches(it) }

    /** Element keys in the backend's canonical form: cards in any spelling and secret tokens `:redacted`, id-like tokens `:id`. */
    fun elementKey(raw: String, budget: ScrubBudget? = null): String? {
        if (budget != null && budget.exceeded()) {
            budget.drop()
            return DROPPED_KEY
        }
        val key = guarded("element", DROPPED_KEY) { EaPrivacy.normalizeElementKey(raw).takeIf { it.isNotBlank() } }
        if (key != DROPPED_KEY && budget != null && budget.exceeded()) {
            budget.drop()
            return DROPPED_KEY
        }
        return key
    }

    /**
     * Typed custom properties: ≤ 50 keys matching the key rule; values string
     * (≤ 256, scrubbed), finite number, boolean or null. Sensitive keys and
     * keys off the allowlist (except value/currency/step) are dropped, never
     * replaced. Returns kept props and dropped key names.
     */
    fun cleanProps(
        input: Map<String, Any?>?,
        allowlist: Set<String>,
        scrub: (String) -> String,
        isSensitiveKey: (String) -> Boolean,
        budget: ScrubBudget? = null,
    ): Pair<LinkedHashMap<String, Any?>, List<String>> {
        val props = LinkedHashMap<String, Any?>()
        val dropped = ArrayList<String>()
        if (input == null) return props to dropped
        // Event-local only. Reuse the pure normalizer while still invoking app rules
        // and checking the budget independently for each allowed property.
        val shared = HashMap<String, String>()
        fun normalize(text: String): String = shared.getOrPut(text) { EaPrivacy.scrubText(text, Ea.MAX_PROP_STRING) }
        for ((key, raw) in input) {
            if (!isPropKey(key) || isSensitiveKey(key) || (key !in RESERVED_PROP_KEYS && key !in allowlist) || props.size >= Ea.MAX_PROP_KEYS) {
                dropped.add(key)
                continue
            }
            // D66 b: once the event's budget is spent, the remaining properties are dropped (fail closed).
            if (budget != null && budget.exceeded()) {
                budget.drop()
                dropped.add(key)
                continue
            }
            val v: Any? = when (raw) {
                null -> null
                is Boolean -> raw
                // D49 d: an integer that is a card number is redacted like text.
                is Int, is Long, is Short, is Byte -> EaPrivacy.scrubNumber((raw as Number).toLong())
                is Number -> raw.toDouble().takeIf { it.isFinite() }?.let { EaPrivacy.scrubNumber(it) } ?: run { dropped.add(key); continue }
                // D45/N-4: the backend's free-text rules first (cards in any spelling, password-like tokens…), then the
                // device redactor. D49 c: redacted before the cut (inputs are bounded at 64 KiB for cost).
                // D62 f: a value over 1,024 UTF-16 units is `[REDACTED]` whole before any rule runs; D62 g: a failure
                // drops the value.
                is CharSequence -> guarded("prop", null) {
                    val clean = normalize(raw.toString().take(MAX_SCRUB_INPUT))
                    EaPrivacy.cutWhole(deviceScrub(clean, scrub, normalize = ::normalize), Ea.MAX_PROP_STRING)
                }?.takeUnless { budget != null && budget.exceeded() && run { budget.drop(); true } } ?: run {
                    dropped.add(key)
                    continue
                }
                else -> {
                    dropped.add(key)
                    continue
                }
            }
            props[key] = v
        }
        return props to dropped
    }

    /**
     * The device step (app rules, D54/D57 e) after the shared rules. When the
     * only thing it would change is a `:redacted` marker, the shared result is
     * kept (D51). Adjacent markers merge, and the step repeats with the shared
     * rules until neither changes the value (at most 4 passes), so what is sent
     * is a backend fixed point and a second pass changes nothing (X-P3-5).
     */
    fun deviceScrub(
        shared: String,
        scrub: (String) -> String,
        max: Int = Ea.MAX_PROP_STRING,
        normalize: (String) -> String = { EaPrivacy.scrubText(it, max) },
    ): String {
        var out = deviceOnce(shared, scrub)
        for (i in 0 until 3) {
            val again = normalize(out)
            val next = if (again == out) out else deviceOnce(again, scrub)
            if (next == out) break
            out = next
        }
        return out
    }

    private fun deviceOnce(shared: String, scrub: (String) -> String): String {
        val out = EaPrivacy.mergeMarkers(scrub(shared))
        if (out == shared || !shared.contains(":redacted")) return out
        return if (shared.replace(":redacted", EaPrivacy.REDACTED) == out) shared else out
    }

    /**
     * An element label (D56 d, D57) as the server would store it: dropped when
     * the shared rules would change it or it holds a marker followed by more
     * text; then the device step and a cut at 40 units that never splits a
     * pair or a marker; sent only when the server keeps it unchanged.
     */
    fun label(raw: String, scrub: (String) -> String, budget: ScrubBudget? = null): String? {
        if (budget != null && budget.exceeded()) {
            budget.drop()
            return null
        }
        val out = labelUnbudgeted(raw, scrub)
        if (out != null && budget != null && budget.exceeded()) {
            budget.drop()
            return null
        }
        return out
    }

    private fun labelUnbudgeted(raw: String, scrub: (String) -> String): String? = guarded("label", null) {
        val text = raw.take(MAX_SCRUB_INPUT)
        if (text.isBlank()) return@guarded null
        val shared = EaPrivacy.safeLabel(text) ?: return@guarded null
        val out = EaPrivacy.cutWhole(deviceScrub(shared, scrub, 40), 40)
        out.takeIf { it.isNotBlank() && EaPrivacy.safeLabel(it) == it }
    }

    /** `<layoutVersion>:<direction>:<orientation>:<widthBucket>` (contract §3.6), widths in dp. */
    fun layoutRev(version: String, direction: String, wDp: Int, hDp: Int): String {
        val bucket = when {
            wDp < 480 -> "<480"
            wDp < 768 -> "<768"
            wDp < 1024 -> "<1024"
            wDp < 1440 -> "<1440"
            else -> ">=1440"
        }
        return "${version.take(40)}:$direction:${if (hDp >= wDp) "portrait" else "landscape"}:$bucket".take(64)
    }

    fun layoutVersion(v: String?): String = (v ?: "").replace(Regex("[^A-Za-z0-9._-]"), "").take(40)

    /** 4 decimals in 0..1 (positions and boxes). */
    fun unit(v: Double): Double = (Math.round(v.coerceIn(0.0, 1.0) * 10_000.0) / 10_000.0)

    fun sha256Hex(text: String): String {
        val d = MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
        val sb = StringBuilder(64)
        for (b in d) sb.append(String.format("%02x", b.toInt() and 0xff))
        return sb.toString()
    }

    /** FNV-1a 64 of the user id salted with the device id: detects account switches locally, never sent. */
    fun identityHash(userId: String, salt: String): String {
        var h = -0x340d631b7bdddcdbL
        for (b in "$salt|$userId".toByteArray(Charsets.UTF_8)) {
            h = h xor (b.toLong() and 0xff)
            h *= 0x100000001b3L
        }
        return java.lang.Long.toUnsignedString(h, 16)
    }
}

/** A recording rule from the project (contract §9.2); conditions this SDK can't evaluate make the rule invalid. */
internal data class RecordingRule(
    val id: String,
    val action: String,
    val sampleRate: Double,
    val screenKey: String? = null,
    val event: String? = null,
    val outcomeName: String? = null,
    val outcomeStatus: String? = null,
    val error: Boolean? = null,
    val freeze: Boolean? = null,
    val release: String? = null,
    val platform: String? = null,
) {
    val isTrigger: Boolean get() = event != null || outcomeName != null || error == true || freeze == true
}

/**
 * The `experience` block of `/v1/sdk/config` (backend `sdkExperienceConfig`).
 * A missing or malformed block means off; bad fields fall back to safe values.
 */
internal data class RemoteExperience(
    val enabled: Boolean,
    val version: Int,
    val reason: String?,
    val analyticsSampleRate: Double,
    val backgroundTimeoutSeconds: Int,
    val autocapture: Autocapture,
    val maxEventsPerSession: Int,
    val flushIntervalSeconds: Int,
    val elementText: Boolean,
    val identityEnabled: Boolean,
    val propertyAllowlist: List<String>,
    val offlineQueueBytes: Long,
    val maxUploadBytesPerDevicePerDay: Long,
    val recording: Recording,
    /**
     * How long after a tap a screen change still counts as its response
     * (`ui.response`): the project's `friction.deadClick` threshold beyond
     * which a tap is dead (`max(slowMs, deadMs)`, default 3000 ms).
     */
    val responseWindowMs: Long = 3_000,
) {
    data class Autocapture(
        val screens: Boolean = true,
        val taps: Boolean = true,
        val gestures: Boolean = true,
        val scroll: Boolean = true,
        val navigation: Boolean = true,
        val errors: Boolean = true,
        val freezes: Boolean = true,
    )

    data class Recording(
        val enabled: Boolean = false,
        val sampleRate: Double = 0.0,
        val maskAllText: Boolean = true,
        val rules: List<RecordingRule> = emptyList(),
        val bufferSeconds: Int = 30,
        val maxSessionsPerDevicePerDay: Int = 5,
        val maxBytesPerSession: Long = 10L * 1024 * 1024,
        val maxDurationMinutes: Int = 60,
        val wifiOnly: Boolean = false,
        val fps: Double = 2.0,
        val quality: String = "standard",
    )

    companion object {
        private val RULE_KEYS = setOf("screenKey", "event", "release", "platform", "error", "freeze", "outcome")

        private fun obj(v: Any?): Map<String, Any?> {
            @Suppress("UNCHECKED_CAST")
            return (v as? Map<String, Any?>) ?: emptyMap()
        }

        private fun bool(v: Any?, d: Boolean) = v as? Boolean ?: d
        private fun num(v: Any?, d: Double, lo: Double, hi: Double): Double {
            val n = (v as? Number)?.toDouble() ?: return d
            return if (n.isFinite()) n.coerceIn(lo, hi) else d
        }
        private fun str(v: Any?, max: Int): String? = (v as? String)?.takeIf { it.isNotEmpty() && it.length <= max }
        private fun strs(v: Any?, max: Int, len: Int): List<String> =
            (v as? List<*>)?.filterIsInstance<String>()?.filter { it.isNotEmpty() && it.length <= len }?.take(max) ?: emptyList()

        private fun rule(v: Any?): RecordingRule? {
            val r = obj(v)
            val id = str(r["id"], 64) ?: return null
            val action = r["action"] as? String
            if (action != "record" && action != "skip") return null
            val w = obj(r["when"])
            // A condition this SDK cannot evaluate (urlContains, friction…) must never widen the rule to every session.
            if (w.isEmpty() || w.keys.any { it !in RULE_KEYS }) return null
            val outcome = obj(w["outcome"])
            val rule = RecordingRule(
                id = id,
                action = action,
                sampleRate = num(r["sampleRate"], 1.0, 0.0, 1.0),
                screenKey = str(w["screenKey"], 200),
                event = str(w["event"], 100),
                outcomeName = str(outcome["name"], 100),
                outcomeStatus = str(outcome["status"], 20),
                error = w["error"] as? Boolean,
                freeze = w["freeze"] as? Boolean,
                release = str(w["release"], 200),
                platform = str(w["platform"], 20),
            )
            // A condition with an invalid value invalidates the rule.
            val set = listOfNotNull(
                rule.screenKey?.let { "screenKey" }, rule.event?.let { "event" }, rule.release?.let { "release" },
                rule.platform?.let { "platform" }, rule.error?.let { "error" }, rule.freeze?.let { "freeze" },
                rule.outcomeName?.let { "outcome" },
            )
            return if (set.size == w.size) rule else null
        }

        /** Parses the block; null (off) when absent or not an object. */
        fun parse(block: Map<String, Any?>?): RemoteExperience? {
            if (block == null) return null
            val a = obj(block["analytics"])
            val ac = obj(a["autocapture"])
            val r = obj(block["recording"])
            val budgets = obj(block["budgets"])
            return RemoteExperience(
                enabled = block["enabled"] == true,
                version = num(block["version"], 0.0, 0.0, Int.MAX_VALUE.toDouble()).toInt(),
                reason = str(block["reason"], 64),
                analyticsSampleRate = num(a["sampleRate"], 1.0, 0.0, 1.0),
                backgroundTimeoutSeconds = num(a["backgroundTimeoutSeconds"], 30.0, 1.0, 7200.0).toInt(),
                autocapture = Autocapture(
                    screens = bool(ac["screens"], true),
                    taps = bool(ac["taps"], true),
                    gestures = bool(ac["gestures"], true),
                    scroll = bool(ac["scroll"], true),
                    navigation = bool(ac["navigation"], true),
                    errors = bool(ac["errors"], true),
                    freezes = bool(ac["freezes"], true),
                ),
                maxEventsPerSession = num(a["maxEventsPerSession"], 5000.0, 0.0, 100_000.0).toInt(),
                flushIntervalSeconds = num(a["flushIntervalSeconds"], 10.0, 1.0, 300.0).toInt(),
                elementText = bool(obj(block["capture"])["elementText"], false),
                identityEnabled = bool(obj(block["identity"])["enabled"], false),
                responseWindowMs = obj(obj(block["friction"])["deadClick"]).let { d ->
                    maxOf(num(d["slowMs"], 3000.0, 100.0, 60_000.0), num(d["deadMs"], 3000.0, 100.0, 60_000.0)).toLong()
                },
                propertyAllowlist = strs(block["propertyAllowlist"], 200, 64),
                offlineQueueBytes = (num(budgets["offlineQueueMb"], 5.0, 0.0, 100.0) * 1024 * 1024).toLong(),
                maxUploadBytesPerDevicePerDay = num(budgets["maxUploadBytesPerDevicePerDay"], 20.0 * 1024 * 1024, 0.0, 1024.0 * 1024 * 1024).toLong(),
                recording = Recording(
                    enabled = r["enabled"] == true,
                    sampleRate = num(r["sampleRate"], 0.0, 0.0, 1.0),
                    maskAllText = bool(r["maskAllText"], true),
                    rules = ((r["rules"] as? List<*>) ?: emptyList<Any?>()).take(50).mapNotNull { rule(it) },
                    bufferSeconds = num(r["bufferSeconds"], 30.0, 5.0, 120.0).toInt(),
                    maxSessionsPerDevicePerDay = num(r["maxSessionsPerDevicePerDay"], 5.0, 0.0, 1000.0).toInt(),
                    maxBytesPerSession = num(r["maxBytesPerSession"], 10.0 * 1024 * 1024, 0.0, 100.0 * 1024 * 1024).toLong(),
                    maxDurationMinutes = num(r["maxDurationMinutes"], 60.0, 1.0, 24.0 * 60).toInt(),
                    // Backend: 'any' | 'wifi'; the web SDK spells it 'unmetered'.
                    wifiOnly = r["uploadOn"] == "wifi" || r["uploadOn"] == "unmetered",
                    fps = num(r["fps"], 2.0, 0.2, 2.0),
                    quality = if (r["quality"] == "low") "low" else "standard",
                ),
            )
        }
    }
}

/** What applies now: `app ∧ remote` for switches, `min` for rates (the existing narrowing rule). */
internal class EffectiveExperience(val remote: RemoteExperience, app: ExperienceOptions) {
    val analyticsRate: Double = minOf(app.analyticsSampleRate.coerceIn(0.0, 1.0), remote.analyticsSampleRate)
    val recordingAllowed: Boolean = remote.recording.enabled && app.recordingEnabled
    val recordingRate: Double = minOf(app.recordingSampleRate.coerceIn(0.0, 1.0), remote.recording.sampleRate)
    val autocapture = RemoteExperience.Autocapture(
        screens = remote.autocapture.screens && app.autocaptureScreens,
        taps = remote.autocapture.taps && app.autocaptureTaps,
        gestures = remote.autocapture.gestures && app.autocaptureGestures,
        scroll = remote.autocapture.scroll && app.autocaptureScroll,
        navigation = remote.autocapture.navigation && app.autocaptureScreens,
        errors = remote.autocapture.errors && app.autocaptureErrors,
        freezes = remote.autocapture.freezes && app.autocaptureErrors,
    )
    val propertyAllowlist: Set<String> = remote.propertyAllowlist.filter { app.propertyAllowlist == null || it in app.propertyAllowlist }.toSet()
    val elementText: Boolean = remote.elementText && app.captureElementText

    /** Text is always masked in recordings (D3); the project setting can't unmask on Android in this release. */
    val maskAllText: Boolean = true
    val wifiOnly: Boolean = remote.recording.wifiOnly || app.recordingWifiOnly
    val backgroundTimeoutMs: Long = remote.backgroundTimeoutSeconds * 1000L
}
