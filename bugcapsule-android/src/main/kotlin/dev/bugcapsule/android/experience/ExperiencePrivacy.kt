package dev.bugcapsule.android.experience

import dev.bugcapsule.android.core.DartText
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.text.Normalizer
import java.util.regex.Pattern

/**
 * The shared Experience Analytics privacy rules (decisions D40, D44, D45,
 * D46): a port of the backend's canonical normalizer
 * (`bug_capsule_backend/src/experience/privacy.ts`), held to the shared
 * vector file `test/fixtures/experience/privacy-vectors.json`. What leaves
 * the device is already a fixed point of the backend: the server finds
 * nothing left to scrub.
 *
 * - Cards in any spelling (D44): digit groups joined by any 1–3
 *   non-alphanumeric separators, 13–19 digits passing Luhn.
 * - Password-like (D45): one token of 8+ characters with a letter, a digit
 *   and a symbol; the spelled word only when decorated (`Pa55word`), never
 *   `Reset password`.
 * - Screen keys (D46): spaces kept (never `-`), case kept, `#`/`?` are URL
 *   syntax only in URL-shaped routes.
 *
 * Whitespace and word boundaries follow JavaScript (the backend's), not
 * Java's defaults.
 */
internal object EaPrivacy {
    const val REDACTED = "[REDACTED]"

    private const val WS = DartText.WS_CLASS

    /** JavaScript `\b` (ASCII word characters), whatever the platform regex engine does with Unicode. */
    private const val B = "(?:(?<=[A-Za-z0-9_])(?![A-Za-z0-9_])|(?<![A-Za-z0-9_])(?=[A-Za-z0-9_]))"

    /** Whitespace, incl. no-break, thin, ideographic and zero-width spaces. */
    private val SPACES = Regex("[$WS\\u180e\\u200b]+")

    fun collapseSpaces(value: String): String = value.replace(SPACES, " ").trim(' ')

    fun nfc(value: String): String = if (Normalizer.isNormalized(value, Normalizer.Form.NFC)) value else Normalizer.normalize(value, Normalizer.Form.NFC)

    private val PERCENT_RUN = Regex("(?:%[0-9a-fA-F]{2})+")

    /**
     * Percent-decodes every valid UTF-8 sequence; invalid ones stay as sent.
     * An encoded `/` (`%2F`) stays encoded so it never splits a segment.
     */
    fun percentDecode(value: String, keep: Set<Int> = KEEP_SLASH): String {
        if ('%' !in value) return value
        return PERCENT_RUN.replace(value) { m -> decodeRun(m.value, keep) ?: m.value }
    }

    private val KEEP_SLASH = setOf(0x2F)

    /** URL-shaped screen keys also keep `%23` and `%3F` encoded: decoded they would read as URL syntax next time (D53 c). */
    private val KEEP_URL_SYNTAX = setOf(0x2F, 0x23, 0x3F)

    /** At most two decodings (D49 b): `%2520` hides a space behind two encodings. Used to look for secrets. */
    fun percentDecodeTwice(value: String): String = percentDecode(percentDecode(value))

    /** Any Unicode decimal digit (Nd: Arabic-Indic, full-width, …) as ASCII (D49 a). */
    fun asciiDigits(value: String): String {
        if (value.all { it in '0'..'9' }) return value
        val sb = StringBuilder(value.length)
        var i = 0
        while (i < value.length) {
            val cp = value.codePointAt(i)
            if (Character.getType(cp) == Character.DECIMAL_DIGIT_NUMBER.toInt()) sb.append(Character.digit(cp, 10)) else sb.appendCodePoint(cp)
            i += Character.charCount(cp)
        }
        return sb.toString()
    }

    private fun decodeRun(run: String, keep: Set<Int>): String? {
        val sb = StringBuilder()
        val bytes = ByteArrayOutputStream()
        fun flush(): Boolean {
            if (bytes.size() == 0) return true
            val dec = Charsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
            return try {
                sb.append(dec.decode(ByteBuffer.wrap(bytes.toByteArray())))
                bytes.reset()
                true
            } catch (_: Exception) {
                false
            }
        }
        var i = 0
        while (i < run.length) {
            val b = run.substring(i + 1, i + 3).toInt(16)
            if (b in keep) {
                if (!flush()) return null
                sb.append('%').append(run.substring(i + 1, i + 3).uppercase())
            } else {
                bytes.write(b)
            }
            i += 3
        }
        return if (flush()) sb.toString() else null
    }

    fun luhn(digits: String): Boolean {
        // Only ASCII digits (a lone surrogate from an astral digit never passes, as in JS: NaN).
        if (digits.any { it !in '0'..'9' }) return false
        var sum = 0
        for (i in digits.indices) {
            var d = digits[digits.length - 1 - i] - '0'
            if (i % 2 == 1) {
                d *= 2
                if (d > 9) d -= 9
            }
            sum += d
        }
        return sum % 10 == 0
    }

    /** Digit groups joined by separators: anything but letters and digits, at most 3 characters (D44). */
    // An HTML or JS whitespace escape (`&nbsp;` `&#32;` `&#160;` `&#x20;` `&#xa0;` `\u0020` `\u00a0` `\x20`) is one
    // separator character (D58 g); the digits inside an escape are never a card group.
    private const val CARD_ESC = "&nbsp;|&#32;|&#160;|&#[xX]20;|&#[xX][aA]0;|\\\\u0020|\\\\u00[aA]0|\\\\[xX]20"
    private val CARD_ESC_AT = Regex(CARD_ESC).toPattern()
    private val DIGITS = Regex("$CARD_ESC|\\p{Nd}+")

    private fun ndAt(s: String, i: Int): Int {
        if (i >= s.length) return 0
        val cp = s.codePointAt(i)
        return if (Character.getType(cp) == Character.DECIMAL_DIGIT_NUMBER.toInt()) Character.charCount(cp) else 0
    }

    private fun digitsEnd(s: String, from: Int): Int {
        var i = from
        while (true) {
            val w = ndAt(s, i)
            if (w == 0) return i
            i += w
        }
    }

    private fun isLetterOrNumber(cp: Int): Boolean = when (Character.getType(cp)) {
        Character.UPPERCASE_LETTER.toInt(), Character.LOWERCASE_LETTER.toInt(), Character.TITLECASE_LETTER.toInt(),
        Character.MODIFIER_LETTER.toInt(), Character.OTHER_LETTER.toInt(),
        Character.DECIMAL_DIGIT_NUMBER.toInt(), Character.LETTER_NUMBER.toInt(), Character.OTHER_NUMBER.toInt(),
        -> true
        else -> false
    }

    /**
     * One more `(?:(?:CARD_ESC|[^\p{L}\p{N}]){1,3}\p{Nd}+)` repetition of the backend's `DIGIT_RUN` at [p], tried in
     * the regex's own priority order (an escape before a single character, more separators before the digits); the
     * end of the digits, or -1. At most 2 alternatives at 3 depths: constant work, no recursion per character (D62 g).
     */
    private fun digitRunStep(s: String, p: Int, k: Int): Int {
        if (p >= s.length) return -1
        val esc = CARD_ESC_AT.matcher(s).region(p, s.length).let { if (it.lookingAt()) it.end() - p else 0 }
        val cp = s.codePointAt(p)
        val one = if (isLetterOrNumber(cp)) 0 else Character.charCount(cp)
        for (len in intArrayOf(esc, one)) {
            if (len == 0) continue
            val q = p + len
            if (k + 1 < 3) {
                val r = digitRunStep(s, q, k + 1)
                if (r >= 0) return r
            }
            if (ndAt(s, q) > 0) return digitsEnd(s, q)
        }
        return -1
    }

    /**
     * The matches of the backend's `DIGIT_RUN` (`\p{Nd}+(?:(?:CARD_ESC|[^\p{L}\p{N}]){1,3}\p{Nd}+)*`) by a linear scan.
     * In `java.util.regex` that pattern recursed once per repetition and overflowed the stack from about 2K characters
     * (QA EA-31b P2-2). Nothing follows the repetition, so each repetition the regex takes is final: the same matches.
     */
    fun digitRuns(text: String): List<IntRange> {
        val out = ArrayList<IntRange>()
        var i = 0
        while (i < text.length) {
            val w = ndAt(text, i)
            if (w == 0) {
                i++
                continue
            }
            var end = digitsEnd(text, i)
            while (true) {
                val next = digitRunStep(text, end, 0)
                if (next < 0) break
                end = next
            }
            out.add(i until end)
            i = end
        }
        return out
    }

    /** [start, end) spans of card numbers in any spelling (D44). */
    fun cardSpans(text: String): List<IntRange> {
        val spans = ArrayList<IntRange>()
        for (m in digitRuns(text)) {
            val run = text.substring(m.first, m.last + 1)
            // (start, length, ASCII digits): any script's decimal digits count (D49 a); a change of digit script is a
            // group boundary (D56 a): `456٤١١١ ١١١١ …` holds the card `٤١١١ ١١١١ …`.
            val groups = DIGITS.findAll(run).filter { Character.getType(it.value.codePointAt(0)) == Character.DECIMAL_DIGIT_NUMBER.toInt() }.flatMap { g ->
                scriptRuns(g.value).map { (o, r) -> Triple(m.first + g.range.first + o, r.length, asciiDigits(r)) }
            }.toList()
            var i = 0
            while (i < groups.size) {
                val digits = StringBuilder()
                for (j in i until groups.size) {
                    digits.append(groups[j].third)
                    if (digits.length > MAX_CARD_DIGITS) break
                    if (digits.length >= MIN_CARD_DIGITS && luhn(digits.toString())) {
                        spans.add(groups[i].first until groups[j].first + groups[j].second)
                        i = j
                        break
                    }
                }
                i++
            }
        }
        return spans
    }

    /**
     * Splits a digit run where the digit script changes (backend `scriptRuns`): per UTF-16 unit, a script's zero is the
     * code minus the digit value. A surrogate half has no value (JS NaN), so it always starts a new run, and so does
     * the unit after it.
     */
    private fun scriptRuns(run: String): List<Pair<Int, String>> {
        val out = ArrayList<Pair<Int, StringBuilder>>()
        var zero: Int? = -1
        for (i in run.indices) {
            val ch = run[i]
            val v = if (Character.isSurrogate(ch)) -1 else Character.digit(ch, 10)
            val z: Int? = if (v < 0) null else ch.code - v
            if (z == null || zero == null || z != zero) out.add(i to StringBuilder())
            zero = z
            out.last().second.append(ch)
        }
        return out.map { it.first to it.second.toString() }
    }

    fun hasCardNumber(text: String): Boolean = cardSpans(text).isNotEmpty()

    private fun replaceSpans(text: String, spans: List<IntRange>, by: String): String {
        val sb = StringBuilder()
        var at = 0
        for (r in spans) {
            sb.append(text, at, r.first).append(by)
            at = r.last + 1
        }
        return sb.append(text, at, text.length).toString()
    }

    /**
     * D73 d: an email-shaped value. `^[^@WS]+@[^@WS]+\\.[^@WS]+$` split a dotted domain every way when `$` failed
     * (quadratic). The same language: a domain with a `.` that has a unit on each side (one scan), taken whole to `$`.
     */
    private const val ID_EMAIL = "^[^@$WS]++@(?=[^@$WS]+\\.[^@$WS])[^@$WS]++$"

    /** Tests only (D73 d): the email pattern and the one it replaced. */
    internal val idEmailForTest: Pair<Regex, Regex> by lazy { Regex(ID_EMAIL) to Regex("^[^@$WS]+@[^@$WS]+\\.[^@$WS]+$") }

    /** Tokens that are credentials on their own. */
    private val STRONG_TOKENS = listOf(
        Regex("^(?:otp|pin|cvv|cvc|code|passcode|verification|verify|2fa|mfa)[-_ =:]?[0-9]{3,8}$", RegexOption.IGNORE_CASE),
        Regex(ID_EMAIL),
        Regex("^\\+[0-9][0-9 -]{7,}$"),
        Regex("^eyJ[A-Za-z0-9_-]{5,}\\.[A-Za-z0-9_-]{5,}\\.[A-Za-z0-9_-]*$"),
        Regex("^(?:sk|pk|rk)_(?:live|test)_[A-Za-z0-9]{8,}$|^(?:ghp|gho|ghs|github_pat|xox[abpr]|bct|bcs|bci|AKIA)[A-Za-z0-9_-]{8,}$"),
    )

    /** A named one-time code anywhere: "Code 482913", "otp: 4821". */
    // D72 e: `[ws]*[:=#]?[ws]*` let two quantifiers share a space run (quadratic when no digits follow). The separator
    // and the spaces after it are one optional group now: the same language, the same matches and groups
    // (ExperienceD68GatesTest compares each rewritten rule with its old pattern).
    private const val CODE_GAP = "[$WS]*(?:[:=#][$WS]*)?"
    private val NAMED_CODE = Regex("$B(?:otp|pin|cvv|cvc|code|passcode)$CODE_GAP[0-9]{3,8}$B", RegexOption.IGNORE_CASE)

    /** An international phone number with spaces, dots or dashes (9+ digits). */
    private val PHONE = Regex("\\+[0-9]{1,3}(?:[ .\\-]{1,2}\\(?[0-9]{2,4}\\)?){2,5}")

    private fun phoneSpans(text: String): List<IntRange> =
        PHONE.findAll(text).filter { m -> m.value.count { it in '0'..'9' } >= 9 }.map { it.range }.toList()

