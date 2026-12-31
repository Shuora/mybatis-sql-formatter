package io.github.shuora.mybatissqlformatter.xml

import io.github.shuora.mybatissqlformatter.compat.matchAtCompat
/**
 * Shared root/prolog parse point for a MyBatis mapper document (issue #35, ADR-0021).
 *
 * History: before #35 the plain-text carving of `<mapper>...</mapper>` was implemented three times:
 * [MapperXmlDetector] (detection gate), [MapperDocument] (XML anchor slices) and
 * [MapperTopLevelElements] (selection body region). A change to the root / prolog rule had to be
 * mirrored in all three places, and the gate, the XML anchor and the selection key could drift
 * silently. This type is the single implementation of that rule; each call site keeps its own
 * policy decision (root-name spelling, MyBatis evidence, close-tag case tolerance) and only
 * consumes the ranges, attributes and self-close flag reported here.
 *
 * Pure and IDE-free (ADR-0004): string scanning and regex only; no Project, PSI, VFS,
 * `CodeStyleSettings` or XML parser. Malformed input never throws: [parse] returns a [Miss]
 * carrying a [Miss.reason] instead of propagating an exception to the caller.
 */
internal sealed interface MapperEnvelope {

    /**
     * Root element located. Every offset is a character offset inside the parsed text and satisfies
     * `0 <= openStart < openEnd <= bodyEnd <= trailingStart <= text.length`; [closeStart] and
     * [closeEnd] are `null` when the root has no paired close tag (including a self-closing root).
     * The prolog region is `[0, openStart)`, the root open tag region is `[openStart, openEnd)`,
     * the body region is `[bodyStart, bodyEnd)`, the close tag region is `[closeStart, closeEnd)`
     * and the trailing tail starts at [trailingStart].
     */
    data class Present(
        /** Offset of the root open tag's `<`. */
        val openStart: Int,
        /** Offset just past the root open tag's `>`. */
        val openEnd: Int,
        /** Root tag name captured verbatim (case preserved), e.g. `mapper`. */
        val rootName: String,
        /** `true` when the open tag ended with `/>`. */
        val selfClosing: Boolean,
        /** Verbatim attribute body between the root name and the open tag's `>`. */
        val attributes: String,
        /** Offset where the root body starts (== [openEnd]). */
        val bodyStart: Int,
        /** Offset where the root body ends: close tag start, or [openEnd] when there is none. */
        val bodyEnd: Int,
        /** Offset of the close tag's `<`, or `null` when absent / self-closing. */
        val closeStart: Int?,
        /** Offset just past the close tag's `>`, or `null` when [closeStart] is null. */
        val closeEnd: Int?,
        /** Offset where the trailing tail starts: close tag end, or open tag end when no close. */
        val trailingStart: Int,
    ) : MapperEnvelope {

        /** Verbatim text before the root open tag (XML declaration, PI, comments, DOCTYPE, EOLs). */
        fun prolog(text: String): String = text.substring(0, openStart)

        /** Verbatim root open tag source, e.g. `<mapper namespace="com.example.Mapper">`. */
        fun openTag(text: String): String = text.substring(openStart, openEnd)

        /** Raw fragment between the root open tag and the root close tag. */
        fun body(text: String): String = text.substring(bodyStart, bodyEnd)

        /** Verbatim close tag source, or `null` when the root has no paired close tag. */
        fun closeTag(text: String): String? =
            if (closeStart != null && closeEnd != null) text.substring(closeStart, closeEnd) else null

        /** Anything after the root close tag (usually empty), preserved verbatim. */
        fun trailing(text: String): String = text.substring(trailingStart)

        /**
         * Raw value of attribute [name] in the root open tag (quotes stripped for quoted values),
         * or `null` when the attribute is absent. Entity decoding and non-blank trimming stay
         * outside this seam; the detector applies its own evidence rule on top.
         */
        fun attribute(name: String): String? {
            val regex = Regex(
                """\b""" + Regex.escape(name) + """\s*=\s*("[^"]*"|'[^']*'|[^\s>]+)""",
            )
            val match = regex.find(attributes) ?: return null
            val raw = match.groupValues[1]
            return when {
                raw.length >= 2 && (raw[0] == '"' || raw[0] == '\'') -> raw.substring(1, raw.length - 1)
                else -> raw
            }
        }
    }

