package dev.bugcapsule.android.core

import dev.bugcapsule.android.experience.EaPrivacy
import java.util.regex.Matcher
import java.util.regex.Pattern

/**
 * On-device redaction applied before anything is recorded (capsule-v1
 * *Redaction*). A precise port of the Dart reference: by name (JSON keys,
 * headers, query parameters, tracked-text ids), by shape (credentials in free
 * text) and by app rules ([extraKeys], [extraHeaders], [patterns]).
 *
 * Word boundaries are ASCII lookarounds and `\s` is JavaScript's whitespace
 * set, so results match the Dart and web implementations exactly.
 */
class Redactor @JvmOverloads constructor(
    extraKeys: Collection<String> = emptyList(),
    extraHeaders: Collection<String> = emptyList(),
    patterns: Collection<Pattern> = emptyList(),
) {
    /** Keys the app added (config and remote config), as given. */
    val extraKeys: List<String> = extraKeys.distinct()

    /** Headers the app added, as given. */
    val extraHeaders: List<String> = extraHeaders.distinct()
    private val normalizedExtraKeys: Set<String> = extraKeys.map { normalize(it) }.toSet()
    private val headers: Set<String> = DEFAULT_HEADERS + extraHeaders.map { it.lowercase() }
    val patterns: List<Pattern> = patterns.toList()

    /** A redactor with these rules plus [keys], [headers] and [patterns]. */
    @JvmOverloads
    fun extend(
        keys: Collection<String> = emptyList(),
        headers: Collection<String> = emptyList(),
        patterns: Collection<Pattern> = emptyList(),
    ) = Redactor(
        (extraKeys + keys).distinct(),
        (extraHeaders + headers).distinct(),
        this.patterns + patterns,
    )

    fun isSensitiveKey(key: String): Boolean {
        val n = normalize(key)
        if (n in EXACT_KEYS || n in normalizedExtraKeys) return true
        return SUBSTRING_KEYS.any { n.contains(it) }
    }

    /** Like [isSensitiveKey], plus names that are only secret inside URLs. */
    fun isSensitiveQueryKey(key: String): Boolean {
        if (isSensitiveKey(key)) return true
        val n = normalize(key)
        if (n in EXACT_QUERY_KEYS) return true
        return SUBSTRING_QUERY_KEYS.any { n.contains(it) }
    }

    fun isSensitiveHeader(name: String): Boolean = name.lowercase() in headers || isSensitiveKey(name)

    // ------------------------------------------------------------------ JSON

    /**
     * Deep copy of a JSON-like value: values under sensitive keys are
     * replaced, strings are [scrubText]-ed, and strings holding a JSON object
     * or array are redacted recursively (re-encoded only when that changed
     * them).
     */
    fun redactJson(value: Any?): Any? = redact(value, 0).first

    private fun redact(value: Any?, depth: Int): Pair<Any?, Boolean> {
        if (depth > MAX_DEPTH) return PLACEHOLDER to true
        return when (value) {
            is String -> redactString(value, depth)
            is Map<*, *> -> {
                var changed = false
                val out = LinkedHashMap<String, Any?>()
                for ((k, v) in value) {
                    val key = k.toString()
                    if (v != null && isSensitiveKey(key)) {
                        out[key] = PLACEHOLDER
                        changed = true
                    } else {
                        val (r, c) = redact(v, depth + 1)
                        out[key] = r
                        changed = changed || c
                    }
                }
                out to changed
            }
            is List<*> -> {
                var changed = false
                val out = ArrayList<Any?>(value.size)
                for (item in value) {
                    val (r, c) = redact(item, depth + 1)
                    out.add(r)
                    changed = changed || c
                }
                out to changed
            }
            else -> value to false
        }
    }

    private fun redactString(value: String, depth: Int): Pair<Any?, Boolean> {
        val trimmed = DartText.trimLeft(value)
        if (trimmed.length >= 2 && value.length <= MAX_EMBEDDED_JSON &&
            (trimmed.startsWith("{") || trimmed.startsWith("["))
        ) {
            val decoded = try {
                Json.parse(value)
            } catch (_: JsonFormatException) {
                null
            } catch (_: JsonDepthException) {
                null
            }
            if (decoded is Map<*, *> || decoded is List<*>) {
                val (r, changed) = redact(decoded, depth + 1)
                return if (changed) Json.stringify(r) to true else value to false
            }
        }
        val scrubbed = scrubText(value)
        return scrubbed to (scrubbed !== value)
    }

    // ------------------------------------------------------------ free text

    /** Removes credentials from free text; returns [text] itself when nothing matched. */
    fun scrubText(text: String): String {
        if (text.length < 5) return text
        var out = text
        out = replaceAll(out, AUTH_SCHEME) { m -> "${m.group(1)} $PLACEHOLDER" }
        out = JWT.matcher(out).replaceAll(Matcher.quoteReplacement(PLACEHOLDER))
        out = KNOWN_KEYS.matcher(out).replaceAll(Matcher.quoteReplacement(PLACEHOLDER))
        out = replaceAll(out, QUOTED_PAIR) { m ->
            if (!isSensitiveQueryKey(m.group(2)) || m.group(5) == PLACEHOLDER) {
                m.group(0)
            } else {
                "${m.group(1)}${m.group(2)}${m.group(1)}${m.group(3)}${m.group(4)}$PLACEHOLDER${m.group(4)}"
            }
        }
        out = replaceAll(out, EQUALS_PAIR) { m ->
            if (!isSensitiveQueryKey(m.group(1)) || m.group(2) == PLACEHOLDER) m.group(0) else "${m.group(1)}=$PLACEHOLDER"
        }
        out = replaceAll(out, COLON_PAIR) { m ->
            val value = m.group(3)
            // `https://...` is a URL scheme, not a key.
            if (value.startsWith("//") || !isSensitiveKey(m.group(1)) || value.contains(PLACEHOLDER)) {
                m.group(0)
            } else {
                "${m.group(1)}${m.group(2)}$PLACEHOLDER"
            }
        }
        out = replaceAll(out, CARD_DIGITS) { m -> if (luhn(m.group(0))) PLACEHOLDER else m.group(0) }
        for (p in patterns) {
            out = p.matcher(out).replaceAll(Matcher.quoteReplacement(PLACEHOLDER))
        }
        return if (out == text) text else out
    }

    // ---------------------------------- Experience values after the shared rules (D54, D57 e)

    /**
     * Experience labels and property values, which the shared Experience
     * rules (`EaPrivacy.scrubText`, the backend's canonical form) already
     * scrubbed. Every device rule and app rule (extra keys, patterns) still
     * runs, except the built-in auth-scheme rule, which the shared D53 (e)
     * rule replaces (so `Token balance` stays a plain phrase). A scheme word
     * and its token are one pair value (`favcolor=Token abcdefghij`). Existing
     * markers are left alone: a pair value that already starts with a marker
     * (`password==[REDACTED]`, `user[password]=[REDACTED]/…`) is kept, and a
     * value is redacted only up to the next marker. Adjacent markers merge and
     * the step repeats until stable (at most 4 passes), so a second pass
     * changes nothing. Public [scrubText] is unchanged.
     */
    internal fun scrubTextAfterShared(text: String): String {
        var out = text
        for (i in 0 until 4) {
            val next = scrubAfterSharedOnce(out)
            if (next == out) break
            out = next
        }
        return if (out == text) text else out
    }

    /** The value up to the first marker and the rest; null when the value (after `=`, `＝` or a quote) already is a marker. */
    private fun sharedHead(value: String): Pair<String, String>? {
        val m = SHARED_MARKER.matcher(value)
        val at = if (m.find()) m.start() else -1
        val before = if (at < 0) value else value.substring(0, at)
        if (before.trimStart('=', '\uFF1D', '"', '\'').isEmpty()) return null
        return before to (if (at < 0) "" else value.substring(at))
    }

    /**
     * D58 f (item 10): a device `=`/`:` pair rule locates the value like the
     * shared rule and never leaves a marker followed by the value it hid.
     * After the name and separator: the rest of a separator run (`=`, `＝`,
     * `>`, `:` not followed by `redacted`), then spaces and default-ignorables
     * (`\p{Cf}`), then an optional `\` before a quote. A closed quote is the
     * value, quotes included; otherwise the token up to whitespace or
     * `, ; & ) ] }` (`[REDACTED]` is one unit, a Cf never ends it, a scheme
     * word takes its token). A value the shared rules already redacted (it
     * starts with a marker after `=` or quotes, or is only markers) is left
     * alone; otherwise it is redacted through its end, or up to a marker inside
     * an unquoted token.
     */
    private inline fun devicePairs(text: String, head: Pattern, url: Boolean, isName: (String) -> Boolean): String {
        val m = head.matcher(text)
        val sb = StringBuilder()
        var last = 0
        var from = 0
        val n = text.length
        while (from <= n && m.find(from)) {
            val sepEnd = m.end()
            from = sepEnd
            if (!isName(m.group(1))) continue
            var i = sepEnd
            while (i < n && (text[i] == '=' || text[i] == '\uFF1D' || text[i] == '>' || (text[i] == ':' && !text.startsWith(":redacted", i)))) i++
            while (i < n) {
                val cp = text.codePointAt(i)
                if ((cp != '\n'.code && isWs(cp)) || Character.getType(cp) == Character.FORMAT.toInt()) i += Character.charCount(cp) else break
            }
            // D62 b′ (app keys too): punctuation and a string prefix letter before an opening quote stay
            // (`favcolor=("x")`, `favcolor=@"x"`); the quoted value is redacted.
            i += EaPrivacy.quotePrefix(text.substring(i, minOf(i + 8, n))).length
            if (i + 1 < n && text[i] == '\\' && (text[i + 1] == '"' || text[i + 1] == '\'')) i++
            val start = i
            if (url && text.startsWith("//", start)) continue
            val q = text.getOrNull(start)
            val close = if (q == '"' || q == '\'') text.indexOf(q, start + 1) else -1
            val end: Int
            val quoted = close > 0
            if (quoted) {
                end = close + 1
            } else {
                var j = start
                while (j < n) {
                    if (text.startsWith(PLACEHOLDER, j)) {
                        j += PLACEHOLDER.length
                        continue
                    }
                    val cp = text.codePointAt(j)
                    if (Character.getType(cp) != Character.FORMAT.toInt() && (isWs(cp) || cp in TOKEN_STOP)) break
                    // D60: the value ends before a run of `/ = : > ;` or default-ignorables that a secret pair follows
                    // (`password=x/token="v"`, a shared or a device/app name); that pair is scanned on its own.
                    if (EaPrivacy.boundaryAt(text, j) > 0) {
                        var k = j
                        while (k < n) {
                            val w = EaPrivacy.boundaryAt(text, k)
                            if (w == 0) break
                            k += w
                        }
                        if (k < n && (EaPrivacy.secretPairAt(text, k) || devicePairAt(text, k))) break
                        j = k
                        continue
                    }
                    j += Character.charCount(cp)
                }
                if (SCHEME_WORD.matcher(text.substring(start, j)).matches()) {
                    val t = SCHEME_TOKEN.matcher(text).region(j, n)
                    if (t.lookingAt()) j = t.end()
                }
                end = j
            }
            val value = text.substring(start, end)
            val bare = value.trimStart('=', '\uFF1D', '"', '\'')
            if (value.isEmpty() || bare.startsWith(PLACEHOLDER) || bare.startsWith(":redacted") || MARKER_ONLY.matcher(value).matches()) {
                from = maxOf(end, sepEnd)
                continue
            }
            val cut = if (quoted) end else start + value.indexOf(PLACEHOLDER).let { if (it < 0) value.length else it }.let { k ->
                value.indexOf(":redacted").let { r -> if (r in 0 until k) r else k }
            }
            if (quoted) {
                // A quoted value keeps its quotes (an escaped closing quote too), as the shared rule does (D62 b′).
                val innerEnd = if (close - 1 > start && text[close - 1] == '\\') close - 1 else close
                sb.append(text, last, start + 1).append(PLACEHOLDER)
                last = innerEnd
            } else {
                sb.append(text, last, start).append(PLACEHOLDER)
                last = cut
            }
            from = maxOf(cut, sepEnd)
        }
        return if (last == 0 && sb.isEmpty()) text else sb.append(text, last, n).toString()
    }

    /** A device- or app-sensitive name and its `=` or `:` start exactly at [i]. */
    private fun devicePairAt(text: String, i: Int): Boolean {
        val e = EQUALS_NAME.matcher(text).region(i, text.length).useTransparentBounds(true).useAnchoringBounds(false)
        if (e.lookingAt() && isSensitiveQueryKey(e.group(1))) return true
        val c = COLON_NAME.matcher(text).region(i, text.length).useTransparentBounds(true).useAnchoringBounds(false)
        return c.lookingAt() && isSensitiveKey(c.group(1))
    }

    private fun isWs(cp: Int): Boolean = cp in 0x09..0x0D || cp == 0x20 || cp == 0xA0 || cp == 0x1680 || cp in 0x2000..0x200A ||
        cp == 0x2028 || cp == 0x2029 || cp == 0x202F || cp == 0x205F || cp == 0x3000 || cp == 0xFEFF

    private fun scrubAfterSharedOnce(text: String): String {
        if (text.length < 5) return text
        var out = text
        out = JWT.matcher(out).replaceAll(Matcher.quoteReplacement(PLACEHOLDER))
        out = KNOWN_KEYS.matcher(out).replaceAll(Matcher.quoteReplacement(PLACEHOLDER))
        out = replaceAll(out, QUOTED_PAIR) { m ->
            val head = sharedHead(m.group(5))
            if (!isSensitiveQueryKey(m.group(2)) || head == null) {
                m.group(0)
            } else {
                "${m.group(1)}${m.group(2)}${m.group(1)}${m.group(3)}${m.group(4)}$PLACEHOLDER${head.second}${m.group(4)}"
            }
        }
        out = devicePairs(out, EQUALS_NAME, url = false) { isSensitiveQueryKey(it) }
        out = devicePairs(out, COLON_NAME, url = true) { isSensitiveKey(it) }
        out = replaceAll(out, CARD_DIGITS) { m -> if (luhn(m.group(0))) PLACEHOLDER else m.group(0) }
        for (p in patterns) {
            out = p.matcher(out).replaceAll(Matcher.quoteReplacement(PLACEHOLDER))
        }
        return MARKER_RUN.matcher(out).replaceAll(Matcher.quoteReplacement(PLACEHOLDER))
    }

    // ------------------------------------------------------ headers and URLs

    /** Lower-cases names, joins multi-value headers, redacts sensitive ones, scrubs the rest. */
    fun redactHeaders(headers: Map<String, Any?>): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        for ((name, value) in headers) {
            out[name.lowercase()] = if (isSensitiveHeader(name)) {
                PLACEHOLDER
            } else {
                scrubText(if (value is List<*>) value.joinToString(", ") else value.toString())
            }
        }
        return out
    }

    /**
     * Redacts user info, sensitive query parameters and sensitive `key=value`
     * pairs in the fragment. The path is kept. Malformed escapes drop query
     * and fragment rather than throw.
     */
    fun redactUri(uri: DartUri): DartUri = try {
        redactUriUnsafe(uri)
    } catch (_: RuntimeException) {
        uri.withoutQueryAndFragment()
    }

    private fun redactUriUnsafe(uri: DartUri): DartUri {
        var result = uri
        if (uri.userInfo.isNotEmpty()) result = result.replace(userInfo = "REDACTED")
        if (uri.hasQuery) {
            var changed = false
            val params = LinkedHashMap<String, List<String>>()
            for ((key, values) in uri.queryParametersAll()) {
                if (isSensitiveQueryKey(key)) {
                    changed = true
                    params[key] = listOf(PLACEHOLDER)
                } else {
                    val scrubbed = values.map { scrubText(it) }
                    for (i in values.indices) if (scrubbed[i] !== values[i]) changed = true
                    params[key] = scrubbed
                }
            }
            if (changed) result = result.replace(queryParameters = params)
        }
        val fragment = uri.fragment
        if (fragment != null && fragment.contains('=')) {
            val scrubbed = replaceAll(fragment, EQUALS_PAIR) { m ->
                if (isSensitiveQueryKey(m.group(1))) "${m.group(1)}=$PLACEHOLDER" else m.group(0)
            }
            if (scrubbed != fragment) result = result.replace(fragment = scrubbed)
        }
        return result
    }

    /** [redactUri] for a string; falls back to [scrubText] when it does not parse. */
    fun redactUrl(url: String): String {
        val uri = DartUri.tryParse(url) ?: return scrubText(url)
        val redacted = redactUri(uri)
        return if (redacted === uri) url else redacted.toString()
    }

    /** Tracked text: the whole value when the id looks sensitive or [sensitive], else scrubbed. */
    @JvmOverloads
    fun redactText(fieldId: String, value: String, sensitive: Boolean = false): String =
        if (sensitive || isSensitiveKey(fieldId)) PLACEHOLDER else scrubText(value)

    companion object {
        const val PLACEHOLDER = "[REDACTED]"

        private val DEFAULT_HEADERS = setOf(
            "authorization", "cookie", "set-cookie", "proxy-authorization", "x-api-key", "x-auth-token",
        )
        private val EXACT_KEYS = setOf("pin", "pan", "otp", "ssn", "cvv", "cvc", "passcode", "iban")
        private val SUBSTRING_KEYS = listOf(
            "password", "passwd", "token", "secret", "apikey", "authorization",
            "cookie", "cardnumber", "creditcard", "privatekey", "sessionid",
        )
        private val EXACT_QUERY_KEYS = setOf("code", "sig", "key", "auth", "sid", "session")
        private val SUBSTRING_QUERY_KEYS = listOf("signature", "credential")

        private const val MAX_DEPTH = 64
        private const val MAX_EMBEDDED_JSON = 64 * 1024

        private val NORMALIZE_CHARS = Regex("[_\\-${DartText.WS_CLASS}.]")
        private fun normalize(key: String) = key.lowercase().replace(NORMALIZE_CHARS, "")

        private const val WB = "(?<![A-Za-z0-9_])"
        private const val WE = "(?![A-Za-z0-9_])"
        private const val S = "[${DartText.WS_CLASS}]"

        private val AUTH_SCHEME =
            Pattern.compile("$WB(Bearer|Basic|Token|Digest)$S+[A-Za-z0-9\\-._~+/]{6,}=*", Pattern.CASE_INSENSITIVE)
        private val JWT = Pattern.compile("${WB}eyJ[A-Za-z0-9_-]{5,}\\.[A-Za-z0-9_-]{5,}\\.[A-Za-z0-9_-]*")
        private val KNOWN_KEYS = Pattern.compile(
            "$WB(?:(?:sk|pk|rk)_(?:live|test)_[A-Za-z0-9]{8,}" +
                "|AKIA[0-9A-Z]{16}" +
                "|gh[pousr]_[A-Za-z0-9]{20,}" +
                "|xox[abprs]-[A-Za-z0-9-]{10,}" +
                "|AIza[0-9A-Za-z_-]{30,}" +
                // Every BugCapsule credential (bci_/bcs_, bct_ and bcsdk.v<n>.,
                // bca_, bcw_/bcp_/bcv_, bcpd_); trust anchors are public.
                "|bc(?:[isawpvt]|pd)_[A-Za-z0-9_-]{20,}" +
                "|bcsdk\\.v[0-9]+\\.[A-Za-z0-9_-]{20,})",
        )

        // JavaScript `.` excludes \n \r    ; spelled out so Java's
        // extra \u0085 exclusion does not differ.
        private val QUOTED_PAIR = Pattern.compile(
            "([\"'])([^\"'\\\\]{1,100})\\1($S*[:=]$S*)([\"'])((?:[^\"'\\\\]|\\\\[^\\n\\r\\u2028\\u2029])*)\\4",
        )
        private val EQUALS_PAIR = Pattern.compile(
            "(?<![A-Za-z0-9_\\-.\\[\\]])([A-Za-z0-9_\\-.\\[\\]]{1,100})=([^&${DartText.WS_CLASS}\"'#;,)<>]+)",
        )
        private val COLON_PAIR = Pattern.compile(
            "(?<![A-Za-z0-9_\\-.])([A-Za-z0-9_\\-.]{2,100})($S*:$S*)([^,${DartText.WS_CLASS}}{\\]\\[]+)",
        )

        // Experience values (D57 e, D58 f): the device pair rules find the name and separator; the value is located
        // like the shared rule, and a scheme word takes its token (the scheme rule does not run here).
        private val EQUALS_NAME = Pattern.compile("(?<![A-Za-z0-9_\\-.\\[\\]])([A-Za-z0-9_\\-.\\[\\]]{1,100})=")
        private val COLON_NAME = Pattern.compile("(?<![A-Za-z0-9_\\-.])([A-Za-z0-9_\\-.]{2,100})($S*:$S*)")
        private val SCHEME_WORD = Pattern.compile("(?i)bearer|basic|token|digest|apikey|negotiate|ntlm|dpop|hawk")
        private val SCHEME_TOKEN = Pattern.compile("[${DartText.WS_CLASS}&&[^\\n]]+[^${DartText.WS_CLASS},;&)\\]}\"']+")
        private val TOKEN_STOP = setOf(','.code, ';'.code, '&'.code, ')'.code, ']'.code, '}'.code)
        private val MARKER_ONLY = Pattern.compile("^[^\\p{L}\\p{N}]*(?:(?:\\[REDACTED\\]|:redacted)[^\\p{L}\\p{N}]*)+$")
        private val SHARED_MARKER = Pattern.compile("\\[REDACTED\\]|:redacted")
        private val MARKER_RUN = Pattern.compile("(?:\\[REDACTED\\]){2,}")

        /** Card-number shaped: 13-19 digits starting with a network prefix; Luhn-checked. */
        private val CARD_DIGITS = Pattern.compile("$WB[2-6][0-9](?:[ -]?[0-9]){11,17}$WE")

        private inline fun replaceAll(input: String, pattern: Pattern, fn: (Matcher) -> String): String {
            val m = pattern.matcher(input)
            if (!m.find()) return input
            val sb = StringBuilder()
            var last = 0
            do {
                sb.append(input, last, m.start())
                sb.append(fn(m))
                last = m.end()
            } while (m.find())
            sb.append(input, last, input.length)
            return sb.toString()
        }

        private fun luhn(candidate: String): Boolean {
            val digits = candidate.filter { it != ' ' && it != '-' }
            if (digits.length < 13 || digits.length > 19) return false
            var sum = 0
            var alt = false
            for (i in digits.length - 1 downTo 0) {
                var d = digits[i] - '0'
                if (alt) {
                    d *= 2
                    if (d > 9) d -= 9
                }
                sum += d
                alt = !alt
            }
            return sum % 10 == 0
        }
    }
}