    private val SPELLED_PASSWORD = Regex("p[a@4][s5$]{2}w[o0]rd|passwd", RegexOption.IGNORE_CASE)
    private val DECORATION = Regex("[0-9@$]")
    private val LETTER = Regex("\\p{L}")
    private val NUMBER = Regex("\\p{N}")
    private val SYMBOL = Regex("[^\\p{L}\\p{N}\\-_.~/:]")

    /** D45: one token of 8+ characters with a letter, a digit and a symbol (not `- _ . ~ / :`). */
    fun isPasswordLikeToken(token: String): Boolean =
        token.codePointCount(0, token.length) >= 8 && LETTER.containsMatchIn(token) && NUMBER.containsMatchIn(token) && SYMBOL.containsMatchIn(token)

    /** One whitespace-free token that is a secret by itself (D45 rules 2-4). */
    fun isSecretToken(token: String): Boolean {
        if (token.isEmpty()) return false
        if (STRONG_TOKENS.any { it.containsMatchIn(token) }) return true
        if (SPELLED_PASSWORD.containsMatchIn(token) && DECORATION.containsMatchIn(token)) return true
        return isPasswordLikeToken(token)
    }

    /**
     * A route segment or screen name that carries a secret: a card in any
     * spelling, a named code, a phone number, or a token that is a secret by
     * itself. Plain words (`password`, `Reset password`, `Step 2: Payment`)
     * are kept. Decoded by the caller.
     */
    fun isSecretSegment(seg: String): Boolean {
        val s = collapseSpaces(seg)
        if (s.isEmpty()) return false
        if (hasCardNumber(s)) return true
        if (NAMED_CODE.containsMatchIn(s) || phoneSpans(s).isNotEmpty()) return true
        return s.split(' ').any(::isSecretToken)
    }

    // ------------------------------------------------------------ free text

    /** Whitespace except a line feed (JavaScript `[^\S\n]`). */
    private const val NLWS = "[$WS&&[^\\n]]"

    /** The backend Redactor's text rules (`src/agents/redaction.ts`, D57 c). */
    // In an Authorization header any value after the scheme is the credential, in any casing and code spelling:
    // `Authorization: Bearer x`, `{\"Authorization\":\"Bearer x\"}`, `addHeader("Authorization", "Bearer x")`,
    // `Authorization => …`, `-> …`, a tab or no separator; any scheme word. (?i) is ASCII-only, as JavaScript's `i`.
    // D60: before a closing quote, a quote right after a mark opens the next value (`api_key='v'`), so it does not
    // close. JavaScript's unbounded lookbehind is bounded here by the 256-character quoted text.
    private const val NOT_OPENER = "(?<![:=>\uFF1A\uFF1D][$WS\\p{Cf}]{0,256})"

    /** D60, fail closed: a token ending in `=` takes a closed quoted string that follows (`Bearer abcpin='4821'`). */
    private const val QUOTE_TAIL = "((?<==)[$WS\\p{Cf}]*(?:\\\\\"[^\"\\n]{0,256}?$NOT_OPENER\\\\\"|\\\\'[^'\\n]{0,256}?$NOT_OPENER\\\\'|" +
        "\"[^\"\\n]{0,256}$NOT_OPENER\"|'[^'\\n]{0,256}$NOT_OPENER'))?"

    // D68 a: the precheck word lists are the source of the rules they guard (each is a literal that every match of its
    // rule contains), so a list cannot drift from its rule; ExperienceD68GatesTest checks the derivation.
    /**
     * A card number has [MIN_CARD_DIGITS]–[MAX_CARD_DIGITS] digits (backend `Redactor`). Every card rule and the card
     * precheck read these, so the precheck cannot skip a card its rule would take (EA-34b R-2).
     */
    internal const val MIN_CARD_DIGITS = 13
    internal const val MAX_CARD_DIGITS = 19

    /** The auth scheme words of [AUTH_SCHEME], case-insensitive. */
    private val SCHEME_WORDS = arrayOf("bearer", "basic", "token", "digest", "apikey")

    /** The name in every [AUTH_CONTEXT] match, case-insensitive. */
    private const val AUTH_WORD = "authorization"

    /** The start of every [JWT] match. */
    private const val JWT_LEAD = "eyJ"

    /**
     * The known key formats of [KNOWN_KEYS] as (literal prefix, rest of the pattern): each alternative is the prefix
     * followed by the rest, so a key can only match where one of [KEY_PREFIXES] occurs (case-sensitive).
     */
    internal val KNOWN_KEY_FORMS: List<Pair<String, String>> = listOf(
        "bc" to "(?:[isawpvt]|pd)_[A-Za-z0-9_-]{20,}",
        "bcsdk" to "\\.v[0-9]+\\.[A-Za-z0-9_-]{20,}",
        "gh" to "[pousr]_[A-Za-z0-9]{20,}",
        "github_pat_" to "[A-Za-z0-9_]{20,}",
        "xox" to "[abprs]-[A-Za-z0-9-]{10,}",
        "AKIA" to "[0-9A-Z]{16}",
        "sk-" to "[A-Za-z0-9_-]{20,}",
        "sk_" to "(?:live|test)_[A-Za-z0-9]{8,}",
        "rk_" to "(?:live|test)_[A-Za-z0-9]{8,}",
        "pk_" to "(?:live|test)_[A-Za-z0-9]{8,}",
        "whsec_" to "[A-Za-z0-9]{10,}",
        "AIza" to "[0-9A-Za-z_-]{30,}",
    )
    /** [words] without those that contain another (`bcsdk` holds `bc`): a text with any of [words] holds one of these. */
    private fun minimalWords(words: List<String>): Array<String> =
        words.distinct().let { all -> all.filter { p -> all.none { q -> q != p && p.contains(q) } } }.toTypedArray()

    /** The precheck for [KNOWN_KEYS]: the form prefixes, minimal. */
    internal val KEY_PREFIXES: Array<String> = minimalWords(KNOWN_KEY_FORMS.map { it.first })

    /** The secret words of [NAMED_SECRET], case-insensitive. */
    internal val NAMED_SECRET_WORDS = arrayOf("secret", "passwd", "password", "passcode", "token", "apikey", "api_key", "privatekey")

    /** The code words of [CODE_PAIR], case-insensitive. */
    internal val CODE_WORDS = arrayOf("otp", "pin", "cvv", "cvc", "code", "passcode")

    /** The prechecks for [NAMED_SECRET] and [CODE_PAIR]: their words, minimal (`passcode` holds `code`). */
    internal val NAMED_SECRET_NEEDS: Array<String> = minimalWords(NAMED_SECRET_WORDS.toList())
    internal val CODE_NEEDS: Array<String> = minimalWords(CODE_WORDS.toList())

    /**
     * The prechecks of [AUTH_SCHEME], [AUTH_CONTEXT] and [JWT] (EA-20m, QA EA-35 R-A1). Every gate reads one of these
     * lists, and ExperienceD68GatesTest parses each compiled rule: each rule alternative must hold a precheck entry,
     * each entry must be one of the rule's (the list is exactly the minimal rule words), and the words are the backend's.
     */
    internal val SCHEME_NEEDS: Array<String> = minimalWords(SCHEME_WORDS.toList())
    internal val CONTEXT_NEEDS: Array<String> = arrayOf(AUTH_WORD)
    internal val JWT_NEEDS: Array<String> = arrayOf(JWT_LEAD)

    /** Tests only (D68 a differential): false runs every rule without its precheck. */
    @Volatile
    internal var prechecksForTest = true

    // The backend's rules use the `giu` flags: Kotlin's IGNORE_CASE adds UNICODE_CASE, as JavaScript's `iu` does.
    /**
     * D73 d: `["'\\\]]*` and `["'\\\[]*` both take quotes and `\\`, so after a name a quote run that leads to no value
     * was split every way (quadratic). Every [AUTH_CONTEXT] match has, after the name, only [CONTEXT_GAP] units and
     * then a value or scheme lead (`=` is excluded by the value guard), so this lookahead fails only at starts where
     * the rule cannot match and changes no match or group.
     */
    private const val CONTEXT_GAP = "[\"'\\\\\\[\\]:=,>$WS-]"
    /**
     * EA-20n (QA EA-36b B-A1): with a value lead present the rule could still fail later (`Bearer` alone, `==x`,
     * `REDACTED]`), and then the regex split the quote run between `["'\\\]]*` and `["'\\\[]*` every way (quadratic).
     * The quote run after the name is now possessive. After a shorter run no space or separator can follow (the next
     * unit is a quote, `\\` or `]`), and the second quote class either reaches an end the longest run already tried (no
     * `]` between) or stops on a quote, `\\`, `[` or `]`. What follows the head must start with a scheme letter or a
     * value unit `[A-Za-z0-9._~+/=-]`, which none of these is, so a shorter run never matched. The rest of the head is unchanged, so matches and groups are the old rule's (`AUTH_CONTEXT_EA20M` and
     * `AUTH_CONTEXT` in [d72eRulesForTest]).
     */
    private val AUTH_CONTEXT = Regex(
        "$B(?=(?:proxy-)?$AUTH_WORD$CONTEXT_GAP*[A-Za-z0-9._~+/-])((?:proxy-)?$AUTH_WORD[\"'\\\\\\]]*+[$WS]*(?:(?:[:=,]|=>|->)[$WS]*)?[\"'\\\\\\[]*)(?!REDACTED\\])" +
            "(?:([A-Za-z][A-Za-z0-9-]*)[$WS]+)?(?!REDACTED\\]|=|(?:bearer|basic|token|digest|apikey|(?:proxy-)?authorization)$B)([A-Za-z0-9._~+/=-]+[^$WS\"'&,;}]*)$QUOTE_TAIL",
        RegexOption.IGNORE_CASE,
    )
    private val CONTEXT_SEPARATOR = Regex("[:=,>]")
    private val KNOWN_SCHEME = Regex("(?i)^(?:bearer|basic|token|digest|apikey|negotiate|ntlm|dpop|hawk)$")
    private val KNOWN_SCHEME_PREFIX = Regex("(?i)^(?:bearer|basic|token|digest|apikey|negotiate|ntlm|dpop|hawk)$B")
    private val MARKER_AHEAD = Regex("^[$WS]+\\[REDACTED\\]")

    // Authorization schemes in any casing (D57 b), only before a token-shaped value (D53 e).
    private val AUTH_SCHEME = Regex("$B(${SCHEME_WORDS.joinToString("|")})[$WS]+([A-Za-z0-9._~+/=-]{8,})$QUOTE_TAIL", RegexOption.IGNORE_CASE)
    private val KEY_AFTER = Regex("^[$WS\\p{Cf}]*(?:->|[:=])")
    private val TAIL_QUOTES = Regex("^[$WS\\p{Cf}]*\\\\?[\"']|\\\\?[\"']$")
    private val PAIR_AT = Regex("([\"']?)([A-Za-z0-9_.-]{1,128})\\1[$WS\\p{Cf}]{0,16}(?:->|[:=])").toPattern()
    private val TEXT_END_MARK = Regex("[:=>]\\p{Cf}*$")
    private val PAIR_QUOTE_AHEAD = Regex("^[$WS\\p{Cf}]*(\\\\?)([\"'])")
    private val PAIR_OPENER_BEFORE = Regex("[:=>\uFF1A\uFF1D][$WS\\p{Cf}]*$")

    /** The quoted tail is the key of the next pair (`… "Authorization": "v"`): a separator follows and it is a sensitive name. */
    private fun tailIsKey(quoted: String, after: String): Boolean {
        val inner = quoted.replace(TAIL_QUOTES, "")
        return KEY_AFTER.containsMatchIn(after) && SENSITIVE_TEXT_KEY.containsMatchIn(inner.replace(GLUED_DIGITS, ""))
    }

    /** D60 (Redactor): a sensitive name and `:`, `=` or `->` start exactly at [i] (bounded sticky match). */
    private fun pairAt(s: String, i: Int): Boolean {
        if (i >= s.length) return false
        val m = PAIR_AT.matcher(s).region(i, s.length).useTransparentBounds(true).useAnchoringBounds(false)
        if (!m.lookingAt()) return false
        // D62 a: the sensitive word must start the name or a word in it (`x_token`, `user.password`, `accessToken`).
        val name = m.group(2).replace(GLUED_DIGITS, "")
        return SENSITIVE_WORD_START.matcher(name).find() || SENSITIVE_CAMEL.matcher(name).find()
    }
    private val SENSITIVE_WORD_START = Pattern.compile(
        "(?:^|[_.-])(?:password|passwd|secret|token|api[_-]?key|authorization|cookie|session[_-]?id|private[_-]?key|credential)",
        Pattern.CASE_INSENSITIVE,
    )
    private val SENSITIVE_CAMEL = Pattern.compile("[a-z0-9](?:Password|Passwd|Secret|Token|Api[_-]?Key|Authorization|Cookie|Session[_-]?Id|Private[_-]?Key|Credential)")

    /** D60: where a value must end because a sensitive pair starts inside it, after a boundary run; else -1. */
    private fun pairBoundary(v: String): Int {
        var i = 0
        while (i < v.length) {
            if (boundaryAt(v, i) == 0) {
                i++
                continue
            }
            val j = boundaryRunEnd(v, i)
            if (pairAt(v, j)) return i
            i = j
        }
        return -1
    }

    private fun boundaryRunEnd(s: String, from: Int): Int {
        var j = from
        while (j < s.length) {
            val w = boundaryAt(s, j)
            if (w == 0) break
            j += w
        }
        return j
    }

    private val ONLY_SEPARATOR_MARKS = Regex("^[:=>]+$")

