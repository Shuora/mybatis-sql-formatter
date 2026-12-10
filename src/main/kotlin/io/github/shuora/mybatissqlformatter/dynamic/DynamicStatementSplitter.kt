package io.github.shuora.mybatissqlformatter.dynamic

/**
 * Plain-text scanner that carves one statement body into alternating [SqlIslandPart] and
 * [BoundaryTagPart] segments (issue #17, ADR-0016).
 *
 * The scanner deliberately avoids any XML parser, PSI or Project: it recognizes open / close /
 * self-closing boundary tags, quoted attribute values (so a `>` inside an OGNL expression such as
 * `test="age > 18"` does not end the tag early), nested dynamic tags, whitespace-only gaps between
 * tags, CDATA sections and XML comments. A `<` followed by a space, digit, `=` or `>` is a SQL
 * comparison operator, not a tag start.
 *
 * Opaque reference elements (issue #21, `<include>` and its `<property>` children) are carved as a
 * sequence of [OpaquePart]s: their interior never becomes a SQL island, their tag and attribute
 * bytes never reach the SQL engine, and the scanner does not resolve the `refid` against any
 * `<sql>` fragment — no referenced file or mapper statement is read.
 *
 * SQL-bearing elements (issue #24, `<selectKey>`) are carved as one [NestedStatementPart]: their
 * interior is an independent nested statement the assembler formats through its own strict
 * statement-body pipeline; the scanner does not scan the nested interior markup inline.
 *
 * Conservative failure contract: anything the scanner cannot place on the supported registry path —
 * a deferred / unregistered tag, an XML comment, unbalanced or mismatched nesting, or malformed
 * markup (including an unclosed CDATA section) — produces a [SplitResult.Rejected], and the caller
 * keeps the whole statement body untouched. A closed CDATA section is carved as an [OpaquePart]
 * instead: its exact source slice is copied verbatim and its interior never reaches the SQL engine.
 * The scanner never returns a partial carving that the assembler could apply.
 */
internal object DynamicStatementSplitter {

    fun split(body: String): SplitResult {
        val parts = mutableListOf<DynamicPart>()
        val stack = mutableListOf<String>()
        var i = 0
        val n = body.length
        var depth = 0
        var islandStart = 0

        fun flushIsland(end: Int) {
            val raw = body.substring(islandStart, end)
            if (raw.any { !it.isWhitespace() }) parts += SqlIslandPart(raw, depth)
        }

        while (i < n) {
            when {
                body.startsWith("<![CDATA[", i, ignoreCase = true) -> {
                    val close = body.indexOf(CDATA_CLOSE, i)
                    if (close < 0) {
                        return SplitResult.Rejected(
                            RejectReason.MALFORMED,
                            "unclosed CDATA section at offset $i; the statement stays untouched.",
                        )
                    }
                    val source = body.substring(i, close + CDATA_CLOSE.length)
                    flushIsland(i)
                    parts += OpaquePart(source, OpaqueKind.CDATA, depth)
                    i = close + CDATA_CLOSE.length
                    islandStart = i
                }

                body.startsWith("<!--", i) -> {
                    return SplitResult.Rejected(
                        RejectReason.XML_COMMENT,
                        "XML comment at offset $i is deferred; the statement stays untouched.",
                    )
                }

                body.startsWith("<!", i) -> {
                    return SplitResult.Rejected(
                        RejectReason.MALFORMED,
                        "unrecognized markup declaration at offset $i; the statement stays untouched.",
                    )
                }

                body.startsWith("</", i) -> {
                    val tag = readCloseTag(body, i)
                        ?: return malformed(i, "close tag")
                    flushIsland(i)
                    val descriptor = DynamicTagRegistry.descriptorOf(tag.name)
                        ?: return deferredTag(tag.name, i)
                    if (stack.isEmpty() || stack.last() != tag.name) {
                        return SplitResult.Rejected(
                            RejectReason.MALFORMED,
                            "close </${tag.name}> at offset $i does not match the open tag stack " +
                                "[${stack.joinToString()}]; the statement stays untouched.",
                        )
                    }
                    stack.removeAt(stack.lastIndex)
                    depth--
                    parts += BoundaryTagPart(tag.source, descriptor, TagKind.CLOSE, depth)
                    i = tag.end
                    islandStart = i
                }

                isOpenTagStart(body, i) -> {
                    val tag = readOpenTag(body, i)
                        ?: return malformed(i, "open tag")
                    val descriptor = DynamicTagRegistry.descriptorOf(tag.name)
                        ?: return deferredTag(tag.name, i)
                    if (!descriptor.supported) {
                        return SplitResult.Rejected(
                            reason = RejectReason.DEFERRED_TAG,
                            detail = "tag <${tag.name}> at offset $i is deferred: ${descriptor.followUp}",
                            tagName = tag.name,
                            offset = i,
                        )
                    }
                    flushIsland(i)
                    when (descriptor.family) {
                        DynamicTagFamily.OPAQUE -> {
                            if (tag.selfClose) {
                                parts += OpaquePart(tag.source, OpaqueKind.OPAQUE_TAG, depth)
                                i = tag.end
                            } else {
                                val element = readOpaqueElement(body, tag, depth)
                                    ?: return malformed(i, "opaque <${tag.name}>")
                                parts += element.parts
                                i = element.end
                            }
                        }
                        DynamicTagFamily.SQL_BEARING -> {
                            if (tag.selfClose) {
                                parts += NestedStatementPart(tag.source, "", "", descriptor, depth)
                                i = tag.end
                            } else {
                                val close = readBearingClose(body, tag.end, tag.name)
                                    ?: return malformed(i, "close tag of <${tag.name}>")
                                val interior = body.substring(tag.end, close.start)
                                parts += NestedStatementPart(tag.source, interior, close.source, descriptor, depth)
                                i = close.end
                            }
                        }
                        else -> {
                            if (tag.selfClose) {
                                parts += BoundaryTagPart(tag.source, descriptor, TagKind.SELF_CLOSE, depth)
                            } else {
                                parts += BoundaryTagPart(tag.source, descriptor, TagKind.OPEN, depth)
                                stack += tag.name
                                depth++
                            }
                            i = tag.end
                        }
                    }
                    islandStart = i
                }

                else -> i++
            }
        }

        flushIsland(n)
        if (stack.isNotEmpty()) {
            return SplitResult.Rejected(
                RejectReason.MALFORMED,
                "unclosed boundary tag(s): ${stack.joinToString(", ")}; the statement stays untouched.",
            )
        }
        return SplitResult.Parts(parts)
    }

