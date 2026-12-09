package io.github.shuora.mybatissqlformatter.backfill

/**
 * Token-anchored backfill tool for issue #11 (spec #1, "Two-Layer Formatting": backfill anchors
 * on the token sequence, never on line numbers or character offsets).
 *
 * Given an [original] fragment as extracted from the source Mapper XML and a [formatted] fragment
 * produced by the platform XML / SQL formatter, the backfill rewrites the formatted whitespace
 * back onto the original text while keeping every anchored token's text character-for-character
 * unchanged. Anchoring is by ordered token sequence: repeated tokens are matched first-to-first,
 * in document order.
 *
 * Safety contract (the failure default is "leave the original untouched"):
 *  * If the two token sequences differ in count, kind, or token text, [backfill] returns a typed
 *    [BackfillResult.Failure] carrying the untouched [BackfillResult.originalText]. No partial
 *    write happens: a caller either applies [BackfillResult.Success.text] as a whole, or keeps
 *    the original region. There is no path that writes a slice of the formatted fragment.
 *  * Protected spans are compared verbatim and must not be rewritten: `#{...}` / `${...}`
 *    placeholder bodies, CDATA sections, XML comments, quoted attribute values (OGNL expressions
 *    and SQL string literals), and XML entity references.
 *  * Whitespace is the only free-to-change gap: indentation, line breaks and inter-token spacing
 *    come from the formatted fragment; leading and trailing whitespace of the region belong to
 *    the surrounding document and are preserved from the original. Adopted gaps keep the original
 *    region's dominant line ending (LF or CRLF).
 *
 * This is the IDE-free pure-function seam (ADR-0004): no Project, PSI, `CodeStyleSettings` or
 * platform formatter appears here; inputs and outputs are plain strings. Applying the result to
 * a document happens later, inside a write command action, by the ReformatCode entry point.
 *
 * Token-text comparison follows the [BackfillPolicy]: [BackfillPolicy.STRICT] (#11 baseline)
 * requires exact equality for every anchored token; [BackfillPolicy.SQL_WORD_CASE] (issue #15)
 * additionally permits an ordinary WORD token to differ by letter case only, adopting the formatted
 * WORD text. Protected spans and every other token kind remain strict under both policies.
 */
object TokenAnchoredBackfill {

    /**
     * Aligns [original] and [formatted] by anchored token sequence.
     *
     * @return [BackfillResult.Success] with the backfilled text, or [BackfillResult.Failure]
     *   whose [BackfillResult.originalText] is the original fragment untouched.
     */
    fun backfill(original: String, formatted: String): BackfillResult =
        backfill(original, formatted, BackfillPolicy.STRICT)

    /**
     * Aligns [original] and [formatted] by anchored token sequence under the given [policy].
     *
     * @return [BackfillResult.Success] with the backfilled text, or [BackfillResult.Failure]
     *   whose [BackfillResult.originalText] is the original fragment untouched.
     */
    fun backfill(original: String, formatted: String, policy: BackfillPolicy): BackfillResult {
        val orig = parse(original)
        val fmt = parse(formatted)
        val adoptFormattedText = BooleanArray(orig.tokens.size)

        if (orig.tokens.size != fmt.tokens.size) {
            return BackfillResult.Failure(
                reason = FailureReason.TOKEN_COUNT_MISMATCH,
                tokenIndex = -1,
                expected = null,
                actual = null,
                message = "Backfill anchor failed: original has ${orig.tokens.size} anchored token(s), " +
                    "formatted has ${fmt.tokens.size}; keeping the original fragment.",
                originalText = original,
            )
        }
        if (orig.tokens.isEmpty()) {
            return BackfillResult.Success(text = original, originalText = original)
        }

        for (i in orig.tokens.indices) {
            val o = orig.tokens[i]
            val f = fmt.tokens[i]
            when {
                o.kind != f.kind -> return failure(
                    FailureReason.TOKEN_KIND_MISMATCH, i, o.text, f.text, original,
                    "token kind mismatch at anchored position $i: original ${o.kind} '${o.text}', " +
                        "formatted ${f.kind} '${f.text}'; keeping the original fragment.",
                )
                o.text != f.text -> {
                    val caseOnlyWordRewrite = policy.allowWordCaseRewrite &&
                        o.kind == Kind.WORD &&
                        o.text.equals(f.text, ignoreCase = true)
                    when {
                        caseOnlyWordRewrite -> adoptFormattedText[i] = true
                        o.kind in PROTECTED_KINDS -> return failure(
                            FailureReason.PROTECTED_SPAN_MISMATCH, i, o.text, f.text, original,
                            "protected span mismatch at anchored position $i (${o.kind}): original '${o.text}', " +
                                "formatted '${f.text}'; keeping the original fragment.",
                        )
                        else -> return failure(
                            FailureReason.TOKEN_TEXT_MISMATCH, i, o.text, f.text, original,
                            "token text mismatch at anchored position $i (${o.kind}): original '${o.text}', " +
                                "formatted '${f.text}'; keeping the original fragment.",
                        )
                    }
                }
            }
        }

        val eol = if (original.contains("\r\n")) "\r\n" else "\n"
        val text = buildString {
            append(orig.leadingGap)
            orig.tokens.forEachIndexed { index, originalToken ->
                append(if (adoptFormattedText[index]) fmt.tokens[index].text else originalToken.text)
                val gap = if (index == orig.tokens.lastIndex) {
                    orig.trailingGap
                } else {
                    normalizeEol(fmt.tokens[index].gapAfter, eol)
                }
                append(gap)
            }
        }
        return BackfillResult.Success(text = text, originalText = original)
    }