    /**
     * Redactor `scanValue`: the end of a value from [from] (up to the closing [q2] when quoted), stopping (D60) at a
     * boundary run before a sensitive pair. At the very start of a value ([first]) a run of only `: = >` belongs to the
     * separator (`access_token::x`), not a boundary. Linear: one bounded sticky test per run.
     */
    private fun scanValue(s: String, from: Int, q2: String, first: Boolean): Pair<Int, Boolean> {
        var end = from
        while (end < s.length && isPairValueChar(s[end]) && !(q2.length > 1 && s.startsWith(q2, end))) {
            if (q2.isNotEmpty() || boundaryAt(s, end) == 0) {
                end++
                continue
            }
            val j = boundaryRunEnd(s, end)
            if (pairAt(s, j) && !(first && end == from && ONLY_SEPARATOR_MARKS.matches(s.substring(end, j)))) return end to true
            end = j
        }
        return end to false
    }

    /** Redactor `VALUE_CHAR` (`[^\s"'&,;}]`, no Unicode flag). */
    private fun isPairValueChar(c: Char): Boolean = !(isJsSpace(c) || c in "\"'&,;}")
    private val TOKEN_SHAPE = Regex("[0-9+/=_-]|[a-z][A-Z]")

    /** A token-shaped auth value (D53 e, tested case-sensitively): 8+ characters with a digit, `+/=_-`, a lower-then-upper pair, or 20+. */
    fun tokenShaped(v: String): Boolean = v.length >= 8 && (TOKEN_SHAPE.containsMatchIn(v) || v.length >= 20)

    private val JWT = Regex("$B$JWT_LEAD[A-Za-z0-9_-]{5,}\\.[A-Za-z0-9_-]{5,}\\.[A-Za-z0-9_-]{5,}")
    internal val KNOWN_KEYS = Regex("$B(?:${KNOWN_KEY_FORMS.joinToString("|") { it.first + it.second }})$B")
    private val URL_USERINFO = Regex("$B([a-z][a-z0-9+.-]{0,31}://)[^$WS/@:]+:[^$WS/@]+@", RegexOption.IGNORE_CASE)
    private val SENSITIVE_TEXT_KEY = Regex("password|passwd|secret|token|api[_-]?key|authorization|cookie|session[_-]?id|private[_-]?key|credential", RegexOption.IGNORE_CASE)

    // The separator may be a run (`:=`, `==`, `===`, `=>`, `->`): the value starts after it.
    // D62: a key may be quoted with escaped quotes (`{\"token\": \"x\"}`); Cf may sit inside `=>` and `->`; the D62 b′
    // quote prefix may sit between the mark and the opening quote (kept in the output). `(?:\p{Cf}*[=>])*` is spelled
    // `(?:[=>\p{Cf}]*[=>])?` (the same strings, tried in the same order) so java.util.regex does not recurse per repetition.
    private const val PAIR_PUNCT = "[^A-Za-z0-9_$WS\\p{Cf}\"'\\\\,;&]"
    private const val PAIR_MARK = "(?:-\\p{Cf}*>|[:=](?:[=>\\p{Cf}]*[=>])?)"
    private val PAIR = Regex(
        "((?:\\\\?[\"'])?)([A-Za-z0-9_.-]{1,128})\\1([$WS\\p{Cf}]*$PAIR_MARK[$WS\\p{Cf}]*)" +
            "((?:$PAIR_PUNCT{1,3}|$PAIR_PUNCT{0,2}[rubfRUBF])(?=\\\\?[\"']))?((?:\\\\?[\"'])?)(?=[^$WS\\p{Cf}\"'&,;}=>])",
    )

    /**
     * D68 b: [PAIR] found without trying it at starts where it cannot match. A match needs, after its 1–128 name
     * characters `[A-Za-z0-9_.-]` (and the closing quote when it opened with one), a whitespace/Cf run and a mark (`:`,
     * `=` or `-`, Cf, `>`). Inside a name run only a `-` that starts `->` can follow a shorter name, so a start is
     * tried only when such a `-` lies within its 128 characters or the run ends within them before a mark. Without
     * this, every start in a long `_`/`.`/`-` run backed off 128 times. The match found is [PAIR]'s: the regex is
     * applied, anchored, at the first start that passes.
     *
     * D72 e: the mark run `[=>\p{Cf}]*[=>]` and the punctuation before a quote both take `=`/`>`, and the final
     * lookahead takes neither, so a name before a long `=` run that leads to no value backed off over the whole run at
     * each of up to 128 starts. After the name everything the regex consumes is in [tailChar], and it then needs a
     * [valueLead] character, so a start is also tried only when such a character follows the name within a run of
     * [tailChar]s after the mark's first unit ([valueAhead]).
     *
     * EA-20p (QA EA-36h R-36h-A1): a start without a quote takes an empty group 1, and a name inside a run can end only
     * before the run's last `-` when that `-` starts `->` (any other name unit is followed by a name unit, which no mark
     * starts with) or at the run's end. What [PAIR] needs after the name depends only on where the name ends, not on
     * where it starts. So when [PAIR] fails at such a start, each of those two ends it could reach fails for every
     * other start in the run too; they are noted ([deadArrow], [deadWhole]) and not tried again. Before, each start of
     * a chained name (`Proxy-Authorization-Proxy-Authorization->`, up to 128) rescanned the space run after the mark.
     */
    private class PairStarts(private val s: String) {
        private val n = s.length
        private var runEnd: IntArray? = null
        private var nextArrow: IntArray? = null
        private val skipMemo = IntArray(n + 1)

        /** EA-20p: indexed by a name run's end, [PAIR] failed with the name ending before the run's last `-` (`->`). */
        private val deadArrow = BooleanArray(n + 1)

        /** EA-20p: indexed by a name run's end, [PAIR] failed with the name ending at the run's end. */
        private val deadWhole = BooleanArray(n + 1)

        private fun isName(c: Char) = c in 'a'..'z' || c in 'A'..'Z' || c in '0'..'9' || c == '_' || c == '.' || c == '-'

        private fun isFormatAt(i: Int) = Character.getType(s.codePointAt(i)) == Character.FORMAT.toInt()

        /** The end of the whitespace/Cf run at [p] (`[WS\p{Cf}]*`). */
        private fun skip(p: Int): Int {
            if (p >= n) return n
            if (skipMemo[p] != 0) return skipMemo[p] - 1
            var e = p
            while (e < n && (isJsSpace(s[e]) || isFormatAt(e))) e += Character.charCount(s.codePointAt(e))
            var q = p
            while (q < e) {
                skipMemo[q] = e + 1
                q += Character.charCount(s.codePointAt(q))
            }
            return e
        }

        /** A `-`, Cf run, `>` at [p] (the `->` mark). */
        private fun arrowAt(p: Int): Boolean {
            if (p >= n || s[p] != '-') return false
            var e = p + 1
            while (e < n && isFormatAt(e)) e += Character.charCount(s.codePointAt(e))
            return e < n && s[e] == '>'
        }

        /** A mark can start at [p] after the whitespace/Cf run there. */
        private fun markAfter(p: Int): Boolean {
            val q = skip(p)
            return q < n && (s[q] == ':' || s[q] == '=' || arrowAt(q))
        }

        /**
         * A unit [PAIR] may consume between the name and the value: `[WS\p{Cf}]`, the marks, [PAIR_PUNCT] (every
         * character but ASCII letters, digits, `_`, whitespace, Cf, quotes, `\\`, `,`, `;` and `&`), the `rubf`
         * prefixes, quotes and `\\`. Every non-ASCII unit is one (whitespace, Cf or [PAIR_PUNCT]).
         */
        private fun tailChar(c: Char): Boolean {
            if (c.code >= 0x80) return true
            if (c in "rubfRUBF") return true
            if (c in 'a'..'z' || c in 'A'..'Z' || c in '0'..'9' || c == '_') return false
            return c != ',' && c != ';' && c != '&'
        }

        /** The final lookahead `[^WS\p{Cf}"'&,;}=>]` at the code point [cp]. */
        private fun valueLead(cp: Int): Boolean {
            if (cp < 0x10000 && isJsSpace(cp.toChar())) return false
            if (Character.getType(cp) == Character.FORMAT.toInt()) return false
            return cp != '"'.code && cp != '\''.code && cp != '&'.code && cp != ','.code && cp != ';'.code && cp != '}'.code &&
                cp != '='.code && cp != '>'.code
        }

        private var ahead: BooleanArray? = null

        /**
         * True when, after the whitespace/Cf run at [p] and the first unit of the mark there, a [valueLead] code point
         * follows with only [tailChar]s before it (the mark's first unit is consumed, so it is never the value).
         */
        private fun valueAhead(p: Int): Boolean {
            val q = skip(p)
            return q < n && ahead!![q + 1]
        }

        private fun prepare() {
            val v = BooleanArray(n + 1)
            var q = n
            while (q > 0) {
                val cp = s.codePointBefore(q)
                val w = Character.charCount(cp)
                val at = q - w
                v[at] = valueLead(cp) || (tailChar(s[at]) && v[q])
                if (w == 2) v[at + 1] = v[at]
                q = at
            }
            ahead = v
            val r = IntArray(n + 1)
            r[n] = n
            for (i in n - 1 downTo 0) r[i] = if (isName(s[i])) r[i + 1] else i
            val a = IntArray(n + 2)
            a[n] = n + 1
            a[n + 1] = n + 1
            for (i in n - 1 downTo 0) a[i] = if (s[i] == '-' && arrowAt(i)) i else a[i + 1]
            runEnd = r
            nextArrow = a
        }

        private fun maybeAt(i: Int): Boolean {
            val r = runEnd!!
            var start = i
            var quote = ""
            if (s[i] == '"' || s[i] == '\'') {
                quote = s[i].toString()
            } else if (s[i] == '\\' && i + 1 < n && (s[i + 1] == '"' || s[i + 1] == '\'')) {
                quote = s.substring(i, i + 2)
            }
            start += quote.length
            if (start >= n || !isName(s[start])) return false
            val end = r[start]
            val limit = minOf(end, start + 128)
            if (quote.isNotEmpty()) {
                // The closing quote must follow the whole name, so the run must end within 128 characters.
                return end == limit && s.startsWith(quote, end) && markAfter(end + quote.length) && valueAhead(end + quote.length)
            }
            // A shorter name followed by `->` inside the run (at most 128 characters in), or the whole run (when it
            // is at most 128 long) followed by a mark.
            val arrow = nextArrow!![start + 1]
            if ((if (limit < end) arrow <= limit else arrow < end) && !deadArrow[end]) return true
            return end == limit && !deadWhole[end] && markAfter(end) && valueAhead(end)
        }

        /** EA-20p: [PAIR] failed at [i]; for a start without a quote, note the name ends it could reach. */
        private fun noteFailed(i: Int) {
            if (!isName(s[i])) return
            val end = runEnd!![i]
            if (end - 1 > i && end - 1 - i <= 128 && arrowAt(end - 1)) deadArrow[end] = true
            if (end - i <= 128) deadWhole[end] = true
        }

        /** The first [PAIR] match at or after [from] (as `PAIR.find(s, from)`). */
        fun find(from: Int): MatchResult? {
            if (runEnd == null) prepare()
            var i = from
            while (i < n) {
                if (maybeAt(i)) {
                    PAIR.matchAt(s, i)?.let { return it }
                    noteFailed(i)
                }
                i++
            }
            return null
        }
    }

    /** A spaced mark, then a quoted string (with D62 b′ openers) or an unquoted token: the value of a glued key. */
    private val NEXT_VALUE = Pattern.compile(
        "[$WS\\p{Cf}]{1,16}$PAIR_MARK[$WS\\p{Cf}]{0,16}(?:(?:$PAIR_PUNCT{1,3}|$PAIR_PUNCT{0,2}[rubfRUBF])?(?:\"[^\"\\n]{0,256}\"|'[^'\\n]{0,256}')|[^$WS\"'&,;}]{1,256})",
    )
    /** A pair value made only of markers and punctuation (`[REDACTED]/[REDACTED]`) is kept and not counted (D58). */
    private val MARKER_ONLY_VALUE = Regex("^[^\\p{L}\\p{N}]*(?:(?:\\[REDACTED\\]|:redacted)[^\\p{L}\\p{N}]*)+$")
    private val SPACED_CARD = Regex("$B[0-9](?:[ -]?[0-9]){${MIN_CARD_DIGITS - 1},${MAX_CARD_DIGITS - 1}}$B")

    /** The backend's extra free-text rules. */
    private val EMAIL = Regex("$B[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,}$B")
    private val NAMED_SECRET = Regex("$B[A-Za-z0-9_-]*(?:${NAMED_SECRET_WORDS.joinToString("|")})[-_:=][A-Za-z0-9_-]{3,}$B", RegexOption.IGNORE_CASE)
    private val CODE_PAIR = Regex("$B(${CODE_WORDS.joinToString("|")})((?:[$WS]+(?:is|was|are))?$CODE_GAP)[0-9]{3,8}$B", RegexOption.IGNORE_CASE)

    private val EMAIL_AT = EMAIL.toPattern()
    private val NAMED_SECRET_AT = NAMED_SECRET.toPattern()
    private fun isAsciiWord(ch: Char): Boolean = ch in 'A'..'Z' || ch in 'a'..'z' || ch in '0'..'9' || ch == '_'
    private fun isEmailRunChar(ch: Char): Boolean = isAsciiWord(ch) || ch == '.' || ch == '%' || ch == '+' || ch == '-'
    private fun isSecretRunChar(ch: Char): Boolean = isAsciiWord(ch) || ch == '-'

