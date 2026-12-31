package io.github.shuora.mybatissqlformatter.backfill

import io.github.shuora.mybatissqlformatter.compat.matchAtCompat
/**
 * Shared tokenizer behind the token-anchored backfill and the issue #52 Entity Guard
 * (spec #49 §5): both stages use this one token model. The Guard produces a `ParsedIsland` and
 * hands it to the backfill, so the Guard's per-token spelling table and the backfill's anchored
 * token indices stay aligned to that Guard-produced token list.
 *
 * This is an IDE-free plain-string seam (ADR-0004): no Project, PSI, `CodeStyleSettings` or
 * platform formatter appears here. Token kinds mirror the protected-span contract documented on
 * [TokenAnchoredBackfill]: placeholders, CDATA sections, XML comments, quoted attribute / SQL
 * string values and entity references are protected; every other token is an ordinary anchor.
 */
internal object AnchorTokenizer {

    /** Anchored token kind, unchanged from the original backfill grammar. */
    sealed class Kind {
        object TAG_NAME : Kind()
        object ATTR_NAME : Kind()
        object ATTR_VALUE : Kind()
        object PLACEHOLDER : Kind()
        object CDATA : Kind()
        object COMMENT : Kind()
        object ENTITY : Kind()
        object WORD : Kind()
        object NUMBER : Kind()
        object PUNCT : Kind()
    }

    /**
     * One anchored token. [start] / [end] are the half-open range of the token's own text in the
     * parsed input; [gapAfter] is the whitespace between this token and the next one (the leading
     * and trailing gaps of the whole island live on [ParsedIsland], not on a token).
     */
    data class AnchorToken(
        val kind: Kind,
        val text: String,
        var gapAfter: String = "",
        val start: Int,
        val end: Int,
    )

    /** Result of [parse]: leading / trailing island whitespace and the ordered anchored tokens. */
    class ParsedIsland(
        val leadingGap: String,
        val tokens: List<AnchorToken>,
        val trailingGap: String,
    )

    /**
     * One original entity spelling restored onto an engine-facing token after backfill.
     * [offsetInToken] is the 0-based character offset inside the rebuilt token text where the single
     * decoded character sits; several anchors can share one token (e.g. decoded `<>` holds two).
     */
    data class TokenSpelling(val offsetInToken: Int, val spell: String)

    val ENTITY = Regex("&#\\d+;|&#x[0-9a-fA-F]+;|&[A-Za-z][A-Za-z0-9]*;")

    private val OPERATORS = listOf(
        ">=", "<=", "<>", "!=", "||", "&&", "->", ":=", "::",
        "*", ",", ";", "(", ")", "+", "-", "/", "=", "<", ">", "?",
        "|", "&", "!", ".", "%",
    )

    /** Lowercase entity reference name (`lt`, `gt`, `amp`, `#10`, `#x41`, ...) or `null` when not an entity. */
    fun entityName(text: String): String? {
        if (!ENTITY.matches(text)) return null
        return text.removePrefix("&").removeSuffix(";").lowercase()
    }

    private fun isNameChar(c: Char): Boolean =
        c.isLetterOrDigit() || c == '_' || c == '-' || c == '.'