    /**
     * Backfill that throws on mismatch instead of returning a result. Preferred only where the
     * caller already runs inside a command and treats any anchor failure as a hard abort; the
     * thrown [BackfillMismatchException] exposes the typed [BackfillResult.Failure].
     */
    fun requireBackfill(original: String, formatted: String): String = when (val result = backfill(original, formatted)) {
        is BackfillResult.Success -> result.text
        is BackfillResult.Failure -> throw BackfillMismatchException(result)
    }

    private fun failure(
        reason: FailureReason,
        tokenIndex: Int,
        expected: String?,
        actual: String?,
        original: String,
        message: String,
    ) = BackfillResult.Failure(reason, tokenIndex, expected, actual, message, original)

    private fun normalizeEol(gap: String, eol: String): String =
        gap.replace("\r\n", "\n").replace("\n", eol)

    private val PROTECTED_KINDS = setOf(
        Kind.PLACEHOLDER,
        Kind.CDATA,
        Kind.COMMENT,
        Kind.ATTR_VALUE,
        Kind.ENTITY,
    )

    // --- Tokenization ----------------------------------------------------------

    private enum class Kind {
        TAG_NAME,
        ATTR_NAME,
        ATTR_VALUE,
        PLACEHOLDER,
        CDATA,
        COMMENT,
        ENTITY,
        WORD,
        NUMBER,
        PUNCT,
    }

    private data class Token(
        val kind: Kind,
        val text: String,
        var gapAfter: String = "",
    )

    private class Parsed(
        val leadingGap: String,
        val tokens: List<Token>,
        val trailingGap: String,
    )

    private val ENTITY = Regex("&#\\d+;|&#x[0-9a-fA-F]+;|&[A-Za-z][A-Za-z0-9]*;")
    private val OPERATORS = listOf(
        ">=", "<=", "<>", "!=", "||", "&&", "->", ":=", "::",
        "*", ",", ";", "(", ")", "+", "-", "/", "=", "<", ">", "?",
        "|", "&", "!", ".", "%",
    )

    private fun isNameChar(c: Char): Boolean =
        c.isLetterOrDigit() || c == '_' || c == '-' || c == '.'