    /** Backend `replaceByRun`: [re] is tried with a sticky match at the first word boundary of each [run] run only. */
    private fun replaceByRun(s: String, re: Pattern, run: (Char) -> Boolean, c: Count): String {
        val m = re.matcher(s).useTransparentBounds(true).useAnchoringBounds(false)
        val sb = StringBuilder()
        var changed = false
        var last = 0
        var i = 0
        while (i < s.length) {
            if (!run(s[i]) || (i > 0 && isAsciiWord(s[i - 1])) == isAsciiWord(s[i])) {
                i++
                continue
            }
            m.region(i, s.length)
            if (m.lookingAt() && m.end() > i) {
                sb.append(s, last, i).append(REDACTED)
                c.n++
                changed = true
                i = m.end()
                last = i
                continue
            }
            while (i < s.length && run(s[i])) i++
        }
        return if (changed) sb.append(s, last, s.length).toString() else s
    }

    /** Text tokens end at whitespace and at `/` (D56 c: `…/otp-482913` is judged as `otp-482913`). */
    private val TOKEN = Regex("[^$WS\\u200b/]+")
    private val PERCENT = Regex("%[0-9a-fA-F]{2}")
    private val MERGE_MARKERS = Regex("(?:\\[REDACTED\\]){2,}")
    private val CLOSING_QUOTE = Regex("^\\\\?[\"']")

    /** Adjacent `[REDACTED]` markers are one (they would read as a new value next time). */
    fun mergeMarkers(text: String): String = if (text.contains("$REDACTED$REDACTED")) text.replace(MERGE_MARKERS, REDACTED) else text

    /** How many redactions a normalizer made (the backend's `ScrubCounter`). */
    class Count {
        var n = 0
    }

    // ---------------------------------------------------- D51/D56 b secret names

    private val SECRET_SUBSTRING_NAMES = listOf(
        "password", "passwd", "token", "secret", "apikey", "authorization", "cookie", "cardnumber",
        "creditcard", "privatekey", "sessionid", "credential", "accesskey", "clientsecret",
    )
    private val SECRET_EXACT_NAMES = setOf("pin", "pan", "otp", "ssn", "cvv", "cvc", "passcode", "iban", "jwt")
    private val SECRET_NAME_EXTRA = setOf("pwd", "pass", "code", "auth", "session", "sid", "card", "refresh", "access", "sig", "key")
    private val SECRET_NAME_PART = Regex("(?i)csrf|xsrf|signature")
    private val NAME_NORMALIZE = Regex("[${WS}_.-]")
    private val NAME_SPLIT = Regex("[-_.]")

    private fun isSensitiveName(name: String): Boolean {
        val k = name.lowercase().replace(NAME_NORMALIZE, "")
        if (k.isEmpty()) return false
        return k in SECRET_EXACT_NAMES || SECRET_SUBSTRING_NAMES.any { k.contains(it) }
    }

    /**
     * D51, D56 b: a secret name, whole or its last `-`/`_`/`.` part: the backend Redactor's sensitive keys, anything
     * containing csrf, xsrf or signature, or exactly pwd, pass, code, auth, session, sid, card, refresh, access, sig, key.
     */
    fun isSecretName(name: String): Boolean {
        val last = name.split(NAME_SPLIT).lastOrNull { it.isNotEmpty() } ?: ""
        return listOf(name, last).any { it.isNotEmpty() && (isSensitiveName(it) || it.lowercase() in SECRET_NAME_EXTRA || SECRET_NAME_PART.containsMatchIn(it)) }
    }

    fun isRedactionMarker(value: String): Boolean = value == REDACTED || value == ":redacted" || value == "REDACTED"

    // ---------------------------------------------------- D57 secrets by position

    /**
     * D57: a name (letters, digits, `_ . -`, soft hyphen), optional `[…]` index groups, then a separator run of 1-6
     * characters without letters or digits holding an assignment mark (`:` `=` `：` `＝` `->` `=>`).
     */
    // D58 c: an encoded `=` or `:` (`&#61;` `&#x3d;` `&equals;` `\u003d` `\x3d` `&#58;` `&#x3a;` `&colon;` `\u003a`) is one
    // separator unit and a mark. D58 a: default-ignorables (`\p{Cf}`, Java's Character.FORMAT: RLM, LRM, ZWSP, WJ, ALM,
    // BOM, …) may sit anywhere in the run and never count toward its 6 units.
    private const val ENCODED_MARK = "&#(?:61|[xX]3[dDaA]|58);|&(?:equals|colon);|\\\\u003[dDaA]|\\\\[xX]3[dD]"
    /**
     * The D57 pair head as one regex: the reference for [HeadScanner], which matches the same heads with the same groups
     * without backtracking over name-class runs (D68 b). Used only by the differential test.
     */
    internal val PAIR_HEAD_REFERENCE = Regex(
        "([\\p{L}\\p{N}_.\\-\\u00ad]{1,64})((?:\\[(?!REDACTED\\])[^\\]\\[$WS=:\uFF1A\uFF1D]{0,64}\\])*)" +
            "((?:\\p{Cf}*(?:->|=>|$ENCODED_MARK|(?!:redacted|:id$B)[^\\p{L}\\p{N}\\p{Cf}/>\\n\\[\\]])){1,6}\\p{Cf}*)",
    )

    /** One `[…]` index group of a pair head (deterministic: its class excludes both brackets). */
    private val INDEX_GROUP = Pattern.compile("\\[(?!REDACTED\\])[^\\]\\[$WS=:\uFF1A\uFF1D]{0,64}\\]")

    /** One separator unit of a pair head; none starts with a default-ignorable, so a `\p{Cf}` run before it is skipped whole. */
    private val HEAD_UNIT = Pattern.compile("->|=>|$ENCODED_MARK|(?!:redacted|:id$B)[^\\p{L}\\p{N}\\p{Cf}/>\\n\\[\\]]")

    /** Tests only: the first pair head at or after [from] as (start, name end, index end, end), or null. */
    internal fun pairHeadForTest(s: String, from: Int): IntArray? {
        val h = HeadScanner(s, true)
        val at = h.find(from)
        return if (at < 0) null else intArrayOf(at, h.nameEnd, h.indexEnd, h.end)
    }

    /**
     * Tests only (R-5): [pairHeadForTest] from every start, with one scanner whose memo is shared across the calls (as
     * in [redactSecretPairs]); starts in increasing or decreasing order, results by start.
     */
    internal fun pairHeadsSharedForTest(s: String, reverse: Boolean): List<List<Int>?> {
        val h = HeadScanner(s, true)
        val starts = if (reverse) (s.length downTo 0).toList() else (0..s.length).toList()
        val out = starts.map { from ->
            val at = h.find(from)
            if (at < 0) null else listOf(at, h.nameEnd, h.indexEnd, h.end)
        }
        return if (reverse) out.reversed() else out
    }

    /** Tests only: the [PAIR] match [PairStarts] finds at or after [from] (range and groups), and the regex's. */
    internal fun pairMatchForTest(s: String, from: Int, reference: Boolean): List<Any?>? {
        val m = (if (reference) PAIR.find(s, from) else PairStarts(s).find(from)) ?: return null
        return listOf(m.range) + m.groupValues
    }

    /**
     * Tests only (EA-20p, called by reflection so the public API is unchanged): the [PAIR] match from every start with
     * one [PairStarts] (its noted ends shared across the calls, as in [pairs]), starts in increasing or decreasing
     * order, results by start: range and group ranges.
     */
    @Suppress("unused")
    private fun pairMatchesSharedForTest(s: String, reverse: Boolean, reference: Boolean): List<List<IntRange?>?> {
        val p = PairStarts(s)
        val starts = if (reverse) (s.length downTo 0).toList() else (0..s.length).toList()
        val out = starts.map { from ->
            val m = if (reference) PAIR.find(s, from) else p.find(from)
            m?.let { listOf(it.range) + it.groups.map { g -> g?.range } }
        }
        return if (reverse) out.reversed() else out
    }

    /** Tests only: [PAIR_HEAD_REFERENCE] as the same tuple. */
    internal fun pairHeadReferenceForTest(s: String, from: Int): IntArray? {
        val m = PAIR_HEAD_REFERENCE.find(s, from) ?: return null
        val nameEnd = m.groups[1]!!.range.last + 1
        val indexEnd = nameEnd + m.groupValues[2].length
        return intArrayOf(m.range.first, nameEnd, indexEnd, m.range.last + 1)
    }

    private fun isHeadNameCp(cp: Int): Boolean {
        if (cp == '_'.code || cp == '.'.code || cp == '-'.code || cp == 0xAD) return true
        return when (Character.getType(cp)) {
            Character.UPPERCASE_LETTER.toInt(), Character.LOWERCASE_LETTER.toInt(), Character.TITLECASE_LETTER.toInt(),
            Character.MODIFIER_LETTER.toInt(), Character.OTHER_LETTER.toInt(),
            Character.DECIMAL_DIGIT_NUMBER.toInt(), Character.LETTER_NUMBER.toInt(), Character.OTHER_NUMBER.toInt(),
            -> true
            else -> false
        }
    }

    /**
     * D68 b: the pair head [PAIR_HEAD_REFERENCE] matched without backtracking. The regex tries every name length (1–64
     * code points, longest first), then the index groups (most first), then 1–6 separator units, each after a `\p{Cf}`
     * run. No unit starts with a default-ignorable, so where a run of them ends is all that decides a unit; that end
     * is found once per run ([memo]) instead of once per name length and start, which made U+00AD runs superlinear.
     * What follows a name (index groups, then the separator run) depends only on where the name ends, so with [memo]
     * it is tried once per position, as is the name class of each code point: inside a name run longer than 64 each
     * start then costs array reads, not a regex per name length (EA-34b R-5).
     * The first head found and its groups are the regex's: [at] gives the anchored match, [find] the leftmost one.
     */
    private class HeadScanner(private val s: String, private val memo: Boolean) {
        private val n = s.length
        private val cfMemo = if (memo) IntArray(n + 1) else null
        /** Per position: 0 unknown, -1 not a name code point, else the position after it. */
        private val nameMemo = if (memo) IntArray(n + 1) else null
        /** Per name end: 0 unknown, -1 no head ends after it, else the head end + 1 (and [tailIndexMemo] its index end). */
        private val tailMemo = if (memo) IntArray(n + 1) else null
        private val tailIndexMemo = if (memo) IntArray(n + 1) else null
        private val ends = IntArray(65)
        private val cfAt = IntArray(65)
        private var unitM: java.util.regex.Matcher? = null
        private var indexM: java.util.regex.Matcher? = null
        private var unitPos = -1
        private var unitRes = -1
        private val chain = ArrayList<Int>()
        var nameEnd = 0
            private set
        var indexEnd = 0
            private set
        var end = 0
            private set

        private fun cfSkip(p: Int): Int {
            val m = cfMemo
            if (m != null && p < n && m[p] != 0) return m[p] - 1
            var e = p
            while (e < n) {
                val cp = s.codePointAt(e)
                if (Character.getType(cp) != Character.FORMAT.toInt()) break
                e += Character.charCount(cp)
            }
            if (m != null) {
                var q = p
                while (q < e) {
                    m[q] = e + 1
                    q += Character.charCount(s.codePointAt(q))
                }
            }
            return e
        }

        private fun unitEnd(q: Int): Int {
            if (q == unitPos) return unitRes
            val m = unitM ?: HEAD_UNIT.matcher(s).useTransparentBounds(true).useAnchoringBounds(false).also { unitM = it }
            val r = if (q < n && m.region(q, n).lookingAt()) m.end() else -1
            unitPos = q
            unitRes = r
            return r
        }

        /** The end of the separator run whose first unit is tried at [firstUnit] (after the Cf run), or -1. */
        private fun runEnd(firstUnit: Int): Int {
            var pos = unitEnd(firstUnit)
            if (pos < 0) return -1
            var reps = 1
            while (reps < 6) {
                val u = unitEnd(cfSkip(pos))
                if (u < 0) break
                pos = u
                reps++
            }
            return cfSkip(pos)
        }

        /** The position after the name code point at [p] (< n), or -1. */
        private fun nameStep(p: Int): Int {
            val m = nameMemo
            if (m != null && m[p] != 0) return m[p]
            val cp = s.codePointAt(p)
            val r = if (isHeadNameCp(cp)) p + Character.charCount(cp) else -1
            if (m != null) m[p] = r
            return r
        }

        /**
         * True when a head ends after a name that ends at [pe] (the index groups, most first, then the separator run;
         * [cf] is where the Cf run at [pe] ends, or -1 to find it); sets [indexEnd] and [end]. It depends on [pe] only.
         */
        private fun tail(pe: Int, cf: Int): Boolean {
            val t = tailMemo
            if (t != null && t[pe] != 0) {
                if (t[pe] < 0) return false
                indexEnd = tailIndexMemo!![pe]
                end = t[pe] - 1
                return true
            }
            chain.clear()
            chain.add(pe)
            if (pe < n && s[pe] == '[') {
                val m = indexM ?: INDEX_GROUP.matcher(s).useTransparentBounds(true).useAnchoringBounds(false).also { indexM = it }
                var q = pe
                while (q < n && s[q] == '[' && m.region(q, n).lookingAt()) {
                    q = m.end()
                    chain.add(q)
                }
            }
            for (g in chain.size - 1 downTo 0) {
                val q = chain[g]
                val r = runEnd(if (g == 0) (if (cf >= 0) cf else cfSkip(pe)) else cfSkip(q))
                if (r >= 0) {
                    indexEnd = q
                    end = r
                    if (t != null) {
                        t[pe] = r + 1
                        tailIndexMemo!![pe] = q
                    }
                    return true
                }
            }
            if (t != null) t[pe] = -1
            return false
        }