    /**
     * No root element could be located. [reason] classifies the failure for diagnostics / tests;
     * call sites map it to their own fail-safe decision (detector `false`, XML anchor `null`,
     * selection fallback to whole file) and never rethrow.
     */
    data class Miss(val reason: Reason) : MapperEnvelope {
        sealed class Reason {
            /** Blank or whitespace-only text. */
            object EMPTY : Reason()

            /** After the prolog there is no element tag (or a leading close tag / malformed markup). */
            object NO_ROOT_MARKUP : Reason()

            /** The root open tag has no terminating `>`. */
            object ROOT_OPEN_UNCLOSED : Reason()

            /** The root open tag body hides a second `<` (a malformed tag the scanner must not anchor on). */
            object ROOT_TAG_CONTAINS_LT : Reason()
        }
    }

    companion object {
        private val ROOT_TAG = Regex("""<\s*([A-Za-z_][A-Za-z0-9_.-]*)""")
        private val DOCTYPE = Regex("""<!DOCTYPE\b[^>]*>""", RegexOption.IGNORE_CASE)

        /**
         * Splits [text] into the prolog / root open tag / body / close tag / trailing regions.
         * Never throws: malformed or non-XML input returns [Miss].
         */
        fun parse(text: String): MapperEnvelope {
            if (text.isBlank()) return Miss(Miss.Reason.EMPTY)

            val i = skipProlog(text, 0)
            if (i >= text.length || text[i] != '<') return Miss(Miss.Reason.NO_ROOT_MARKUP)
            if (i + 1 < text.length && text[i + 1] == '/') return Miss(Miss.Reason.NO_ROOT_MARKUP)

            val match = ROOT_TAG.matchAtCompat(text, i) ?: return Miss(Miss.Reason.NO_ROOT_MARKUP)
            val name = match.groupValues[1]
            val attrsStart = match.range.last + 1
            val close = text.indexOf('>', attrsStart)
            if (close < 0) return Miss(Miss.Reason.ROOT_OPEN_UNCLOSED)

            val attributes = text.substring(attrsStart, close)
            if (attributes.indexOf('<') >= 0) return Miss(Miss.Reason.ROOT_TAG_CONTAINS_LT)

            val selfClosing = attributes.trimEnd().endsWith("/")
            val openEnd = close + 1

            val closeMatch = Regex(
                "</" + Regex.escape(name) + """\s*>""",
                RegexOption.IGNORE_CASE,
            ).find(text, openEnd)

            return if (closeMatch == null) {
                Present(
                    openStart = i,
                    openEnd = openEnd,
                    rootName = name,
                    selfClosing = selfClosing,
                    attributes = attributes,
                    bodyStart = openEnd,
                    bodyEnd = openEnd,
                    closeStart = null,
                    closeEnd = null,
                    trailingStart = openEnd,
                )
            } else {
                val closeStart = closeMatch.range.first
                val closeEnd = closeMatch.range.last + 1
                Present(
                    openStart = i,
                    openEnd = openEnd,
                    rootName = name,
                    selfClosing = selfClosing,
                    attributes = attributes,
                    bodyStart = openEnd,
                    bodyEnd = closeStart,
                    closeStart = closeStart,
                    closeEnd = closeEnd,
                    trailingStart = closeEnd,
                )
            }
        }

        private fun skipProlog(text: String, from: Int): Int {
            var i = from
            while (i < text.length) {
                when {
                    text[i].isWhitespace() -> i++
                    text.startsWith("<?", i) -> {
                        val end = text.indexOf("?>", i)
                        if (end < 0) return text.length
                        i = end + 2
                    }
                    text.startsWith("<!--", i) -> {
                        val end = text.indexOf("-->", i)
                        if (end < 0) return text.length
                        i = end + 3
                    }
                    text.startsWith("<!DOCTYPE", i, ignoreCase = true) -> {
                        val match = DOCTYPE.matchAtCompat(text, i) ?: return text.length
                        i = match.range.last + 1
                    }
                    else -> return i
                }
            }
            return i
        }
    }
}