    private fun parse(input: String): Parsed {
        val tokens = mutableListOf<Token>()
        var i = 0
        val n = input.length

        fun consumeWs(): String {
            val start = i
            while (i < n && input[i].isWhitespace()) i++
            return input.substring(start, i)
        }

        fun readQuoted(): String {
            val quote = input[i]
            val start = i
            i++
            while (i < n) {
                val c = input[i]
                when {
                    c == '\\' -> i += 2
                    c == quote -> {
                        if (input.getOrNull(i + 1) == quote) {
                            i += 2 // doubled quote, SQL string escape ('')
                        } else {
                            i++
                            break
                        }
                    }
                    else -> i++
                }
            }
            return input.substring(start, minOf(i, n))
        }

        fun parseTag() {
            val subtokens = mutableListOf<Token>()
            fun emit(kind: Kind, text: String, precedingGap: String) {
                if (subtokens.isNotEmpty()) subtokens.last().gapAfter = precedingGap
                subtokens += Token(kind, text)
            }

            val opening = if (input.startsWith("</", i)) {
                i += 2
                "</"
            } else {
                i++
                "<"
            }
            subtokens += Token(Kind.PUNCT, opening)

            val nameStart = i
            while (i < n && isNameChar(input[i])) i++
            emit(Kind.TAG_NAME, input.substring(nameStart, i), "")

            while (i < n) {
                val gap = consumeWs()
                if (i >= n) break
                val c = input[i]
                if (c == '>') {
                    emit(Kind.PUNCT, ">", gap)
                    i++
                    break
                }
                if (c == '/' && input.getOrNull(i + 1) == '>') {
                    emit(Kind.PUNCT, "/>", gap)
                    i += 2
                    break
                }
                if (c == '/') {
                    i++
                    continue
                }

                val attrStart = i
                while (i < n && isNameChar(input[i])) i++
                emit(Kind.ATTR_NAME, input.substring(attrStart, i), gap)

                var attrGap = consumeWs()
                if (input.getOrNull(i) == '=') {
                    emit(Kind.PUNCT, "=", attrGap)
                    i++
                    attrGap = consumeWs()
                    if (input[i] == '\'' || input[i] == '"') {
                        emit(Kind.ATTR_VALUE, readQuoted(), attrGap)
                    }
                }
            }
            tokens += subtokens
        }

        val leadingGap = consumeWs()
        var trailingGap = ""
        while (i < n) {
            val gap = consumeWs()
            if (i >= n) {
                trailingGap = gap
                break
            }
            if (tokens.isNotEmpty()) tokens.last().gapAfter = gap

            when {
                input.startsWith("<![CDATA[", i) -> {
                    val end = input.indexOf("]]>", i + 9)
                    val endIndex = if (end < 0) n else end + 3
                    tokens += Token(Kind.CDATA, input.substring(i, endIndex))
                    i = endIndex
                }
                input.startsWith("<!--", i) -> {
                    val end = input.indexOf("-->", i + 4)
                    val endIndex = if (end < 0) n else end + 3
                    tokens += Token(Kind.COMMENT, input.substring(i, endIndex))
                    i = endIndex
                }
                input[i] == '<' -> parseTag()
                (input[i] == '#' || input[i] == '$') && input.getOrNull(i + 1) == '{' -> {
                    val start = i
                    i += 2
                    var depth = 1
                    while (i < n && depth > 0) {
                        when (input[i]) {
                            '{' -> depth++
                            '}' -> depth--
                        }
                        i++
                    }
                    tokens += Token(Kind.PLACEHOLDER, input.substring(start, i))
                }
                input[i] == '&' -> {
                    val match = ENTITY.find(input, i)
                    if (match != null) {
                        tokens += Token(Kind.ENTITY, match.value)
                        i = match.range.last + 1
                    } else {
                        tokens += Token(Kind.PUNCT, "&")
                        i++
                    }
                }
                input[i] == '\'' || input[i] == '"' -> tokens += Token(Kind.ATTR_VALUE, readQuoted())
                input[i].isDigit() -> {
                    val start = i
                    while (i < n && input[i].isDigit()) i++
                    if (input.getOrNull(i) == '.' && input.getOrNull(i + 1)?.isDigit() == true) {
                        i++
                        while (i < n && input[i].isDigit()) i++
                    }
                    tokens += Token(Kind.NUMBER, input.substring(start, i))
                }
                input[i].isLetter() || input[i] == '_' -> {
                    val start = i
                    while (i < n && (input[i].isLetterOrDigit() || input[i] == '_')) i++
                    tokens += Token(Kind.WORD, input.substring(start, i))
                }
                else -> {
                    val op = OPERATORS.firstOrNull { input.startsWith(it, i) }
                    if (op != null) {
                        tokens += Token(Kind.PUNCT, op)
                        i += op.length
                    } else {
                        tokens += Token(Kind.PUNCT, input[i].toString())
                        i++
                    }
                }
            }
        }

        if (tokens.isEmpty()) return Parsed("", emptyList(), input)
        return Parsed(leadingGap, tokens, trailingGap)
    }
}

/** Result of [TokenAnchoredBackfill.backfill]: either backfilled text, or a typed anchor failure. */
sealed interface BackfillResult {
    /** The original fragment, untouched. A caller keeps this on failure; a success keeps it for reference. */
    val originalText: String

    /** Backfill succeeded: [text] is the region to apply, as a whole, inside a write command. */
    data class Success(
        val text: String,
        override val originalText: String,
    ) : BackfillResult

    /**
     * Anchor failure: the token sequences differ and no slice of [formatted] was applied.
     * [originalText] is the only text the caller may keep; [tokenIndex] is the first aligned
     * position where the mismatch was detected, or `-1` for a count mismatch.
     */
    data class Failure(
        val reason: FailureReason,
        val tokenIndex: Int,
        val expected: String?,
        val actual: String?,
        val message: String,
        override val originalText: String,
    ) : BackfillResult
}

/** Why a token-anchored backfill refused to apply the formatted fragment. */
enum class FailureReason {
    /** formatted has fewer or more anchored tokens than the original (token added or removed). */
    TOKEN_COUNT_MISMATCH,

    /** Aligned anchored tokens belong to different token kinds (e.g. placeholder vs punctuation). */
    TOKEN_KIND_MISMATCH,

    /** A protected span (`#{}` / `${}` / CDATA / comment / quoted value / entity) was rewritten. */
    PROTECTED_SPAN_MISMATCH,

    /** An ordinary anchored token (tag name, attribute name, identifier, keyword, number, punctuation) differs. */
    TOKEN_TEXT_MISMATCH,
}

/** Typed, catchable failure thrown by [TokenAnchoredBackfill.requireBackfill]; exposes the [failure]. */
class BackfillMismatchException(
    val failure: BackfillResult.Failure,
) : IllegalStateException(failure.message)