        /** True when a pair head starts exactly at [i]; its group ends are then in [nameEnd], [indexEnd] and [end]. */
        fun at(i: Int): Boolean {
            if (i >= n) return false
            var k = 0
            var p = i
            while (k < 64 && p < n) {
                p = nameStep(p)
                if (p < 0) break
                k++
                ends[k] = p
            }
            if (k == 0) return false
            if (!memo) {
                // Where the Cf run after each name length ends: a name character after it that is Cf (U+00AD) continues
                // the run (the memoized cfSkip gives the same ends).
                cfAt[k] = cfSkip(ends[k])
                for (l in k - 1 downTo 1) {
                    cfAt[l] = if (Character.getType(s.codePointAt(ends[l])) == Character.FORMAT.toInt()) cfAt[l + 1] else ends[l]
                }
            }
            for (l in k downTo 1) {
                if (tail(ends[l], if (memo) -1 else cfAt[l])) {
                    nameEnd = ends[l]
                    return true
                }
            }
            return false
        }

        /** The leftmost start of a pair head at or after [from], or -1 (as `Regex.find`). */
        fun find(from: Int): Int {
            var i = from
            while (i < n) {
                if (at(i)) return i
                i++
            }
            return -1
        }
    }
    private val MARK = Regex("=>|->|$ENCODED_MARK|[:=\uFF1A\uFF1D]")
    private val PAIR_SEPARATOR = Regex("[=:\uFF1A\uFF1D>&\\\\]")
    private val GLUED_DIGITS = Regex("[-_]?\\p{Nd}+$")
    private val SEMANTIC_PREFIX = Regex("^(?:testid|bc|action|key|id|type|role)$")
    private val ONLY_MARKER = Regex("^[^\\p{L}\\p{N}]*(?:(?::redacted|\\[REDACTED\\]|REDACTED)[^\\p{L}\\p{N}]*)*$")
    private val INDEX_PART = Regex("[^\\[\\]]+")
    // D58 a: spaces and default-ignorables before a value are never the value; a Cf never ends a token.
    // Character classes, not `(?:a|b)*`: java.util.regex recurses once per repetition of a group (D62 g).
    private const val NLWS_CF = "[$WS\\p{Cf}&&[^\\n]]"
    private val VALUE_LEAD = Regex("^$NLWS_CF*")
    private val ESCAPED_QUOTE_LEAD = Regex("^\\\\(?=[\"'])")
    private val ELEMENT_SLASH_LEAD = Regex("^$NLWS_CF*/")
    private val AUTHORIZATION_NAME = Regex("(?i)authorization")
    // In element keys a `>` that is part of a `=>` or `->` mark does not end the value (D60).
    private val ELEMENT_VALUE_END = Regex("/|(?<![=-])>")
    /** A token that ends in a mark, possibly encoded, then only default-ignorables (`xtoken=`, `xpwd:\u200f`). */
    private val END_MARK = Regex("(?:=>|->|$ENCODED_MARK|[:=\uFF1A\uFF1D])\\p{Cf}*$")
    private val QUOTE_AHEAD = Regex("^$NLWS_CF*(\\\\?)([\"'])")
    private val OPENER_BEFORE = Regex("[:=>\uFF1A\uFF1D][$WS\\p{Cf}]*$")
    private val SEPARATOR_AFTER = Regex("^[$WS\\p{Cf}]*(?:=>|->|[:=\uFF1A\uFF1D])")

    private fun isFormat(c: Char): Boolean = Character.getType(c) == Character.FORMAT.toInt()
    private fun isJsSpace(c: Char): Boolean = c in '\t'..'\r' || c == ' ' || c == '\u00a0' || c == '\u1680' || c in '\u2000'..'\u200a' ||
        c == '\u2028' || c == '\u2029' || c == '\u202f' || c == '\u205f' || c == '\u3000' || c == '\ufeff'

    /** D58 a: a text value character (a default-ignorable never ends a value), per UTF-16 unit as in JavaScript. */
    private fun isValueChar(c: Char): Boolean = isFormat(c) || !(isJsSpace(c) || c in ",;&)]}\"'")

    /**
     * D60 and D62 h: the length (1 or 2 UTF-16 units) of the boundary character at [i] (`/ = : > ; | + # ?`, tab, or a
     * default-ignorable by code point, so an astral one such as U+1D173 or U+E0001 counts), or 0.
     */
    fun boundaryAt(s: String, i: Int): Int {
        if (i >= s.length) return 0
        val c = s[i]
        if (c == '/' || c == '=' || c == ':' || c == '>' || c == ';' || c == '|' || c == '+' || c == '#' || c == '?' || c == '\t') return 1
        val cp = s.codePointAt(i)
        return if (Character.getType(cp) == Character.FORMAT.toInt()) Character.charCount(cp) else 0
    }

    /** The end of the last mark in a separator run, or -1. */
    /** Tests only (D73 d): [redactSecretPairs] without the no-mark cache (the reference). */
    @Volatile
    internal var secretPairsNoMarkCacheForTest = true

    private fun markEnd(run: String): Int {
        var end = -1
        for (k in MARK.findAll(run)) end = k.range.last + 1
        return end
    }

    /** A pair head whose name or an index-group name is a secret name (D58 h digits stripped). */
    private fun secretHead(name: String, index: String): Boolean =
        isSecretName(cleanName(name)) || INDEX_PART.findAll(index).any { isSecretName(cleanName(it.value)) }

    /** D60: a secret name and a separator run holding a mark start exactly at [i] (a bounded sticky match). */
    fun secretPairAt(s: String, i: Int): Boolean {
        if (i >= s.length) return false
        val h = HeadScanner(s, false)
        return h.at(i) && markEnd(s.substring(h.indexEnd, h.end)) >= 0 && secretHead(s.substring(i, h.nameEnd), s.substring(h.nameEnd, h.indexEnd))
    }

    /**
     * D60: the unquoted text value token at the start of [s]: up to whitespace or `, ; & ) ] } " '`, and never past a
     * run of `/ = : > ;` or default-ignorables that is followed by a secret pair. Returns the token and whether it was cut.
     */
    private fun valueToken(s: String, from: Int = 0): Pair<String, Boolean> {
        var i = from
        while (i < s.length && isValueChar(s[i])) {
            if (boundaryAt(s, i) == 0) {
                i++
                continue
            }
            var j = i
            while (j < s.length && isValueChar(s[j])) {
                val w = boundaryAt(s, j)
                if (w == 0) break
                j += w
            }
            if (secretPairAt(s, j)) return s.substring(from, i) to true
            i = j
        }
        return s.substring(from, i) to false
    }

    /** D62 a: a token that is, or ends in, an auth scheme word after a non-alphanumeric (`Bearer`, `mode=Bearer`). */
    private val SCHEME_END = Pattern.compile("(?:^|[^A-Za-z0-9])(?:bearer|basic|token|digest|apikey|negotiate|ntlm|dpop|hawk)$", Pattern.CASE_INSENSITIVE)

    /** The length of a run of whitespace other than a line feed at [i] (JavaScript `/[^\S\n]+/y`). */
    private fun spacesAt(s: String, i: Int): Int {
        var j = i
        while (j < s.length && s[j] != '\n' && isJsSpace(s[j])) j++
        return j - i
    }

    /**
     * D62 b′: up to 3 punctuation characters (not a word character, whitespace, `, ; &`, a quote or a backslash), or up
     * to 2 of them and one r/u/b/f string prefix letter, right before an (optionally escaped) opening quote.
     */
    private const val PUNCT = "[^A-Za-z0-9_$WS\"'\\\\,;&]"
    private val QUOTE_PREFIX = Regex("^(?:$PUNCT{1,3}|$PUNCT{0,2}[rubfRUBF])(?=\\\\?[\"'])")

    /** The D62 b′ quote prefix at the start of [s] (empty when there is none); used by the device step for app keys too. */
    fun quotePrefix(s: String): String = QUOTE_PREFIX.find(s)?.value ?: ""

    // D58 h: digits glued to the end of a name (`pin1234`, `password2`, `otp_1`, `token-３`) do not hide it.
    private fun cleanName(n: String): String = Normalizer.normalize(n, Normalizer.Form.NFKC).replace("\u00ad", "").replace(GLUED_DIGITS, "")

    /**
     * D57 (backend `redactSecretPairs`): when the name or an index group is a secret name, what follows the last
     * mark is the value. `element`: up to `/`, `>` or the end; `segment`: the rest; `text`: a closed quoted string
     * (quotes stay) or the next token, plus the token after a scheme word or after an Authorization name. A bare
     * name is kept (D45); a value made only of markers is kept and not counted; in keys a semantic prefix before a
     * single `:` is not a pair.
     */
    fun redactSecretPairs(text: String, marker: String, c: Count? = null, mode: String = "text"): String {
        if (!PAIR_SEPARATOR.containsMatchIn(text)) return text
        val sb = StringBuilder()
        var last = 0
        var from = 0
        val heads = HeadScanner(text, true)
        // D73 d: each U+00AD in a Cf run is a one-unit name whose separator run is the rest of the Cf run, so a run with
        // no mark was searched again from every U+00AD (quadratic). [MARK] is literals only, so no mark in
        // `[from, end)` means none in any later start with the same end: that result is kept for the run end.
        var noMarkEnd = -1
        var noMarkFrom = Int.MAX_VALUE
        while (from <= text.length) {
            val at = heads.find(from)
            if (at < 0) break
            val name = text.substring(at, heads.nameEnd)
            val index = text.substring(heads.nameEnd, heads.indexEnd)
            val runFrom = heads.indexEnd
            val runEnd = heads.end
            val cached = secretPairsNoMarkCacheForTest && runEnd == noMarkEnd && runFrom >= noMarkFrom
            val end = if (cached) -1 else markEnd(text.substring(runFrom, runEnd))
            if (end < 0 && (runEnd != noMarkEnd || runFrom < noMarkFrom)) {
                noMarkEnd = runEnd
                noMarkFrom = runFrom
            }
            from = at + name.length + index.length + maxOf(end, 1)
            val colonOnly = runEnd - runFrom == 1 && text[runFrom] == ':'
            if (end < 0 || (mode != "text" && colonOnly && index.isEmpty() && SEMANTIC_PREFIX.matches(name))) continue
            if (!secretHead(name, index)) continue
            val start = at + name.length + index.length + end
            val rest = text.substring(start)
            var len: Int
            var lead = ""
            var trail = ""
            if (mode != "text") {
                // `password:/x` (D58 b): a value that starts at a `/` is the next segment; the `/` stays.
                if (mode == "element") lead = ELEMENT_SLASH_LEAD.find(rest)?.value ?: ""
                val tail = rest.substring(lead.length)
                len = lead.length + if (mode == "element") ELEMENT_VALUE_END.find(tail)?.range?.first ?: tail.length else tail.length
            } else {
                // A quote may be escaped (`{\"password\":\"x\"}`): the backslashes stay around the marker.
                // D62 b′: punctuation and a string prefix letter may sit before the opening quote (`password=("x")`,
                // `{"password": ["x"]}`, `pwd:-"x"`, `password=r"x"`); they stay, and the quoted value is redacted.
                lead = VALUE_LEAD.find(rest)!!.value
                lead += quotePrefix(rest.substring(lead.length))
                lead += ESCAPED_QUOTE_LEAD.find(rest.substring(lead.length))?.value ?: ""
                val q = rest.getOrNull(lead.length)
                val after = rest.substring(lead.length)
                val isQuote = q == '"' || q == '\''
                val close = if (isQuote) after.indexOf(q!!, 1) else -1
                if (close > 0) {
                    val esc = if (close > 1 && after[close - 1] == '\\') "\\" else ""
                    len = lead.length + close + 1
                    lead += q
                    trail = esc + q
                } else {
                    // An unclosed quote opens a plain value: it stays, and the value is the next token.
                    if (isQuote) lead += q
                    val tail = rest.substring(lead.length)
                    // D60: the value stops before the next secret pair inside it (`password=x/token="v"`); that pair is
                    // scanned on its own.
                    val (word, cut) = if (tail.startsWith(REDACTED)) REDACTED to false else valueToken(tail)
                    // After an auth scheme word (or an Authorization name) the next token goes too, with the same stop.
                    // D62 a: this chains while the token taken ends in a scheme word (`Authorization=x mode=Bearer t`,
                    // `password=x/Bearer t`), so a scheme word inside a value never hides its token. After an
                    // Authorization name (not a scheme word) the next token is never the next secret pair itself; after
                    // a scheme word it is the credential and goes even if it looks like a pair (fail closed).
                    var n = word.length
                    var cut2 = false
                    var taken = word
                    var first = true
                    while (!cut && !cut2 && taken != REDACTED) {
                        val scheme = SCHEME_END.matcher(taken).find()
                        if (!scheme && !(first && AUTHORIZATION_NAME.containsMatchIn(name))) break
                        val sp = spacesAt(tail, n)
                        if (sp == 0 || (!scheme && secretPairAt(tail, n + sp))) break
                        val (next, c2) = valueToken(tail, n + sp)
                        if (next.isEmpty()) break
                        n += sp + next.length
                        cut2 = c2
                        taken = next
                        first = false
                    }
                    // D60, fail closed: a value that ends in a mark right before a quote takes that quoted string too,
                    // unless it is a quoted secret key before a separator or the quote opens the next value.
                    if (!cut && !cut2 && word != REDACTED && END_MARK.containsMatchIn(tail.substring(0, n))) {
                        val q2 = QUOTE_AHEAD.find(tail.substring(n))
                        if (q2 != null) {
                            val bs = q2.groupValues[1]
                            val shut = tail.indexOf(bs + q2.groupValues[2], n + q2.value.length)
                            val close = shut + bs.length + 1
                            if (shut > 0 && !OPENER_BEFORE.containsMatchIn(tail.substring(maxOf(0, shut - 32), shut)) &&
                                !(SEPARATOR_AFTER.containsMatchIn(tail.substring(close, minOf(close + 32, tail.length))) && secretHead(tail.substring(n + q2.value.length, shut), ""))
                            ) {
                                n = close
                            }
                        }
                    }
                    len = lead.length + n
                }
            }
            val value = rest.substring(lead.length, len - trail.length)
            if (ONLY_MARKER.matches(value)) continue
            c?.let { it.n++ }
            sb.append(text, last, start).append(lead).append(marker).append(trail)
            last = start + len
            from = last
        }
        return if (last > 0) sb.append(text, last, text.length).toString() else text
    }