    private data class ReadTag(
        val source: String,
        val name: String,
        val selfClose: Boolean,
        val end: Int,
    )

    private data class OpaqueRead(val parts: List<DynamicPart>, val end: Int)

    /**
     * Consumes a non-self-closing opaque element: its open tag, the `<property/>` children allowed
     * inside it and its close tag, each kept as a verbatim [OpaquePart]. Anything else — raw text, a
     * non-`property` child tag, a non-self-closing `property`, or a missing / mismatched close tag —
     * is malformed and leaves the whole statement untouched.
     */
    private fun readOpaqueElement(s: String, open: ReadTag, depth: Int): OpaqueRead? {
        val parts = mutableListOf<DynamicPart>()
        parts += OpaquePart(open.source, OpaqueKind.OPAQUE_TAG, depth)
        var cursor = open.end
        val n = s.length

        while (true) {
            while (cursor < n && s[cursor].isWhitespace()) cursor++
            if (cursor >= n) return null

            if (s.startsWith("</", cursor)) {
                val close = readCloseTag(s, cursor) ?: return null
                if (close.name != open.name) return null
                parts += OpaquePart(close.source, OpaqueKind.OPAQUE_TAG, depth)
                return OpaqueRead(parts, close.end)
            }

            if (isOpenTagStart(s, cursor)) {
                val child = readOpenTag(s, cursor) ?: return null
                if (child.name != "property" || !child.selfClose) return null
                parts += OpaquePart(child.source, OpaqueKind.OPAQUE_TAG, depth + 1)
                cursor = child.end
                continue
            }

            return null
        }
    }

    private data class CloseSlice(val source: String, val start: Int, val end: Int)

    /**
     * Locates the matching close tag of a SQL-bearing element opened at [ReadTag.end] (`start`); the
     * close tag carries no attributes, and the interior is deliberately not scanned as markup here.
     */
    private fun readBearingClose(s: String, start: Int, name: String): CloseSlice? {
        var i = start
        val prefix = "</$name"
        while (i < s.length) {
            if (s.startsWith(prefix, i, ignoreCase = true)) {
                var j = i + prefix.length
                if (j < s.length && !s[j].isWhitespace() && s[j] != '>') {
                    i++
                    continue
                }
                while (j < s.length && s[j].isWhitespace()) j++
                if (j < s.length && s[j] == '>') {
                    return CloseSlice(s.substring(i, j + 1), i, j + 1)
                }
                return null
            }
            i++
        }
        return null
    }

    private fun isOpenTagStart(s: String, i: Int): Boolean {
        if (s[i] != '<') return false
        val next = s.getOrNull(i + 1) ?: return false
        return next.isLetter() || next == '_'
    }

    private fun readOpenTag(s: String, start: Int): ReadTag? {
        var i = start + 1
        val nameStart = i
        while (i < s.length && isNameChar(s[i])) i++
        val name = s.substring(nameStart, i).lowercase()
        if (name.isEmpty()) return null

        var quote: Char? = null
        while (i < s.length) {
            val c = s[i]
            if (quote != null) {
                if (c == quote) quote = null
                i++
                continue
            }
            when {
                c == '\'' || c == '"' -> {
                    quote = c
                    i++
                }
                c == '>' -> {
                    var close = i - 1
                    while (close > nameStart && s[close].isWhitespace()) close--
                    val selfClose = s[close] == '/'
                    return ReadTag(s.substring(start, i + 1), name, selfClose, i + 1)
                }
                else -> i++
            }
        }
        return null
    }

    private fun readCloseTag(s: String, start: Int): ReadTag? {
        var i = start + 2
        val nameStart = i
        while (i < s.length && isNameChar(s[i])) i++
        val name = s.substring(nameStart, i).lowercase()
        if (name.isEmpty()) return null
        while (i < s.length && s[i].isWhitespace()) i++
        if (i >= s.length || s[i] != '>') return null
        return ReadTag(s.substring(start, i + 1), name, false, i + 1)
    }

    private fun isNameChar(c: Char): Boolean =
        c.isLetterOrDigit() || c == '_' || c == '-' || c == '.'

    private fun malformed(offset: Int, what: String): SplitResult.Rejected =
        SplitResult.Rejected(
            RejectReason.MALFORMED,
            "malformed $what at offset $offset; the statement stays untouched.",
        )

    private fun deferredTag(name: String, offset: Int): SplitResult.Rejected {
        val descriptor = DynamicTagRegistry.descriptorOf(name)
        val detail = if (descriptor != null) {
            "tag <$name> at offset $offset is deferred: ${descriptor.followUp}"
        } else {
            "unregistered markup <$name> at offset $offset; add it to DynamicTagRegistry before claiming it."
        }
        return SplitResult.Rejected(
            reason = RejectReason.DEFERRED_TAG,
            detail = detail,
            tagName = name,
            offset = offset,
        )
    }

    private const val CDATA_CLOSE = "]]>"
}
