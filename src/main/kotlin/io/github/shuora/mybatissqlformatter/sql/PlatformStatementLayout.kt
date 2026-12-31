package io.github.shuora.mybatissqlformatter.sql

import io.github.shuora.mybatissqlformatter.compat.mapIndexedCompat
import io.github.shuora.mybatissqlformatter.compat.matchAtCompat
import io.github.shuora.mybatissqlformatter.xml.XmlTagScan

/**
 * Whole-statement platform layout (spec #64, tickets #65 / #66).
 *
 * The platform SQL formatter lays out a complete statement according to `Code Style | SQL`, but it
 * only understands SQL: boundary tags (`<where>`, `<if>`, `<foreach>`, …) are XML and have to leave
 * the text before it runs. This object turns one Statement Element body into a single SQL text the
 * platform can format, and puts the tags back afterwards:
 *
 *  * every boundary tag is replaced by a unique block-comment marker, so the formatter keeps its
 *    position without parsing it;
 *  * container tags that stand for a SQL clause (`<where>`, `<set>`, `<trim prefix/suffix>`,
 *    `<foreach open/close>`) also contribute their SQL token — a ghost fragment — so the clause is
 *    laid out as the real SQL clause it will be at run time;
 *  * the MyBatis prefix override (`<where>` strips a leading `AND` / `OR`; `<trim
 *    prefixOverrides="or">` strips its listed prefixes) is applied to the first SQL content of the
 *    container so the formatter sees valid SQL (`where x = 1`, not `where and x = 1`); the stripped
 *    keyword is put back before that content after formatting, so the document keeps every token;
 *  * XML comments, CDATA sections and leaf tags (`<include>`, `<bind>`, `<selectKey>`) travel as one
 *    opaque marker each (CDATA / comment continuations keep their original bytes and do not take the
 *    base indent); leaf tags keep their original text on the way back;
 *  * MyBatis `#{}` / `${}` placeholders are masked to identifier sentinels; `&lt;` / `&gt;` /
 *    `&amp;` are decoded for the engine and re-encoded by character origin, because the SQL parser
 *    splits raw entity text across lines;
 *  * the engine text is canonicalised: every line starts at column 0 before a positive base is
 *    added, because the platform formatter leaves a zero-indented comment line untouched and keeps
 *    comment columns relative to the input, which would make a second pass drift;
 *  * after formatting the markers are validated (every marker exactly once, in order), ghost tokens
 *    are removed, and each marker is replaced by its tag at the column the platform chose. A marker
 *    that the formatter put on its own line yields an own-line tag at that line's indentation; a
 *    marker left inline with SQL yields an inline tag without a new line break.
 *
 * The object is IDE-free pure text logic; it never calls the formatter itself. [build] returning
 * `null` and [weld] returning [WeldResult.Rejected] mean the statement must take the fallback path
 * (the 0.4.x own rules): unrecognised nested XML, missing ghost attributes, marker inventory lost,
 * duplicated or reordered, ghost token lost, or output byte-identical to input. [WeldResult.RestoreFailed]
 * means the platform output cannot restore placeholders / entities / prefix overrides: the caller
 * keeps that statement's XML slice untouched (`ISLAND_PRESERVED`) instead of falling back.
 */
internal object PlatformStatementLayout {

    private val CONTAINER_TAGS = setOf("where", "set", "trim", "choose", "if", "foreach", "when", "otherwise")
    private val BRANCH_TAGS = setOf("if", "choose", "when", "otherwise")
    private val LEAF_TAGS = setOf("include", "bind", "selectkey")