    // An Authorization name in any code spelling takes the rest of the key segment; with no separator only before a
    // known scheme word (`id/Authorization Bearer x`; `id/Authorization Settings` stays).
    // D73 d: the old rule (kept in [d72eRulesForTest]) split a space/Cf run two ways (`NLWS* sep? NLWS*`) and a quote run
    // two ways (`["'\\]]*` … `["'\\[]*`), and rescanned the run after each split for `:redacted` (cubic: seconds on
    // a 1,024-unit key). It tries the group's possible ends longest first, once each; this one tries the same ends in
    // the same order: one space run with the separator inside, the quote run after the name shorter only on its own
    // (a shorter run adds just its own end), and the `:redacted` test without backtracking (`redacted` starts with a
    // letter, so it can only follow the last unit of the run). The same test right after the name rejects, once, a start
    // whose run ends in `:redacted`: the group cannot take that `:` (nor pass a `>`), so every end it could try fails.
    // EA-20o (QA EA-36g R-36g-A1): a `=>`/`->` separator ends that run at its `>`, so the same test follows the arrow
    // too; without it the test after the group rescanned the rest of the run for each shorter quote run (quadratic).
    // Every end after the arrow lies in the one run that starts there (spaces and quotes are in the class), so when
    // that run ends in `:redacted` each of them fails, and the test only drops ends that fail anyway.
    private val KEY_AUTH_CONTEXT = Regex(
        "(?i)$B((?:proxy-)?authorization(?![^A-Za-z0-9/>]++(?<=:)redacted)(?:[\"'\\\\\\]]*+$NLWS*(?:(?:[:=,](?!redacted)|(?:=>|->)(?![^A-Za-z0-9/>]++(?<=:)redacted))$NLWS*)?[\"'\\\\\\[]*|[\"'\\\\\\]]*))" +
            "(?![^A-Za-z0-9/>]++(?<=:)redacted)([^/>]+)",
    )
    private val KEY_SCHEME = Regex("(?i)$B(bearer|basic|token|digest|apikey)($NLWS+)([A-Za-z0-9._~+=-]{8,})")

    /** D57, X-P2-2: an Authorization value or an auth scheme + token-shaped value inside a key → `:redacted`. */
    fun redactKeySchemes(key: String, c: Count? = null): String {
        val k = KEY_AUTH_CONTEXT.replace(key) { m ->
            val head = m.groupValues[1]
            if (!CONTEXT_SEPARATOR.containsMatchIn(head) && !KNOWN_SCHEME_PREFIX.containsMatchIn(m.groupValues[2])) {
                m.value
            } else {
                c?.let { it.n++ }
                "$head:redacted"
            }
        }
        return KEY_SCHEME.replace(k) { m ->
            if (!tokenShaped(m.groupValues[3])) {
                m.value
            } else {
                c?.let { it.n++ }
                "${m.groupValues[1]}${m.groupValues[2]}:redacted"
            }
        }
    }

    /** A replacement counted only when it changes the match (a rule may decline, D57). */
    private inline fun Regex.count(text: String, c: Count, crossinline by: (MatchResult) -> String): String =
        replace(text) { m ->
            val r = by(m)
            if (r != m.value) c.n++
            r
        }

    private fun pairs(s: String, c: Count): String {
        val pairStarts = PairStarts(s)
        val sb = StringBuilder()
        var last = 0
        var from = 0
        while (from <= s.length) {
            val m = pairStarts.find(from) ?: break
            val q = m.groupValues[1]
            val key = m.groupValues[2]
            val sep = m.groupValues[3]
            val pre = m.groupValues[4]
            val q2 = m.groupValues[5]
            // D58 h: a trailing digit run (with an optional `_`/`-` before it) is not part of the name.
            if (!SENSITIVE_TEXT_KEY.containsMatchIn(key.replace(GLUED_DIGITS, ""))) {
                from = if (m.range.isEmpty()) m.range.first + 1 else m.range.last + 1
                continue
            }
            val valueStart = m.range.last + 1
            var end = valueStart
            // A value that already starts with a marker is that marker when nothing value-like is glued to it (D60).
            val mk = listOf(REDACTED, ":redacted").firstOrNull { s.startsWith(it, end) }
            val after = mk?.let { s.getOrNull(end + it.length) }
            if (q2.isEmpty() && mk != null && (after == null || !isPairValueChar(after) || boundaryAt(s, end + mk.length) > 0)) {
                from = end + mk.length
                continue
            }
            // D60: an unquoted value stops before the next sensitive pair inside it, after a boundary run.
            var scanned = scanValue(s, end, q2, true)
            end = scanned.first
            var cutHere = scanned.second
            // D62 a: a value that is, or ends in, an auth scheme word (`password2->Bearer v`) takes the token after it
            // too (with the same D60 stop), chaining while the token taken ends in a scheme word.
            if (q2.isEmpty()) {
                var chainFrom = valueStart
                while (!cutHere && end > chainFrom && SCHEME_END.matcher(s.substring(maxOf(chainFrom, end - 16), end)).find()) {
                    val sp = spacesAt(s, end)
                    if (sp == 0) break
                    scanned = scanValue(s, end + sp, "", false)
                    if (scanned.first == end + sp) break
                    chainFrom = end + sp
                    end = scanned.first
                    cutHere = scanned.second
                }
            }
            // D62 a, fail closed: an unquoted value that is itself a sensitive key before a spaced mark takes that
            // mark and the next value too (`NEXT_VALUE`).
            if (q2.isEmpty() && !cutHere && end > valueStart && SENSITIVE_TEXT_KEY.containsMatchIn(s.substring(valueStart, end))) {
                val nv = NEXT_VALUE.matcher(s).region(end, s.length).useTransparentBounds(true).useAnchoringBounds(false)
                if (nv.lookingAt()) end = nv.end()
            }
            if (end == valueStart && q2.isEmpty()) {
                from = valueStart
                continue
            }
            // D60, fail closed: a value that ends in a mark right before a quote takes that quoted string too.
            if (q2.isEmpty() && TEXT_END_MARK.containsMatchIn(s.substring(valueStart, end))) {
                val qm = PAIR_QUOTE_AHEAD.find(s.substring(end, minOf(end + 64, s.length)))
                if (qm != null) {
                    val bs = qm.groupValues[1]
                    val shut = s.indexOf(bs + qm.groupValues[2], end + qm.value.length)
                    if (shut > 0) {
                        val close = shut + bs.length + 1
                        val opener = PAIR_OPENER_BEFORE.containsMatchIn(s.substring(maxOf(0, shut - 32), shut))
                        if (!opener && !tailIsKey(s.substring(end, close), s.substring(close, minOf(close + 32, s.length)))) end = close
                    }
                }
            }
            // Already redacted (`token=[REDACTED]`, `password==[REDACTED]`): left as is and not counted again.
            val value = s.substring(valueStart, end)
            if (MARKER_ONLY_VALUE.matches(value)) {
                from = end
                continue
            }
            val close = if (q2.isNotEmpty() && s.startsWith(q2, end)) q2 else ""
            sb.append(s, last, m.range.first).append(q).append(key).append(q).append(sep).append(pre).append(q2).append(REDACTED).append(close)
            last = end + close.length
            from = last
            c.n++
        }
        return if (last > 0) sb.append(s, last, s.length).toString() else s
    }

    /** The backend `Redactor.text` (D57 c): cards first, then the text rules, then sensitive pairs. */
    /**
     * [s] with every character that a case-insensitive `java.util.regex` match (Kotlin adds UNICODE_CASE) could equate
     * with an ASCII letter mapped to that lowercase letter (`ſ` → s, Kelvin sign → k, `ı`/`İ` → i). A rule whose
     * anchor word is not in it cannot match, so it is skipped: the same output, without a regex scan of every
     * position (D66 b: a benign 50-property event stays well inside the scrub budget).
     */
    private fun folded(s: String): String {
        var ascii = true
        for (ch in s) if (ch.code > 127) {
            ascii = false
            break
        }
        if (ascii) return s.lowercase()
        val sb = StringBuilder(s.length)
        for (ch in s) {
            if (ch.code < 128) {
                sb.append(ch.lowercaseChar())
                continue
            }
            val u = Character.toUpperCase(ch)
            val l = Character.toLowerCase(ch)
            sb.append(if (u.code < 128) u.lowercaseChar() else if (l.code < 128) l else ch)
        }
        return sb.toString()
    }

    internal fun foldedForTest(s: String): String = folded(s)

    /** Tests only (EA-20m R-A1): each precheck-gated rule's compiled pattern, whether it ignores case, and its precheck. */
    internal fun precheckRulesForTest(): Map<String, Triple<String, Boolean, Array<String>>> = mapOf(
        "scheme" to Triple(AUTH_SCHEME.pattern, true, SCHEME_NEEDS),
        "context" to Triple(AUTH_CONTEXT.pattern, true, CONTEXT_NEEDS),
        "jwt" to Triple(JWT.pattern, false, JWT_NEEDS),
        "keys" to Triple(KNOWN_KEYS.pattern, false, KEY_PREFIXES),
        "named" to Triple(NAMED_SECRET.pattern, true, NAMED_SECRET_NEEDS),
        "code" to Triple(CODE_PAIR.pattern, true, CODE_NEEDS),
    )
    internal val wordBoundaryForTest: String get() = B

    /** Tests only (D72 e): each rewritten rule and the pattern it replaced (same flags). */
    internal val d72eRulesForTest: List<Triple<String, Regex, Regex>> by lazy {
        listOf(
            Triple(
                "KEY_AUTH_CONTEXT", KEY_AUTH_CONTEXT,
                Regex("(?i)$B((?:proxy-)?authorization[\"'\\\\\\]]*$NLWS*(?:[:=,](?!redacted)|=>|->)?$NLWS*[\"'\\\\\\[]*)(?![^A-Za-z0-9/>]*:redacted)([^/>]+)"),
            ),
            Triple(
                "KEY_AUTH_CONTEXT_EA20N", KEY_AUTH_CONTEXT,
                Regex(
                    "(?i)$B((?:proxy-)?authorization(?![^A-Za-z0-9/>]++(?<=:)redacted)(?:[\"'\\\\\\]]*+$NLWS*(?:(?:[:=,](?!redacted)|=>|->)$NLWS*)?[\"'\\\\\\[]*|[\"'\\\\\\]]*))" +
                        "(?![^A-Za-z0-9/>]++(?<=:)redacted)([^/>]+)",
                ),
            ),
            Triple(
                "AUTH_CONTEXT_EA20M", AUTH_CONTEXT,
                Regex(
                    "$B(?=(?:proxy-)?$AUTH_WORD$CONTEXT_GAP*[A-Za-z0-9._~+/-])((?:proxy-)?$AUTH_WORD[\"'\\\\\\]]*[$WS]*(?:(?:[:=,]|=>|->)[$WS]*)?[\"'\\\\\\[]*)(?!REDACTED\\])" +
                        "(?:([A-Za-z][A-Za-z0-9-]*)[$WS]+)?(?!REDACTED\\]|=|(?:bearer|basic|token|digest|apikey|(?:proxy-)?authorization)$B)([A-Za-z0-9._~+/=-]+[^$WS\"'&,;}]*)$QUOTE_TAIL",
                    RegexOption.IGNORE_CASE,
                ),
            ),
            Triple("NAMED_CODE", NAMED_CODE, Regex("$B(?:otp|pin|cvv|cvc|code|passcode)[$WS]*[:=#]?[$WS]*[0-9]{3,8}$B", RegexOption.IGNORE_CASE)),
            Triple("CODE_PAIR", CODE_PAIR, Regex("$B(${CODE_WORDS.joinToString("|")})((?:[$WS]+(?:is|was|are))?[$WS]*[:=#]?[$WS]*)[0-9]{3,8}$B", RegexOption.IGNORE_CASE)),
            Triple(
                "AUTH_CONTEXT", AUTH_CONTEXT,
                Regex(
                    "$B((?:proxy-)?$AUTH_WORD[\"'\\\\\\]]*[$WS]*(?:[:=,]|=>|->)?[$WS]*[\"'\\\\\\[]*)(?!REDACTED\\])" +
                        "(?:([A-Za-z][A-Za-z0-9-]*)[$WS]+)?(?!REDACTED\\]|=|(?:bearer|basic|token|digest|apikey|(?:proxy-)?authorization)$B)([A-Za-z0-9._~+/=-]+[^$WS\"'&,;}]*)$QUOTE_TAIL",
                    RegexOption.IGNORE_CASE,
                ),
            ),
        )
    }