    fun parse(input: String): ParsedIsland {
        val tokens = mutableListOf<AnchorToken>()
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

        fun emitOperatorOrPunct() {
            val start = i
            val op = OPERATORS.firstOrNull { input.startsWith(it, i) }
            if (op != null) {
                tokens += AnchorToken(Kind.PUNCT, op, start = start, end = start + op.length)
                i += op.length
            } else {
                tokens += AnchorToken(Kind.PUNCT, input[i].toString(), start = start, end = start + 1)
                i++
            }
        }

        // A `<` opens a tag only when it starts `</` or a tag name; inside a decoded SQL island
        // `<` / `<=` / `<>` are comparison operators and must stay ordinary PUNCT anchors.
        fun isTagStart(): Boolean {
            if (input.startsWith("</", i)) return true
            val next = input.getOrNull(i + 1) ?: return false
            return next.isLetter() || next == '_' || next == ':'
        }

        fun parseTag() {
            val subtokens = mutableListOf<AnchorToken>()
            fun emit(kind: Kind, text: String, precedingGap: String, start: Int, end: Int) {
                if (subtokens.isNotEmpty()) subtokens.last().gapAfter = precedingGap
                subtokens += AnchorToken(kind, text, start = start, end = end)
            }

            val openingStart = i
            val opening = if (input.startsWith("</", i)) {
                i += 2
                "</"
            } else {
                i++
                "<"
            }
            subtokens += AnchorToken(Kind.PUNCT, opening, start = openingStart, end = i)

            val nameStart = i
            while (i < n && isNameChar(input[i])) i++
            emit(Kind.TAG_NAME, input.substring(nameStart, i), "", nameStart, i)

            while (i < n) {
                val gap = consumeWs()
                if (i >= n) break
                val c = input[i]
                if (c == '>') {
                    emit(Kind.PUNCT, ">", gap, i, i + 1)
                    i++
                    break
                }
                if (c == '/' && input.getOrNull(i + 1) == '>') {
                    emit(Kind.PUNCT, "/>", gap, i, i + 2)
                    i += 2
                    break
                }
                if (c == '/') {
                    i++
                    continue
                }

                val attrStart = i
                while (i < n && isNameChar(input[i])) i++
                emit(Kind.ATTR_NAME, input.substring(attrStart, i), gap, attrStart, i)

                var attrGap = consumeWs()
                if (input.getOrNull(i) == '=') {
                    emit(Kind.PUNCT, "=", attrGap, i, i + 1)
                    i++
                    attrGap = consumeWs()
                    if (input[i] == '\'' || input[i] == '"') {
                        val valueStart = i
                        val value = readQuoted()
                        emit(Kind.ATTR_VALUE, value, attrGap, valueStart, i)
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
                    val start = i
                    val end = input.indexOf("]]>", i + 9)
                    val endIndex = if (end < 0) n else end + 3
                    tokens += AnchorToken(Kind.CDATA, input.substring(start, endIndex), start = start, end = endIndex)
                    i = endIndex
                }
                input.startsWith("<!--", i) -> {
                    val start = i
                    val end = input.indexOf("-->", i + 4)
                    val endIndex = if (end < 0) n else end + 3
                    tokens += AnchorToken(Kind.COMMENT, input.substring(start, endIndex), start = start, end = endIndex)
                    i = endIndex
                }
                input[i] == '<' -> {
                    if (isTagStart()) parseTag() else emitOperatorOrPunct()
                }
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
                    tokens += AnchorToken(Kind.PLACEHOLDER, input.substring(start, i), start = start, end = i)
                }
                input[i] == '&' -> {
                    val start = i
                    val match = ENTITY.matchAtCompat(input, i)
                    if (match != null) {
                        tokens += AnchorToken(Kind.ENTITY, match.value, start = match.range.first, end = match.range.last + 1)
                        i = match.range.last + 1
                    } else {
                        tokens += AnchorToken(Kind.PUNCT, "&", start = start, end = start + 1)
                        i++
                    }
                }
                input[i] == '\'' || input[i] == '"' -> {
                    val start = i
                    val value = readQuoted()
                    tokens += AnchorToken(Kind.ATTR_VALUE, value, start = start, end = i)
                }
                input[i].isDigit() -> {
                    val start = i
                    while (i < n && input[i].isDigit()) i++
                    if (input.getOrNull(i) == '.' && input.getOrNull(i + 1)?.isDigit() == true) {
                        i++
                        while (i < n && input[i].isDigit()) i++
                    }
                    tokens += AnchorToken(Kind.NUMBER, input.substring(start, i), start = start, end = i)
                }
                input[i].isLetter() || input[i] == '_' -> {
                    val start = i
                    while (i < n && (input[i].isLetterOrDigit() || input[i] == '_')) i++
                    tokens += AnchorToken(Kind.WORD, input.substring(start, i), start = start, end = i)
                }
                else -> emitOperatorOrPunct()
            }
        }

        if (tokens.isEmpty()) return ParsedIsland("", emptyList(), input)
        return ParsedIsland(leadingGap, tokens, trailingGap)
    }
}