    private const val MARKER_TAIL = "__*/"
    /** Sentinel marking a continuation line of a verbatim opaque marker (CDATA / XML comment). */
    private const val OPAQUE_CONTINUATION = '\u0001'
    private const val ENGINE_BASE = "    "
    private val ATTRIBUTE = Regex("""([A-Za-z_:][\w:.-]*)\s*=\s*"([^"]*)"""")
    private val WHITESPACE = Regex("""\s+""")
    private val LEADING_TOKEN = Regex("""^(\s*)([A-Za-z_][A-Za-z0-9_]*)([ \t]*)""")

    internal sealed class Origin {
        object LT : Origin()
        object GT : Origin()
        object AMP : Origin()
        object RAW : Origin()
    }

    internal data class Marker(
        val id: Int,
        val name: String,
        val kind: Kind,
        /** Matching open marker id (its own id for [Kind.OPEN]). */
        val openId: Int,
        /** Original tag / opaque markup text (LF line endings). */
        val tagText: String,
        /** Relative indentation of continuation lines against the tag's first line (original body). */
        val continuationRelative: List<Int>,
        /** SQL tokens the tag contributes to the engine text, removed again after formatting. */
        val ghostTokens: List<String>,
        /** True when the ghost tokens sit on their own line before the marker (attribute clauses). */
        val ghostBefore: Boolean,
        /** Container nesting depth: 0 for an element directly inside the statement body. */
        val depth: Int,
        /** Id of the top-level ancestor open marker (its own id when depth is 0). */
        val rootId: Int,
        /** ADR-0026: for an expanded `<include>` leaf marker, the id of its paired end marker. */
        val expandEndId: Int = 0,
    ) {
        sealed class Kind {
            object OPEN : Kind()
            object CLOSE : Kind()
            object LEAF : Kind()
            object END : Kind()
        }
    }

    /**
     * A MyBatis prefix-override keyword removed from the engine text and to be restored before the
     * first content after [afterMarkerId] (the last marker emitted before that content).
     */
    internal data class Reinsert(val afterMarkerId: Int, val token: String)

    /**
     * Marker namespace chosen for one statement: block-comment head `__MSFTAG` + optional numeric
     * suffix + `_`, closed by [MARKER_TAIL]. The default namespace is `__MSFTAG_`; when the source
     * already contains that head (a hand-written comment in the same shape), the head retreats to
     * `__MSFTAG1_`, `__MSFTAG2_`, … so no source comment can be mistaken for a tag marker
     * (spec #64 / ticket #65: "与原文已有注释不冲突").
     */
    internal data class MarkerSyntax(val head: String, val tail: String) {
        val regex: Regex = Regex(Regex.escape(head) + """(\d+)""" + Regex.escape(tail))
        private val markerPattern: String = Regex.escape(head) + """\d+""" + Regex.escape(tail)
        val adjacentRegex: Regex = Regex("($markerPattern)([ \\t]{2,})($markerPattern)")

        fun marker(id: Int): String = head + id + tail
    }

    private val DEFAULT_SYNTAX = MarkerSyntax("/*__MSFTAG_", MARKER_TAIL)

    private fun chooseSyntax(text: String): MarkerSyntax {
        if (!text.contains(DEFAULT_SYNTAX.head)) return DEFAULT_SYNTAX
        var attempt = 1
        while (true) {
            val syntax = MarkerSyntax("/*__MSFTAG$attempt" + "_", MARKER_TAIL)
            if (!text.contains(syntax.head)) return syntax
            attempt++
        }
    }

    internal class StatementModel(
        /** Text sent to the platform formatter (canonical indent, placeholder-masked, non-zero base). */
        val engineText: String,
        val markers: List<Marker>,
        val syntax: MarkerSyntax,
        /** Origin of every `<` / `>` / `&` character in [engineText], in order. */
        val origins: List<Origin>,
        /** MyBatis `#{}` / `${}` placeholder slices masked out of [engineText], in source order. */
        val placeholders: List<String>,
        /** Chained entity sequences (`&amp;lt;`) masked out whole, in source order. */
        val entityChains: List<String>,
        val reinserts: List<Reinsert>,
    )

    // --- Build ----------------------------------------------------------------------------

    /** Builds the engine model for one Statement Element body, or `null` when unsupported. */
    fun build(body: String, fragments: SqlIncludeIndex = SqlIncludeIndex.EMPTY): StatementModel? {
        val text = body.replace("\r\n", "\n")
        val nodes = parse(text, 0, text.length) ?: return null
        val syntax = chooseSyntax(text)
        val expansions = collectExpansions(nodes, text, fragments)
        val attempt = emitModel(nodes, text, syntax, expansions) ?: return null
        if (expansions.isEmpty() || !hasMultipleStatements(attempt.first)) return attempt.second
        // Concatenation admission (ADR-0026): a second top-level statement keyword after expansion
        // means the include was not a column list; keep every include as a leaf marker.
        return emitModel(nodes, text, syntax, emptyMap())?.second
    }

    private fun emitModel(
        nodes: List<Node>,
        text: String,
        syntax: MarkerSyntax,
        expansions: Map<Int, String>,
    ): Pair<String, StatementModel>? {
        val state = EmitState(syntax, expansions)
        if (!emit(nodes, text, state, override = null)) return null
        val raw = state.builder.text.toString()
        val masked = PlaceholderGuard.mask(raw)
        val dedented = SqlIslandReformer.normalizeIslandForEngine(masked.masked)
        if (dedented.isEmpty()) return null
        val engineText = canonicalIndent(dedented)
        return raw to StatementModel(
            engineText = engineText,
            markers = state.markers,
            syntax = state.syntax,
            origins = state.builder.origins,
            placeholders = masked.placeholders,
            entityChains = state.builder.entityChains,
            reinserts = state.reinserts,
        )
    }

    /** Own-line, literal `refid`, unique pure `<sql id>` body: node start → fragment body. */
    private fun collectExpansions(nodes: List<Node>, body: String, fragments: SqlIncludeIndex): Map<Int, String> {
        if (fragments === SqlIncludeIndex.EMPTY) return emptyMap()
        val out = LinkedHashMap<Int, String>()
        fun visit(list: List<Node>) {
            for (node in list) {
                when (node) {
                    is Node.Opaque -> {
                        if (node.label == "include") {
                            val fragment = expansionFragment(body, node.start, node.end, fragments)
                            if (fragment != null) out[node.start] = fragment
                        }
                    }
                    is Node.Element -> visit(node.children ?: emptyList())
                    is Node.Text -> {}
                }
            }
        }
        visit(nodes)
        return out
    }

    private fun expansionFragment(body: String, start: Int, end: Int, fragments: SqlIncludeIndex): String? {
        val lineStart = body.lastIndexOf('\n', (start - 1).coerceAtLeast(0)).let { if (it < 0) 0 else it + 1 }
        if (body.substring(lineStart, start).isNotBlank()) return null
        val lineEnd = body.indexOf('\n', end).let { if (it < 0) body.length else it }
        if (body.substring(end, lineEnd).isNotBlank()) return null
        val tag = XmlTagScan.openTagAt(body, start) ?: return null
        if (tag.endExclusive > end) return null
        if (!tag.selfClosing) {
            val closeStart = body.lastIndexOf("</", end - 1)
            if (closeStart < tag.endExclusive) return null
            if (body.substring(tag.endExclusive, closeStart).isNotBlank()) return null
        }
        val refid = ATTRIBUTE.findAll(body.substring(start, tag.endExclusive))
            .firstOrNull { it.groupValues[1].equals("refid", ignoreCase = true) }
            ?.groupValues?.get(2)
            ?.trim()
            ?: return null
        if (refid.isEmpty() || refid.contains("\${") || refid.contains("#{")) return null
        return fragments.fragmentFor(refid)
    }

    private val STATEMENT_KEYWORDS = setOf("select", "insert", "update", "delete", "merge", "with")

    /** True when the engine text holds more than one top-level statement keyword. */
    private fun hasMultipleStatements(text: String): Boolean {
        var count = 0
        var i = 0
        var parenDepth = 0
        var quote: Char? = null
        while (i < text.length) {
            val c = text[i]
            if (quote != null) {
                if (c == quote) quote = null
                i++
                continue
            }
            if (text.startsWith("/*", i)) {
                val close = text.indexOf("*/", i + 2)
                i = if (close < 0) text.length else close + 2
                continue
            }
            if (text.startsWith("--", i)) {
                val nl = text.indexOf('\n', i)
                i = if (nl < 0) text.length else nl + 1
                continue
            }
            when {
                c == '\'' || c == '"' || c == '`' -> {
                    quote = c
                    i++
                }
                c == '(' -> {
                    parenDepth++
                    i++
                }
                c == ')' -> {
                    if (parenDepth > 0) parenDepth--
                    i++
                }
                c.isLetter() || c == '_' -> {
                    val begin = i
                    while (i < text.length && (text[i].isLetterOrDigit() || text[i] == '_')) i++
                    if (parenDepth == 0 && text.substring(begin, i).lowercase() in STATEMENT_KEYWORDS) {
                        count++
                        if (count > 1) return true
                    }
                }
                else -> i++
            }
        }
        return false
    }

    /**
     * Gives every line outside a multi-line string literal the same positive base column. The
     * platform formatter re-derives all SQL indentation from structure and line breaks, but it
     * works comment indentation from the input line, so a canonical input is what makes the output
     * depend on the statement alone — and therefore makes a second formatting pass byte-stable.
     */
    private fun canonicalIndent(text: String): String {
        val out = ArrayList<String>()
        var quote: Char? = null
        for (line in text.split("\n")) {
            if (quote != null) {
                out += line
                quote = quoteAfter(line, quote)
            } else {
                val trimmed = line.trimStart(' ', '\t')
                out += if (trimmed.isEmpty()) "" else ENGINE_BASE + trimmed
                quote = quoteAfter(line, null)
            }
        }
        return out.joinToString("\n")
    }

    private fun quoteAfter(line: String, start: Char?): Char? {
        var quote = start
        var i = 0
        while (i < line.length) {
            val c = line[i]
            if (quote != null) {
                if (c == quote) {
                    if (i + 1 < line.length && line[i + 1] == quote) {
                        i += 2
                        continue
                    }
                    quote = null
                }
                i++
                continue
            }
            when {
                c == '\'' || c == '"' -> quote = c
                c == '-' && i + 1 < line.length && line[i + 1] == '-' -> return quote
            }
            i++
        }
        return quote
    }

    private class OverrideContext(val tokens: List<String>) {
        var consumed = false
    }

    private class EmitState(val syntax: MarkerSyntax, val expansions: Map<Int, String>) {
        val builder = EngineBuilder()
        val markers = mutableListOf<Marker>()
        val reinserts = mutableListOf<Reinsert>()
        var lastMarkerId = 0
    }

    private class EngineBuilder {
        val text = StringBuilder()
        val origins = mutableListOf<Origin>()
        val entityChains = mutableListOf<String>()

        /** Appends SQL text; XML entities are decoded and their origin recorded. */
        fun appendSql(sql: String) {
            var i = 0
            while (i < sql.length) {
                val c = sql[i]
                if (c == '&') {
                    // A chained entity write (`&amp;lt;`) is one literal value, not an operator
                    // sequence: the SQL parser would split it at `&` / `;`, so mask it whole.
                    val chain = chainedEntityAt(sql, i)
                    if (chain != null) {
                        text.append("_MsfXe").append(entityChains.size).append('_')
                        entityChains += chain
                        i += chain.length
                        continue
                    }
                    when {
                        sql.startsWith("&lt;", i) -> {
                            text.append('<'); origins += Origin.LT; i += 4
                        }

                        sql.startsWith("&gt;", i) -> {
                            text.append('>'); origins += Origin.GT; i += 4
                        }

                        sql.startsWith("&amp;", i) -> {
                            text.append('&'); origins += Origin.AMP; i += 5
                        }

                        else -> {
                            text.append(c); origins += Origin.RAW; i++
                        }
                    }
                } else {
                    if (c == '<' || c == '>' || c == '&') origins += Origin.RAW
                    text.append(c)
                    i++
                }
            }
        }

        /** Appends a marker or its ghost tokens; markers are pure ASCII and never carry entities. */
        fun appendMarkup(markup: String): Boolean {
            if (markup.any { it == '<' || it == '>' || it == '&' }) return false
            text.append(markup)
            return true
        }
    }

    private val ENTITY_REF = Regex("""&(?:[A-Za-z][A-Za-z0-9]*|#\d+|#x[0-9a-fA-F]+);""")

    /** Returns the longest run of back-to-back entity references starting at [start], if 2+. */
    private fun chainedEntityAt(text: String, start: Int): String? {
        var end = start
        var count = 0
        while (true) {
            val match = ENTITY_REF.matchAtCompat(text, end) ?: break
            end += match.value.length
            count++
        }
        return if (count >= 2) text.substring(start, end) else null
    }

    private fun emit(
        nodes: List<Node>,
        body: String,
        state: EmitState,
        override: OverrideContext?,
        ancestors: List<Int> = emptyList(),
        afterOpenMarker: Boolean = false,
    ): Boolean {
        var afterMarker = afterOpenMarker
        for (node in nodes) {
            when (node) {
                is Node.Text -> {
                    val raw = body.substring(node.start, node.end)
                    val sql = applyOverride(raw, override, state) ?: return false
                    // A tag and SQL on one line need a separator: `>AND` or `/*M*/AND` would glue
                    // the tag text to the token; the same single space keeps a second pass stable.
                    if (afterMarker && sql.isNotEmpty() && !sql[0].isWhitespace()) {
                        state.builder.appendSql(" ")
                    }
                    state.builder.appendSql(sql)
                    afterMarker = false
                }

                is Node.Opaque -> {
                    val depth = ancestors.size
                    val rootId = ancestors.firstOrNull() ?: (state.markers.size + 1)
                    val fragment = state.expansions[node.start]
                    if (node.label == "include" && fragment != null) {
                        if (!emitExpandedInclude(state, body, node.start, node.end, fragment, depth, rootId)) return false
                    } else if (!emitMarker(state, node.label, Marker.Kind.LEAF, body, node.start, node.end, emptyList(), openId = 0, ghostBefore = false, depth = depth, rootId = rootId)) {
                        return false
                    }
                    afterMarker = true
                }

                is Node.Element -> {
                    val openGhost = ghostTokensOf(body, node.openStart, node.openEnd, closing = false)
                    val attributeGhost = node.name == "trim" || node.name == "foreach"
                    val depth = ancestors.size
                    val rootId = ancestors.firstOrNull() ?: (state.markers.size + 1)
                    if (!emitMarker(state, node.name, Marker.Kind.OPEN, body, node.openStart, node.openEnd, openGhost, openId = 0, ghostBefore = attributeGhost, depth = depth, rootId = rootId)) {
                        return false
                    }
                    val elementOpenId = state.lastMarkerId
                    val ownOverride = overrideFor(body, node.name, node.openStart, node.openEnd)
                    val childOverride = when {
                        ownOverride != null -> {
                            override?.let { it.consumed = true }
                            OverrideContext(ownOverride)
                        }

                        node.name in BRANCH_TAGS -> override

                        else -> null
                    }
                    if (!emit(node.children ?: emptyList(), body, state, childOverride, ancestors + elementOpenId, afterOpenMarker = true)) return false
                    val closeGhost = ghostTokensOf(body, node.openStart, node.openEnd, closing = true)
                    if (!emitMarker(state, node.name, Marker.Kind.CLOSE, body, node.closeStart, node.closeEnd, closeGhost, elementOpenId, ghostBefore = attributeGhost, depth = depth, rootId = rootId)) {
                        return false
                    }
                    afterMarker = false
                }
            }
        }
        return true
    }

    /**
     * Consumes the MyBatis prefix override of a container from its first SQL content. Returns the
     * text to emit (the overridden keyword removed) and records the keyword for reinsertion.
     */
    private fun applyOverride(raw: String, override: OverrideContext?, state: EmitState): String? {
        if (override == null || override.consumed || raw.isBlank()) return raw
        override.consumed = true
        val match = LEADING_TOKEN.find(raw) ?: return raw
        val token = match.groupValues[2]
        if (override.tokens.none { it.equals(token, ignoreCase = true) }) return raw
        // Keep the leading whitespace (including newlines) intact and drop only the keyword.
        val rest = raw.substring(0, match.range.first) + match.groupValues[1] + raw.substring(match.range.last + 1)
        if (rest.isBlank()) {
            // Only the keyword in this text node; the real content follows in the next node.
            override.consumed = false
            return rest
        }
        state.reinserts += Reinsert(state.lastMarkerId, token)
        return rest
    }

    /** Prefix-override token list a container strips from its first rendered content. */
    private fun overrideFor(body: String, name: String, openStart: Int, openEnd: Int): List<String>? {
        if (name == "where") return listOf("AND", "OR")
        if (name != "trim") return null
        val tag = body.substring(openStart, openEnd)
        val value = ATTRIBUTE.findAll(tag)
            .firstOrNull { it.groupValues[1].equals("prefixOverrides", ignoreCase = true) }
            ?.groupValues?.get(2)
            ?: return null
        val tokens = value.split('|').map { it.trim() }.filter { it.isNotEmpty() }
        return tokens.ifEmpty { null }
    }

    private fun emitMarker(
        state: EmitState,
        name: String,
        kind: Marker.Kind,
        body: String,
        start: Int,
        end: Int,
        ghostTokens: List<String>,
        openId: Int,
        ghostBefore: Boolean,
        depth: Int,
        rootId: Int,
        expandEndId: Int = 0,
    ): Boolean {
        val id = state.markers.size + 1
        val markerText = state.syntax.marker(id)
        if (ghostBefore && ghostTokens.isNotEmpty()) {
            val current = state.builder.text
            if (current.isNotEmpty() && current.indexOfLast { !it.isWhitespace() } > current.lastIndexOf('\n')) {
                if (!state.builder.appendMarkup("\n")) return false
            }
            // Attribute clause (`(` / `)` / `AND id IN (`) leads its line, the marker follows so the
            // marker column is the clause's structural column, not the marker's own width.
            if (!state.builder.appendMarkup(ghostTokens.joinToString(" ") + " " + markerText)) return false
        } else {
            if (!state.builder.appendMarkup(markerText)) return false
            if (ghostTokens.isNotEmpty()) {
                val ghost = " " + ghostTokens.joinToString(" ")
                if (!state.builder.appendMarkup(ghost)) return false
            }
        }
        val tagText = body.substring(start, end)
        state.markers += Marker(
            id = id,
            name = name,
            kind = kind,
            openId = if (kind == Marker.Kind.CLOSE) openId else id,
            tagText = tagText,
            continuationRelative = continuationRelativeOf(body, start, tagText),
            ghostTokens = ghostTokens,
            ghostBefore = ghostBefore && ghostTokens.isNotEmpty(),
            depth = depth,
            rootId = rootId,
            expandEndId = expandEndId,
        )
        state.lastMarkerId = id
        return true
    }

    /**
     * ADR-0026: expands one eligible `<include>` into start marker + fragment SQL text + paired end
     * marker. The platform lays out the whole statement; [collapseExpansions] then replaces the
     * span from start to end marker with the original include bytes.
     */
    private fun emitExpandedInclude(
        state: EmitState,
        body: String,
        start: Int,
        end: Int,
        fragment: String,
        depth: Int,
        rootId: Int,
    ): Boolean {
        val endId = state.markers.size + 2
        if (!emitMarker(state, "include", Marker.Kind.LEAF, body, start, end, emptyList(), openId = 0, ghostBefore = false, depth = depth, rootId = rootId, expandEndId = endId)) {
            return false
        }
        val startId = state.lastMarkerId
        if (!state.builder.appendMarkup("\n")) return false
        state.builder.appendSql(fragment)
        if (!state.builder.appendMarkup("\n")) return false
        if (!state.builder.appendMarkup(state.syntax.marker(endId))) return false
        state.markers += Marker(
            id = endId,
            name = "include-end",
            kind = Marker.Kind.END,
            openId = startId,
            tagText = "",
            continuationRelative = emptyList(),
            ghostTokens = emptyList(),
            ghostBefore = false,
            depth = depth,
            rootId = startId,
        )
        state.lastMarkerId = endId
        return true
    }

    /**
     * Ghost fragments (ticket #66): container tags that stand for a real SQL clause contribute the
     * clause token so the platform formatter lays the statement out as the SQL it will become.
     * `<where>` → `where`, `<set>` → `set`, `<trim prefix suffix>` → the `prefix` / `suffix`
     * attribute values, `<foreach open close>` → the `open` / `close` values. Branch tags and leaf
     * tags contribute nothing.
     */
    private fun ghostTokensOf(body: String, openStart: Int, openEnd: Int, closing: Boolean): List<String> {
        if (openStart < 0 || openEnd > body.length || openEnd <= openStart) return emptyList()
        val tag = body.substring(openStart, openEnd)
        val name = XmlTagScan.openTagAt(tag, 0)?.name?.lowercase() ?: return emptyList()
        val attributeName = when (name) {
            "where" -> if (closing) null else "where"
            "set" -> if (closing) null else "set"
            "trim" -> if (closing) "suffix" else "prefix"
            "foreach" -> if (closing) "close" else "open"
            else -> null
        } ?: return emptyList()
        val value = if (attributeName == "where") {
            "where"
        } else if (attributeName == "set") {
            "set"
        } else {
            ATTRIBUTE.findAll(tag).firstOrNull { it.groupValues[1].equals(attributeName, ignoreCase = true) }
                ?.groupValues?.get(2)
                ?.let { decodeGhost(it) }
        }
        if (value.isNullOrBlank()) return emptyList()
        return value.trim().split(WHITESPACE).filter { it.isNotEmpty() }
    }

    private fun decodeGhost(value: String): String =
        value.replace("&lt;", "<").replace("&gt;", ">").replace("&amp;", "&")

    private fun continuationRelativeOf(body: String, start: Int, tagText: String): List<Int> {
        val lines = tagText.split("\n")
        if (lines.size <= 1) return emptyList()
        val firstLineStart = body.lastIndexOf('\n', (start - 1).coerceAtLeast(0)).let { if (it < 0) 0 else it + 1 }
        val baseIndent = visualWidth(body.substring(firstLineStart, start))
        return lines.drop(1).map { line ->
            val indent = visualWidth(line.takeWhile { it == ' ' || it == '\t' })
            (indent - baseIndent).coerceAtLeast(0)
        }
    }

    // --- Weld -----------------------------------------------------------------------------

    /**
     * Rebuilds the statement body from the platform output, or `null` when the output is not a
     * faithful round-trip of [model]: markers lost / duplicated / out of order, output identical to
     * input, a ghost token missing, or the `<` / `>` / `&` inventory changed.
     */
    /**
     * Outcome of putting the platform output back into mapper XML.
     *
     *  * [Adopted] — the weld succeeded; the statement takes the platform layout.
     *  * [Rejected] — the platform output cannot be trusted as the statement layout (markers lost,
     *    duplicated or reordered, output unchanged, ghost token gone): the statement takes the
     *    own-rule fallback.
     *  * [RestoreFailed] — only the MyBatis placeholder / entity / prefix-override round-trip failed:
     *    the statement's XML slice is preserved verbatim and the own-rule fallback is NOT entered
     *    (spec #64 / ticket #67).
     */
    internal sealed interface WeldResult {
        data class Adopted(val body: String) : WeldResult
        data class Rejected(val reason: String) : WeldResult
        data class RestoreFailed(val reason: String) : WeldResult
    }

    fun weld(model: StatementModel, formatted: String, tabSize: Int, baseIndent: String = ""): WeldResult {
        val text = formatted.replace("\r\n", "\n")
        if (text == model.engineText) return WeldResult.Rejected("OUTPUT_UNCHANGED")
        val matches = model.syntax.regex.findAll(text).toList()
        if (matches.size != model.markers.size) return WeldResult.Rejected("MARKER_INVENTORY")
        for (index in matches.indices) {
            val match = matches[index]
            if (match.groupValues[1].toIntOrNull() != index + 1) return WeldResult.Rejected("MARKER_INVENTORY")
        }

        val stripped = stripGhosts(text, matches, model.markers, model.syntax)
            ?: return WeldResult.Rejected("GHOST_TOKEN_LOST")
        val restored = restoreEntities(stripped, model.origins)
            ?: return WeldResult.RestoreFailed("ENTITY_ROUNDTRIP")
        val unmasked = PlaceholderGuard.restore(restored, model.placeholders)
            ?: return WeldResult.RestoreFailed("PLACEHOLDER_ROUNDTRIP")
        val chainsBack = restoreEntityChains(unmasked, model.entityChains)
            ?: return WeldResult.RestoreFailed("ENTITY_CHAIN_ROUNDTRIP")
        val reinserted = reinsertOverrides(chainsBack, model.reinserts, model.syntax)
            ?: return WeldResult.RestoreFailed("PREFIX_OVERRIDE_REINSERT")
        val collapsed = collapseExpansions(reinserted, model.markers, model.syntax, tabSize)
            ?: return WeldResult.Rejected("EXPANSION_BOUNDARY_LOST")
        val replaced = replaceMarkers(collapsed, model.markers, model.syntax, tabSize)
        return WeldResult.Adopted(applyBaseIndent(cleanup(replaced), baseIndent))
    }

    /**
     * ADR-0026 collapse: for every expanded include, the whole line range from the start marker's
     * line through the paired end marker's line is replaced by the original include tag at the
     * column the platform gave the start marker. Missing/reordered markers or non-blank content
     * before the start marker / after the end marker on the same line mean the boundary was lost.
     */
    private fun collapseExpansions(text: String, markers: List<Marker>, syntax: MarkerSyntax, tabSize: Int): String? {
        val matches = syntax.regex.findAll(text).toList()
        if (matches.size != markers.size) return null
        val spans = mutableListOf<Triple<Int, Int, Pair<Marker, Int>>>()
        for (index in markers.indices) {
            val marker = markers[index]
            if (marker.kind != Marker.Kind.LEAF || marker.expandEndId == 0) continue
            val endIndex = marker.expandEndId - 1
            if (endIndex !in matches.indices || markers[endIndex].kind != Marker.Kind.END) return null
            val startMatch = matches[index]
            val endMatch = matches[endIndex]
            val start = startMatch.range.first
            val end = endMatch.range.last + 1
            if (end <= start) return null
            val lineStart = text.lastIndexOf('\n', start - 1).let { if (it < 0) 0 else it + 1 }
            val startPrefix = text.substring(lineStart, start)
            if (startPrefix.isNotBlank()) return null
            val endLineEnd = text.indexOf('\n', end).let { if (it < 0) text.length else it }
            if (text.substring(end, endLineEnd).isNotBlank()) return null
            val column = visualWidth(startPrefix, tabSize)
            spans += Triple(lineStart, endLineEnd, marker to column)
        }
        if (spans.isEmpty()) return text
        spans.sortBy { it.first }
        val out = StringBuilder(text.length)
        var cursor = 0
        for ((spanStart, spanEnd, markerAndColumn) in spans) {
            if (spanStart < cursor) return null
            out.append(text, cursor, spanStart)
            val (marker, column) = markerAndColumn
            if (column > 0) out.append(" ".repeat(column))
            out.append(tagAt(marker, column))
            cursor = spanEnd
        }
        out.append(text, cursor, text.length)
        return out.toString()
    }

    /**
     * Adds [baseIndent] to every non-empty platform-laid-out line, except continuation lines of a
     * verbatim opaque marker (CDATA / XML comment): their bytes stay where the source put them, so
     * a CDATA interior is never re-indented (token inventory conservation).
     */
    private fun applyBaseIndent(text: String, baseIndent: String): String {
        val out = StringBuilder(text.length + baseIndent.length * 16)
        val lines = text.split("\n")
        for (index in lines.indices) {
            val line = lines[index]
            if (index > 0) out.append('\n')
            if (line.startsWith(OPAQUE_CONTINUATION)) {
                out.append(line, 1, line.length)
            } else {
                if (line.isNotEmpty()) out.append(baseIndent)
                out.append(line)
            }
        }
        return out.toString()
    }

    /**
     * Removes every ghost fragment the platform formatter kept verbatim. Each marker's ghost tokens
     * are searched in the text between the neighbouring markers — before the marker for attribute
     * clauses (`(` / `)` / `AND id IN (`), after it for `where` / `set` — and only deleted; the
     * platform is free to move them as long as the tokens survive in order (it merges `where (` and
     * pulls a keyword onto its own line). A line whose only non-whitespace content was deleted
     * disappears. Any deviation — token missing, changed or reordered — fails the weld so the
     * statement takes the fallback path.
     */
    private fun stripGhosts(
        text: String,
        matches: List<MatchResult>,
        markers: List<Marker>,
        syntax: MarkerSyntax,
    ): String? {
        val removed = BooleanArray(text.length)
        for (index in markers.indices) {
            val marker = markers[index]
            val tokens = marker.ghostTokens
            if (tokens.isEmpty()) continue
            val markerStart = matches[index].range.first
            val markerEnd = matches[index].range.last + 1
            val beforeStart = if (index > 0) matches[index - 1].range.last + 1 else 0
            val afterEnd = if (index + 1 < matches.size) matches[index + 1].range.first else text.length
            val ranges = if (marker.ghostBefore) {
                locateTokens(text, beforeStart, markerStart, tokens)
                    ?: locateTokens(text, markerEnd, afterEnd, tokens)
            } else {
                locateTokens(text, markerEnd, afterEnd, tokens)
                    ?: locateTokens(text, beforeStart, markerStart, tokens)
            } ?: return null
            ranges.forEach { range -> for (i in range) removed[i] = true }
        }
        val out = StringBuilder(text.length)
        var lineStart = 0
        var first = true
        while (lineStart <= text.length) {
            val lineEnd = text.indexOf('\n', lineStart).let { if (it < 0) text.length else it }
            val kept = StringBuilder()
            var dropped = false
            for (i in lineStart until lineEnd) {
                if (removed[i]) dropped = true else kept.append(text[i])
            }
            if (!(dropped && kept.isBlank())) {
                if (!first) out.append('\n')
                out.append(kept)
                first = false
            }
            if (lineEnd >= text.length) break
            lineStart = lineEnd + 1
        }
        // The platform adds a space between an identifier (a ghost token) and a trailing comment;
        // once the ghost is removed that space would pile up between adjacent inline markers on
        // every pass. One single space is the canonical inline gap.
        return syntax.adjacentRegex.replace(out.toString()) { match ->
            match.groupValues[1] + " " + match.groupValues[3]
        }
    }

    /**
     * Locates [tokens] in order inside `[start, end)`: the first token may sit anywhere in the
     * region on a word boundary, the following ones must follow separated only by whitespace.
     */
    private fun locateTokens(text: String, start: Int, end: Int, tokens: List<String>): List<IntRange>? {
        val ranges = ArrayList<IntRange>(tokens.size)
        var searchFrom = start
        for (tokenIndex in tokens.indices) {
            val token = tokens[tokenIndex]
            var found = -1
            var i = if (tokenIndex == 0) start else skipWhitespace(text, searchFrom, end)
            while (i + token.length <= end) {
                if (text.regionMatches(i, token, 0, token.length, ignoreCase = true) && boundariesOk(text, i, end, token)) {
                    found = i
                    break
                }
                if (tokenIndex > 0) break
                i++
            }
            if (found < 0) return null
            ranges += found until (found + token.length)
            searchFrom = found + token.length
        }
        return ranges
    }

    private fun skipWhitespace(text: String, from: Int, end: Int): Int {
        var i = from
        while (i < end && text[i].isWhitespace()) i++
        return i
    }

    private fun boundariesOk(text: String, at: Int, end: Int, token: String): Boolean {
        if (token.first().isLetterOrDigit() && at > 0 && (text[at - 1].isLetterOrDigit() || text[at - 1] == '_')) {
            return false
        }
        val after = at + token.length
        if (token.last().isLetterOrDigit() && after < end && (text[after].isLetterOrDigit() || text[after] == '_')) {
            return false
        }
        return true
    }

    private val ENTITY_CHAIN_SENTINEL = Regex("""_MsfXe(\d+)_""")

    private fun restoreEntityChains(text: String, chains: List<String>): String? {
        val out = StringBuilder(text.length)
        var cursor = 0
        var expected = 0
        for (match in ENTITY_CHAIN_SENTINEL.findAll(text)) {
            if (match.groupValues[1].toIntOrNull() != expected || expected >= chains.size) return null
            out.append(text, cursor, match.range.first).append(chains[expected])
            cursor = match.range.last + 1
            expected++
        }
        if (expected != chains.size) return null
        out.append(text, cursor, text.length)
        return out.toString()
    }

    private fun restoreEntities(text: String, origins: List<Origin>): String? {
        val out = StringBuilder(text.length)
        var origin = 0
        for (char in text) {
            if (char != '<' && char != '>' && char != '&') {
                out.append(char)
                continue
            }
            if (origin >= origins.size) return null
            when (origins[origin++]) {
                Origin.LT -> {
                    if (char != '<') return null
                    out.append("&lt;")
                }

                Origin.GT -> {
                    if (char != '>') return null
                    out.append("&gt;")
                }

                Origin.AMP -> {
                    if (char != '&') return null
                    out.append("&amp;")
                }

                Origin.RAW -> out.append(char)
            }
        }
        if (origin != origins.size) return null
        return out.toString()
    }

    /**
     * Puts back the MyBatis prefix-override keyword (ticket #66) right before the first SQL content
     * of its container. The keyword was stripped so the platform formatter saw valid SQL without a
     * dangling `and` / `or`; in the output it returns on the same line as that content, at the
     * content's own platform-chosen column.
     */
    private fun reinsertOverrides(text: String, reinserts: List<Reinsert>, syntax: MarkerSyntax): String? {
        if (reinserts.isEmpty()) return text
        val markers = syntax.regex.findAll(text).associateBy { it.groupValues[1].toInt() }
        val insertions = mutableListOf<Pair<Int, String>>()
        for (reinsert in reinserts) {
            val anchor = markers[reinsert.afterMarkerId] ?: return null
            var pos = anchor.range.last + 1
            while (true) {
                while (pos < text.length && text[pos].isWhitespace()) pos++
                val next = syntax.regex.matchAtCompat(text, pos)
                if (next == null) break
                pos = next.range.last + 1
            }
            if (pos >= text.length) return null
            insertions += pos to (reinsert.token + " ")
        }
        val out = StringBuilder(text)
        insertions.sortedByDescending { it.first }.forEach { (position, insert) ->
            out.insert(position, insert)
        }
        return out.toString()
    }

    private fun replaceMarkers(text: String, markers: List<Marker>, syntax: MarkerSyntax, tabSize: Int): String {
        val markerRegex = syntax.regex
        val tagColumns = HashMap<Int, Int>()
        val out = StringBuilder(text.length)
        val lines = text.split("\n")
        for (lineIndex in lines.indices) {
            val line = lines[lineIndex]
            if (lineIndex > 0) out.append('\n')
            val matches = markerRegex.findAll(line).toList()
            if (matches.isEmpty()) {
                out.append(line)
                continue
            }
            val hasContent = markerRegex.replace(line, "").isNotBlank()
            if (hasContent) {
                // Inline marker: replace it where the platform left it and keep the SQL around it.
                var cursor = 0
                for (match in matches) {
                    out.append(line, cursor, match.range.first)
                    val marker = markers[match.groupValues[1].toInt() - 1]
                    val column = visualWidth(line.substring(0, match.range.first), tabSize)
                    if (marker.kind != Marker.Kind.CLOSE) tagColumns[marker.id] = column
                    out.append(tagAt(marker, column))
                    cursor = match.range.last + 1
                }
                out.append(line, cursor, line.length)
            } else {
                // Marker-only line: one tag per line. A closing tag aligns with its opening tag;
                // a nested tag is indented one level per container under its top-level ancestor,
                // whose column the platform formatter chose from the SQL clause it belongs to.
                for (index in matches.indices) {
                    val match = matches[index]
                    val marker = markers[match.groupValues[1].toInt() - 1]
                    val platformColumn = visualWidth(line.substring(0, match.range.first), tabSize)
                    val column = when {
                        marker.kind == Marker.Kind.CLOSE -> tagColumns[marker.openId] ?: platformColumn
                        marker.depth == 0 -> platformColumn
                        else -> (tagColumns[marker.rootId] ?: platformColumn) + marker.depth * tabSize
                    }
                    if (marker.kind != Marker.Kind.CLOSE) tagColumns[marker.id] = column
                    if (index > 0) out.append('\n')
                    if (column > 0) out.append(" ".repeat(column))
                    out.append(tagAt(marker, column))
                }
            }
        }
        return out.toString()
    }

    private fun tagAt(marker: Marker, column: Int): String {
        val lines = marker.tagText.split("\n")
        if (lines.size == 1) return lines[0]
        if (marker.name == "cdata" || marker.name == "comment") {
            // CDATA interior and XML comment text stay byte-for-byte; only the opening line takes
            // the tag column, continuation lines keep their source columns (marked so the caller's
            // base indent does not shift them).
            return lines.mapIndexedCompat { index, line ->
                if (index == 0) line else OPAQUE_CONTINUATION + line
            }.joinToString("\n")
        }
        return buildString {
            append(lines[0].trimEnd())
            for (i in 1 until lines.size) {
                append('\n')
                val content = lines[i].trimStart()
                if (content.isNotEmpty()) {
                    val relative = marker.continuationRelative.getOrNull(i - 1) ?: 0
                    append(" ".repeat(column + relative))
                    append(content.trimEnd())
                }
            }
        }
    }

    private fun cleanup(text: String): String {
        val lines = text.split("\n")
            .map { it.trimEnd(' ', '\t') }
            .dropWhile { it.isEmpty() }
            .dropLastWhile { it.isEmpty() }
        return lines.joinToString("\n")
    }

    private fun visualWidth(text: String, tabSize: Int = 4): Int {
        val width = tabSize.coerceAtLeast(1)
        var column = 0
        text.forEach { char ->
            column = if (char == '\t') ((column / width) + 1) * width else column + 1
        }
        return column
    }

    // --- Parse ----------------------------------------------------------------------------

    private sealed class Node {
        class Text(val start: Int, val end: Int) : Node()
        class Opaque(val start: Int, val end: Int, val label: String) : Node()
        class Element(
            val name: String,
            val openStart: Int,
            val openEnd: Int,
            val closeStart: Int,
            val closeEnd: Int,
            val children: List<Node>?,
        ) : Node()
    }

    private fun parse(text: String, from: Int, to: Int): List<Node>? {
        val nodes = mutableListOf<Node>()
        var i = from
        while (i < to) {
            val c = text[i]
            when {
                text.startsWith("<!--", i) -> {
                    val close = text.indexOf("-->", i)
                    if (close < 0 || close + 3 > to) return null
                    nodes += Node.Opaque(i, close + 3, "comment")
                    i = close + 3
                }

                text.startsWith("<![CDATA[", i) -> {
                    val close = text.indexOf("]]>", i)
                    if (close < 0 || close + 3 > to) return null
                    nodes += Node.Opaque(i, close + 3, "cdata")
                    i = close + 3
                }

                c == '<' && i + 1 < to && text[i + 1] == '/' -> return null

                c == '<' && i + 1 < to && (text[i + 1].isLetter() || text[i + 1] == '_') -> {
                    val tag = XmlTagScan.openTagAt(text, i) ?: return null
                    if (tag.endExclusive > to) return null
                    val name = tag.name.lowercase()
                    val leaf = name in LEAF_TAGS
                    val container = name in CONTAINER_TAGS
                    if (!leaf && !container) return null
                    if (tag.selfClosing) {
                        nodes += Node.Opaque(i, tag.endExclusive, name)
                        i = tag.endExclusive
                        continue
                    }
                    val close = matchClose(text, tag.name, tag.endExclusive, to) ?: return null
                    if (leaf) {
                        // A leaf tag carries opaque XML children (<include><property/></include>);
                        // the whole element travels as one marker and comes back verbatim.
                        nodes += Node.Opaque(i, close.last + 1, name)
                        i = close.last + 1
                        continue
                    }
                    val children = parse(text, tag.endExclusive, close.first) ?: return null
                    nodes += Node.Element(name, i, tag.endExclusive, close.first, close.last + 1, children)
                    i = close.last + 1
                }

                else -> {
                    val lt = text.indexOf('<', i)
                    val end = if (lt < 0 || lt >= to) to else lt
                    nodes += Node.Text(i, end)
                    i = end
                }
            }
        }
        return nodes
    }

    private fun matchClose(text: String, name: String, from: Int, limit: Int): IntRange? {
        var depth = 1
        var cursor = from
        while (cursor < limit) {
            val lt = text.indexOf('<', cursor)
            if (lt < 0 || lt >= limit) return null
            if (text.startsWith("<!--", lt)) {
                val close = text.indexOf("-->", lt)
                if (close < 0 || close + 3 > limit) return null
                cursor = close + 3
                continue
            }
            if (text.startsWith("<![CDATA[", lt)) {
                val close = text.indexOf("]]>", lt)
                if (close < 0 || close + 3 > limit) return null
                cursor = close + 3
                continue
            }
            if (text.startsWith("</", lt)) {
                val gt = text.indexOf('>', lt)
                if (gt < 0 || gt >= limit) return null
                val closeName = text.substring(lt + 2, gt).trim()
                if (closeName.equals(name, ignoreCase = true)) {
                    depth--
                    if (depth == 0) return lt..gt
                }
                cursor = gt + 1
                continue
            }
            val tag = XmlTagScan.openTagAt(text, lt)
            if (tag != null) {
                if (!tag.selfClosing && tag.name.equals(name, ignoreCase = true)) depth++
                cursor = tag.endExclusive
            } else {
                cursor = lt + 1
            }
        }
        return null
    }
}