    private fun hasAny(text: String, words: Array<String>): Boolean = !prechecksForTest || words.any { text.contains(it) }
    private fun has(text: String, word: String): Boolean = !prechecksForTest || text.contains(word)
    private fun hasChar(text: String, a: Char, b: Char = a, c: Char = a): Boolean =
        !prechecksForTest || text.any { it == a || it == b || it == c }

    /** True when [s] has enough ASCII digits for a [SPACED_CARD] ([MIN_CARD_DIGITS]). */
    private fun cardDigits(s: String): Boolean = !prechecksForTest || asciiDigitCount(s) >= MIN_CARD_DIGITS
    internal fun cardPrecheckForTest(s: String): Boolean = cardDigits(s)
    internal val spacedCardPatternForTest: String get() = SPACED_CARD.pattern

    /** Tests only (EA-34b R-2): the backend `Redactor.text` port alone, with its prechecks, and its redaction count. */
    internal fun redactorTextForTest(s: String): Pair<String, Int> {
        val c = Count()
        return redactorText(s, c) to c.n
    }

    private fun asciiDigitCount(s: String): Int {
        var n = 0
        for (ch in s) if (ch in '0'..'9') n++
        return n
    }

    private fun redactorText(s: String, c: Count): String {
        // Each rule runs only when its anchor is present in the current text (necessary conditions; same output).
        // URL userinfo needs `://`, so the `:` of the pairs anchor already covers it here.
        if (!cardDigits(s) && !hasAny(folded(s), CONTEXT_NEEDS) && !hasAny(folded(s), SCHEME_NEEDS) &&
            !hasAny(s, JWT_NEEDS) && !hasAny(s, KEY_PREFIXES) && !hasChar(s, ':', '=', '>')
        ) {
            return s
        }
        var out = if (!cardDigits(s)) s else SPACED_CARD.count(s, c) { m ->
            val d = m.value.filter { it in '0'..'9' }
            if (d.length in MIN_CARD_DIGITS..MAX_CARD_DIGITS && luhn(d)) REDACTED else m.value
        }
        // D62 a: the scheme rule runs first, as at HEAD, so a scheme word that a later rule would take as part of a
        // value (`Authorization: x mode=Bearer t`) never hides its token.
        val schemeIn = out
        if (hasAny(folded(schemeIn), SCHEME_NEEDS)) out = AUTH_SCHEME.count(schemeIn, c) { m ->
            val v = m.groupValues[2]
            val tail = m.groups[3]?.value
            val end = m.range.last + 1
            // D60: the token stops before a sensitive pair inside it; uncut, it takes a quoted string after a `=`.
            val b = pairBoundary(v)
            val t = if (b >= 0) v.substring(0, b) else v
            val keep = if (b >= 0 || (tail != null && tailIsKey(tail, schemeIn.substring(end, minOf(end + 32, schemeIn.length))))) tail ?: "" else ""
            if (tokenShaped(t)) "${m.groupValues[1]} $REDACTED${if (b >= 0) v.substring(b) else ""}$keep" else m.value
        }
        val ctxIn = out
        if (hasAny(folded(ctxIn), CONTEXT_NEEDS)) out = AUTH_CONTEXT.count(ctxIn, c) { m ->
            val head = m.groupValues[1]
            val scheme = m.groups[2]?.value
            val tok = m.groupValues[3]
            val tail = m.groups[4]?.value
            val sepless = !CONTEXT_SEPARATOR.containsMatchIn(head)
            val end = m.range.last + 1
            // With no separator only a known scheme word counts (`Authorization was granted` stays); a scheme already
            // followed by a marker (`Bearer [REDACTED]`) is not a token: a second pass changes nothing.
            if ((sepless && !KNOWN_SCHEME.matches(scheme ?: "")) || (scheme == null && MARKER_AHEAD.containsMatchIn(ctxIn.substring(end)))) {
                m.value
            } else {
                // D60: the token stops before a sensitive pair inside it; that pair is redacted later.
                val b = pairBoundary(tok)
                if (b == 0) {
                    m.value
                } else {
                    val keep = if (b > 0 || (tail != null && tailIsKey(tail, ctxIn.substring(end, minOf(end + 32, ctxIn.length))))) tail ?: "" else ""
                    "$head${if (scheme != null) "$scheme " else ""}$REDACTED${if (b > 0) tok.substring(b) else ""}$keep"
                }
            }
        }
        if (hasAny(out, JWT_NEEDS)) out = JWT.count(out, c) { REDACTED }
        if (hasAny(out, KEY_PREFIXES)) out = KNOWN_KEYS.count(out, c) { REDACTED }
        if (has(out, "://") && hasChar(out, '@')) out = URL_USERINFO.count(out, c) { "${it.groupValues[1]}$REDACTED@" }
        return if (hasChar(out, ':', '=', '>')) pairs(out, c) else out
    }

    private fun scrubOnce(value: String, c: Count, passwordTokens: Boolean): String {
        var out = value
        if (PERCENT.containsMatchIn(out)) {
            // Up to two decodings (D49 b); the deeper one shows the most, so it is preferred.
            val once = percentDecode(out)
            val twice = percentDecode(once)
            // A third decoding only for a pair (D58 c': `%25253D`).
            val thrice = percentDecode(twice)
            fun hides(t: String) = hasCardNumber(t) || phoneSpans(t).isNotEmpty() || redactSecretPairs(t, REDACTED) != t ||
                t.split(SPACES).any { tok -> tok.split(REDACTED).any(::isSecretToken) }
            if (thrice != twice && redactSecretPairs(thrice, REDACTED) != thrice) {
                out = thrice
            } else if (twice != once && hides(twice)) {
                out = twice
            } else if (hides(once)) {
                out = once
            }
        }
        cardSpans(out).takeIf { it.isNotEmpty() }?.let {
            out = replaceSpans(out, it, REDACTED)
            c.n += it.size
        }
        out = redactSecretPairs(out, REDACTED, c)
        phoneSpans(out).takeIf { it.isNotEmpty() }?.let {
            out = replaceSpans(out, it, REDACTED)
            c.n += it.size
        }
        out = redactorText(out, c)
        // D62 c: both start with a character run and match from any word boundary in it iff from the first, so they
        // are tried once per run (linear, the same matches as the global regex).
        if (hasChar(out, '@')) out = replaceByRun(out, EMAIL_AT, ::isEmailRunChar, c)
        if (hasAny(folded(out), NAMED_SECRET_NEEDS)) out = replaceByRun(out, NAMED_SECRET_AT, ::isSecretRunChar, c)
        if (hasAny(folded(out), CODE_NEEDS)) out = CODE_PAIR.count(out, c) { "${it.groupValues[1]}${it.groupValues[2]}$REDACTED" }
        if (passwordTokens) {
            // Each part of a token between markers is judged on its own.
            out = TOKEN.replace(out) { m ->
                m.value.split(REDACTED).mapIndexed { i, part ->
                    if (part.isEmpty() || !isSecretToken(part)) {
                        part
                    } else {
                        c.n++
                        // The quote that closes a quoted marker stays: `"[REDACTED]"…`.
                        // Escaped or not (D60): `"[REDACTED]"…`, `\"[REDACTED]\"…`.
                        val q = CLOSING_QUOTE.find(part)
                        if (i > 0 && q != null) q.value + REDACTED else REDACTED
                    }
                }.joinToString(REDACTED)
            }
        }
        // Adjacent markers are one (`[REDACTED][REDACTED]` would read as a new value next time).
        return out.replace(MERGE_MARKERS, REDACTED)
    }

    /**
     * D62 f: a free-text value (property value, label) longer than this many UTF-16 units is replaced whole by
     * `[REDACTED]` before any rule runs (one redaction). Keys are cut to this length before their scrub.
     */
    const val MAX_TEXT_UNITS = 1024

    /** [s] cut to at most [max] UTF-16 units without splitting a surrogate pair. */
    fun cutUnits(s: String, max: Int): String {
        if (s.length <= max) return s
        return s.substring(0, if (Character.isHighSurrogate(s[max - 1])) max - 1 else max)
    }

    private fun scrub(value: String, max: Int, passwordTokens: Boolean): Pair<String, Int> {
        if (value.length > MAX_TEXT_UNITS) return REDACTED to 1
        val c = Count()
        var cut = false
        fun once(v: String): String {
            val full = scrubOnce(v, c, passwordTokens)
            cut = full.length > max
            return cutWhole(full, max)
        }
        // A cut can leave a fragment that is a match by itself: scrub again until stable (D53 c). Without a cut one
        // pass is already stable, so it is not repeated (D62 f″).
        var out = once(value)
        var i = 0
        while (i < 3 && cut && out.length >= max - REDACTED.length) {
            val next = once(out)
            if (next == out) break
            out = next
            i++
        }
        return out to c.n
    }

    /**
     * Free text (property values, labels): cards in any spelling (also
     * percent-encoded), phones, the backend Redactor's rules, emails,
     * secret-named tokens, named codes and password-like tokens become
     * `[REDACTED]`; at most [max] characters.
     */
    fun scrubText(value: String, max: Int = 256): String = scrub(value, max, true).first

    /** [scrubText] and the number of redactions it made (the backend counter). */
    fun scrubTextCounted(value: String, max: Int = 256): Pair<String, Int> = scrub(value, max, true)

    private val MARKER_THEN_TEXT = Regex("(?:\\[REDACTED\\]|:redacted)$NLWS*[^$WS\"'\\])}]")

    /**
     * The stored element label (backend `safeLabel`, D56 d): null when the
     * scrubber would change it, or when it already holds a marker followed by
     * more text on the same line; otherwise cut at 40 units without splitting
     * a pair or a marker.
     */
    fun safeLabel(label: String): String? {
        if (label.length > MAX_TEXT_UNITS) return REDACTED
        if (looksSensitive(label)) return null
        if (MARKER_THEN_TEXT.containsMatchIn(label)) return null
        return cutWhole(label, 40)
    }

    /** True when [scrubText] would change the value (event/outcome names are refused, like the backend does). */
    fun looksSensitive(value: String): Boolean = scrub(value, 100_000, true).second > 0

    // ------------------------------------------------------------- ids

    private val ID_PATTERNS = listOf(
        Regex("^[0-9a-f]{8}-?[0-9a-f]{4}-?[0-9a-f]{4}-?[0-9a-f]{4}-?[0-9a-f]{12}$", RegexOption.IGNORE_CASE),
        Regex("^\\p{Nd}+$"), // numbers in any script (١٢٣, １２３)
        Regex("^(?=.*[0-9])[0-9a-f]{8,}$", RegexOption.IGNORE_CASE),
        Regex(ID_EMAIL),
        Regex("^[0-9]{4}-[0-9]{2}-[0-9]{2}"),
    )
    private val OPAQUE_CHARS = Regex("^[A-Za-z0-9_-]+$")
    private val WORD = Regex("^[A-Za-z]+$")
    private val SHORT_NUMBER = Regex("^[0-9]{1,4}$")

    /** Opaque tokens: 16+ chars of [A-Za-z0-9_-], 3+ digits, a letter, not made of words and short numbers. */
    private fun isOpaqueToken(seg: String): Boolean {
        if (seg.length < 16 || !OPAQUE_CHARS.matches(seg)) return false
        if (seg.count { it in '0'..'9' } < 3 || seg.none { it in 'a'..'z' || it in 'A'..'Z' }) return false
        return !seg.split('-', '_').all { WORD.matches(it) || SHORT_NUMBER.matches(it) }
    }

    fun isIdLike(seg: String): Boolean = ID_PATTERNS.any { it.containsMatchIn(seg) } || isOpaqueToken(seg)

    // ------------------------------------------------------------ screen keys

    /** How a route was produced (D46); Android screens are always `native`. */
    const val ROUTE_MODE_NATIVE = "native"

    private val SCHEME = Regex("^[a-z][a-z0-9+.-]*://", RegexOption.IGNORE_CASE)
    private val UUID_OR_HEX = Regex("^[0-9a-f]{8}-?[0-9a-f]{4}-?[0-9a-f]{4}-?[0-9a-f]{4}-?[0-9a-f]{12}$|^(?=.*[0-9])(?=.*[a-f])[0-9a-f]{8,}$", RegexOption.IGNORE_CASE)

    fun isUrlShaped(raw: String): Boolean =
        SCHEME.containsMatchIn(raw) || raw.startsWith("/") || raw.startsWith("#/") || raw.startsWith("#!/")

    /** The path of a URL-shaped route; `native` and `path` never read the fragment, `hash` does, none infers `#/`. */
    private fun routeOf(raw: String, mode: String?): String {
        var path = raw
        var frag = ""
        val scheme = SCHEME.find(raw)
        if (scheme != null) {
            // scheme://authority/path?query#fragment: the authority is not part of the route.
            val rest = raw.substring(scheme.range.last + 1)
            val cut = rest.indexOfFirst { it == '/' || it == '?' || it == '#' }
            path = if (cut < 0) "" else rest.substring(cut)
            if (path.startsWith("?") || path.startsWith("#")) path = "/$path"
            if (path.isEmpty()) path = "/"
        }
        val hashAt = path.indexOf('#')
        if (hashAt >= 0) {
            frag = path.substring(hashAt + 1)
            path = path.substring(0, hashAt)
        }
        path = path.substringBefore('?')
        val hashRoute = mode == "hash" || (mode == null && (frag.startsWith("/") || frag.startsWith("!/")))
        if (hashRoute && frag.isNotEmpty()) {
            // A further `#` is an in-route anchor and goes like the query (D56 c).
            val r = frag.removePrefix("!").let { f -> f.substring(0, f.indexOfFirst { it == '?' || it == '#' }.let { if (it < 0) f.length else it }) }
            return if (r.startsWith("/")) r else "/$r"
        }
        return path
    }

    private fun normalizeSegment(raw: String, c: Count?, urlShaped: Boolean): String {
        // D51: `password=hunter2x` → `password=:redacted` first. In a URL-shaped key `%23`/`%3F` stay encoded (D53 c).
        val seg = redactSecretPairs(collapseSpaces(nfc(percentDecode(raw, if (urlShaped) KEEP_URL_SYNTAX else KEEP_SLASH))), ":redacted", c, "segment")
        if (seg.isEmpty()) return seg
        // A UUID or hex id is an id even when its digit groups pass the card check.
        if (UUID_OR_HEX.containsMatchIn(seg)) return ":id"
        val twice = collapseSpaces(percentDecode(seg))
        if (isSecretSegment(seg) || (twice != seg && isSecretSegment(twice))) return redacted(c)
        if (seg.startsWith(":")) return seg
        if (isIdLike(seg)) return ":id"
        if (looksSensitive(seg)) return redacted(c)
        return seg
    }

    private fun redacted(c: Count?): String {
        c?.let { it.n++ }
        return ":redacted"
    }

    /**
     * The canonical screen key (backend `normalizeScreenKey`): URL-shaped
     * routes keep their path only; plain names keep `#` and `?` as text.
     * Each `/` segment is percent-decoded, NFC, whitespace-collapsed (never
     * `-`), case-preserved; secrets → `:redacted`, ids → `:id`. Repeated and
     * trailing slashes go; empty → `/`; ≤ 200 code points.
     */
    fun normalizeScreenKey(raw: String, routeMode: String? = null, c: Count? = null): String =
        fixedPoint(cutUnits(raw, MAX_TEXT_UNITS)) { screenKeyOnce(it, routeMode, c) }

    /** D53 c: normalizing a normalized key changes nothing; passes repeat until stable (at most 4). */
    private inline fun fixedPoint(raw: String, once: (String) -> String): String {
        var key = once(raw)
        for (i in 0 until 3) {
            val next = once(key)
            if (next == key) break
            key = next
        }
        return key
    }

    // EA-34b R-3: the edge trims below scan from both ends instead of `replace`; a regex whose second alternative is
    // `[…]+$` retried it from every start in a long space run (quadratic). These regexes are the reference.
    private val JS_EDGE_WS = Regex("^[$WS]+|[$WS]+$")
    private val EDGE_SPACES = Regex("^[$WS\u180e\u200b]+|[$WS\u180e\u200b]+$")
    private val TRAILING_SPACES = Regex("[$WS\u180e\u200b]+$")

    private fun isEdgeSpace(c: Char, extra: Boolean): Boolean = isJsSpace(c) || (extra && (c == '\u180e' || c == '\u200b'))

    /**
     * `s.replace(Regex("^[sp]+|[sp]+$"), "")` (or only the trailing alternative when not [lead]) for the space class
     * of [isJsSpace], plus U+180E and U+200B when [extra]. As in `java.util.regex` without MULTILINE, `$` also matches
     * before a final line terminator; U+0085 is the only one outside the class, so a run before a final U+0085 goes too.
     */
    private fun trimEdges(s: String, lead: Boolean, extra: Boolean): String {
        var a = 0
        if (lead) while (a < s.length && isEdgeSpace(s[a], extra)) a++
        var e = s.length
        if (e > a && s[e - 1] == '\u0085') e--
        var b = e
        while (b > a && isEdgeSpace(s[b - 1], extra)) b--
        if (a == 0 && b == e) return s
        return if (e == s.length) s.substring(a, b) else s.substring(a, b) + s.substring(e)
    }

    /** Tests only (R-3): the trim (0 `JS_EDGE_WS`, 1 `EDGE_SPACES`, 2 `TRAILING_SPACES`) and its reference regex. */
    internal fun edgeTrimForTest(s: String, which: Int, reference: Boolean): String = when (which) {
        0 -> if (reference) s.replace(JS_EDGE_WS, "") else trimEdges(s, lead = true, extra = false)
        1 -> if (reference) s.replace(EDGE_SPACES, "") else trimEdges(s, lead = true, extra = true)
        else -> if (reference) s.replace(TRAILING_SPACES, "") else trimEdges(s, lead = false, extra = true)
    }

    private fun screenKeyOnce(raw: String, routeMode: String?, c: Count?): String {
        var s = trimEdges(nfc(raw), lead = true, extra = false)
        val urlShaped = isUrlShaped(s)
        if (urlShaped) s = routeOf(s, routeMode)
        // D62 c: a run of 5+ slashes acts exactly like 4 (cards bridge at most 3 separators, the pair rule looks at the
        // next non-empty segment, and the result collapses `//`), so it is shortened first.
        s = s.replace(MANY_SLASHES, "////")
        val raw0 = s.split('/')
        // A card spread over segments (`4111/1111/1111/1111`) redacts every segment it touches.
        val decoded = raw0.map { collapseSpaces(nfc(percentDecodeTwice(it))) }
        val joined = decoded.joinToString("/")
        val cardSegs = HashSet<Int>()
        // D62 c: linear. Spans come in order, so one walk over the segment offsets serves them all.
        val spans = cardSpans(joined)
        var at = 0
        var k = 0
        for (i in decoded.indices) {
            if (k >= spans.size) break
            val d = decoded[i]
            while (k < spans.size && spans[k].last + 1 <= at) k++
            var j = k
            while (j < spans.size && spans[j].first < at + d.length) {
                if (spans[j].last + 1 > at) {
                    cardSegs.add(i)
                    break
                }
                j++
            }
            at += d.length + 1
        }
        val parts = raw0.mapIndexed { i, p -> if (i in cardSegs) redacted(c) else normalizeSegment(p, c, urlShaped) }.toMutableList()
        // `password:/x` (D58 b): a segment that ends in a secret name and its separator run makes the next non-empty
        // segment the value.
        // D62 c: the next non-empty segment of each one, computed once from the right (a segment never becomes empty).
        val nextOf = IntArray(parts.size) { -1 }
        var nextNonEmpty = if (parts.last() != "") parts.size - 1 else -1
        for (i in parts.size - 2 downTo 0) {
            nextOf[i] = nextNonEmpty
            if (parts[i] != "") nextNonEmpty = i
        }
        for (i in parts.indices) {
            val next = nextOf[i]
            if (next < 0 || parts[i] == "") continue
            val probe = "${parts[i]}/v"
            if (parts[next] == ":redacted" || redactSecretPairs(probe, ":redacted", null, "element") == probe) continue
            c?.let { it.n++ }
            parts[next] = ":redacted"
        }
        s = parts.joinToString("/")
        s = s.replace(MULTI_SLASH, "/")
        if (s.length > 1 && s.endsWith("/")) s = s.dropLast(1)
        if (s.isEmpty()) s = "/"
        // A plain name that decoding made URL-shaped (`%23/x` → `#/x`, `https%3A//x`) keeps that character encoded, so
        // the next pass reads it as a plain name again (D56 c).
        if (!urlShaped && isUrlShaped(s)) s = s.replace(LEADING_HASH, "%23").replace(LEADING_SCHEME_COLON, "$1%3A")
        return cutKey(s, screen = true)
    }

    private val MULTI_SLASH = Regex("/{2,}")
    private val MANY_SLASHES = Regex("/{5,}")
    private val LEADING_HASH = Regex("^#")
    private val LEADING_SCHEME_COLON = Regex("(?i)^([a-z][a-z0-9+.-]*):")
    private val KEY_TOKEN = Regex("[A-Za-z0-9@._%+-]{4,}")
    private val GLUED_ID = Regex("^([A-Za-z]+[-_])([0-9a-f]{6,}|[0-9]{3,})$", RegexOption.IGNORE_CASE)

    /** Element keys (backend `normalizeElementKey`): cards → `:redacted` first, then id-like tokens `:id`, secret ones `:redacted`. */
    fun normalizeElementKey(raw: String, c: Count? = null): String = fixedPoint(cutUnits(raw, MAX_TEXT_UNITS)) { elementKeyOnce(it, c) }

    private fun elementKeyOnce(raw: String, c: Count?): String {
        val trimmed = trimEdges(raw, lead = true, extra = true)
        if (isStructuralFallbackKey(trimmed)) return trimmed
        // Trimmed again after decoding (`%20id/pay`) and after the cut (D53 c).
        var key = trimEdges(nfc(percentDecode(trimmed)), lead = true, extra = true)
        // A card hidden behind a second encoding is found on the twice-decoded key (D49 b).
        // The deepest of three decodings that reveals a card, a pair or a key scheme token (D49 b, D58 c'), so
        // `password%25253D"x"` never ends as `:redacted"x"`.
        fun reveals(t: String) = hasCardNumber(t) || redactKeySchemes(redactSecretPairs(t, ":redacted", null, "element")) != t
        val twice = percentDecode(key)
        val thrice = percentDecode(twice)
        if (thrice != twice && reveals(thrice)) key = thrice else if (twice != key && reveals(twice)) key = twice
        cardSpans(key).takeIf { it.isNotEmpty() }?.let {
            key = replaceSpans(key, it, ":redacted")
            c?.let { k -> k.n += it.size }
        }
        // D57: the value of a secret pair (`id/password=hunter2x`, `a[data-pin=1234]`), then schemes in keys.
        key = redactKeySchemes(redactSecretPairs(key, ":redacted", c, "element"), c)
        val out = KEY_TOKEN.replace(key) { m ->
            val tok = m.value
            val g = GLUED_ID.find(tok)
            // A secret first (`otp-482913` is a code, not an id, D56 c); then ids glued to a word keep the word.
            when {
                isSecretSegment(tok) -> redacted(c)
                g != null && (g.groupValues[2].any { it in '0'..'9' } || g.groupValues[2].length >= 8) -> "${g.groupValues[1]}:id"
                isIdLike(tok) -> ":id"
                looksSensitive(tok) -> redacted(c)
                else -> tok
            }
        }
        return trimEdges(cutKey(out, screen = false), lead = true, extra = true)
    }

    /**
     * The web SDK's structural fallback `tag[role]:<8 hex>`: a position bucket,
     * kept whole (EA-10h), only for a real HTML/SVG tag from the allow-list
     * (D53 b). Android never produces this shape.
     */
    private val WEB_STRUCTURAL_KEY = Regex(
        "^(?:a|abbr|area|article|aside|audio|b|button|canvas|caption|circle|dd|details|dialog|div|dl|dt|em|figure|footer|form|g|h[1-6]|header|i|img|input|" +
            "label|li|main|nav|ol|option|p|path|picture|rect|section|select|small|span|strong|summary|svg|td|textarea|th|tr|ul|use|video)" +
            "(?:\\[[a-z]{1,20}\\])?:[0-9a-f]{8}$",
    )

    fun isStructuralFallbackKey(key: String): Boolean = WEB_STRUCTURAL_KEY.matches(key) && !hasCardNumber(key)

    /** Longest key in UTF-16 units (Kotlin `String.length`), the backend's unit (EA-10h). */
    const val KEY_MAX_UNITS = 200

    /** Cuts at [max] UTF-16 units without splitting a surrogate pair. */
    fun cutUtf16(value: String, max: Int = KEY_MAX_UNITS): String {
        if (value.length <= max) return value
        var end = max
        if (Character.isHighSurrogate(value[end - 1])) end -= 1
        return value.substring(0, end)
    }

    /**
     * Cuts at [max] UTF-16 units without splitting a surrogate pair or a
     * marker: a `:redacted`, `[REDACTED]` or `:id` the cut would split goes
     * whole (D53 c), so a cut never leaves `:redact` or `[REDAC`.
     */
    fun cutWhole(text: String, max: Int): String {
        if (text.length <= max) return text
        var end = cutUtf16(text, max).length
        for (m in listOf(":redacted", REDACTED, ":id")) {
            var i = text.indexOf(m)
            while (i in 0 until end) {
                if (i + m.length > end) end = i
                i = text.indexOf(m, i + 1)
            }
        }
        return text.substring(0, end)
    }

    /** Final step of both key normalizers: cut whole, then drop the trailing spaces (and `/` for screen keys) the cut exposes. */
    private fun cutKey(key: String, screen: Boolean): String {
        if (key.length <= KEY_MAX_UNITS) return key
        var out = cutWhole(key, KEY_MAX_UNITS)
        while (true) {
            val next = trimEdges(out, lead = false, extra = true)
            val trimmed = if (screen && next.length > 1 && next.endsWith("/")) next.dropLast(1) else next
            if (trimmed == out) break
            out = trimmed
        }
        return if (out.isEmpty() && screen) "/" else out
    }

    /**
     * A numeric property value (D49 d): an integer whose decimal string is a
     * card number (13–19 digits, Luhn) becomes `[REDACTED]`; other numbers
     * are kept as they are.
     */
    fun scrubNumber(value: Number): Any {
        val digits = when (value) {
            is Long, is Int, is Short, is Byte -> java.math.BigInteger.valueOf(value.toLong()).abs().toString()
            is java.math.BigInteger -> value.abs().toString()
            else -> {
                val d = value.toDouble()
                if (!d.isFinite() || d != Math.floor(d) || Math.abs(d) >= 1e20) return value
                java.math.BigDecimal(Math.abs(d)).toBigInteger().toString()
            }
        }
        return if (digits.length in MIN_CARD_DIGITS..MAX_CARD_DIGITS && luhn(digits)) REDACTED else value
    }

}
