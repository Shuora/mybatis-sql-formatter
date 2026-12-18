package io.github.shuora.mybatissqlformatter.sql

import io.github.shuora.mybatissqlformatter.xml.XmlTagScan

/**
 * Boundary-tag column alignment on the statement's SQL grid (issue #61 / #62, ADR-0025 §7).
 *
 * The SQL grid (issue #55) re-columns every SQL line at or after the statement's first `from` from
 * its paren depth: `level column = base + unit × paren depth`. Boundary tags (`<where>`, `<if>`,
 * `<foreach>`, `<include/>`, …) are not SQL lines, so the XML Layer still gives them a column from
 * the XML nesting depth: in a derived table a `<where>` sat one level left of the `from` it wraps
 * (8 while its body was a grid of 12 / 16). This aligner runs on the rebuilt statement body and
 * puts each **top-level** boundary tag (a direct child of the Statement Element) on the column it
 * would get if it were a SQL line:
 *
 *  * a container tag (`where` / `set` / `trim` / `choose` / `if` / `foreach` / `when` / `otherwise`)
 *    takes the level column of its paren depth — the column of the `from` / `join` of its level;
 *  * a leaf tag (`include` / `bind`) takes the column of the previous SQL line (continuation);
 *  * the root tag's whole subtree (tags, comments, SQL text, closing tag, inline body) is one block
 *    and shifts by the same delta, so every relative column inside it is kept and a closing tag
 *    returns to its open tag's column;
 *  * scope follows the grid: only a statement that has a join, and only tags after the statement's
 *    first `from`; a top-level comment outside any boundary tag, and a tag that sits inline in a
 *    SQL line, stay where the SQL grid / XML Layer put them.
 *
 * The pass only edits the leading whitespace of lines inside a shifted subtree, reads no platform
 * type and is idempotent by construction: after one pass every root sits on its target column, so a
 * second pass computes delta 0 for all of them.
 */
internal object BoundaryTagAligner {

    private val CONTAINER_TAGS = setOf("where", "set", "trim", "choose", "if", "foreach", "when", "otherwise")
    private val LEAF_TAGS = setOf("include", "bind")
    private val FROM_START = Regex("""^from\b""", RegexOption.IGNORE_CASE)

    /**
     * @param body the statement element's body text (open tag excluded, closing tag excluded), as
     *   the SQL Layer rebuilt it.
     * @param baseColumn absolute column (0-based) of the statement's Base Column.
     * @param unit the `Code Style | SQL` indent unit the grid moved by.
     * @param tabSize tab width for measuring a leading run, from the XML snapshot.
     */
    fun align(body: String, baseColumn: Int, unit: Int, tabSize: Int): String {
        if (unit <= 0) return body
        val text = body.replace("\r\n", "\n")
        val tree = parse(text, 0, text.length) ?: return body
        val layout = LineLayout(text, tabSize)
        val state = State()
        walk(tree, rootLevel = true, text = text, layout = layout, state = state, baseColumn = baseColumn, unit = unit)
        if (layout.shifts.none { it != 0 }) return body
        return layout.render()
    }

    // --- Structure ----------------------------------------------------------------------

    private sealed class Node {
        class Text(val start: Int, val end: Int) : Node()
        class Opaque(val start: Int, val end: Int) : Node()
        class Element(
            val name: String,
            val start: Int,
            val openEnd: Int,
            val end: Int,
            val children: List<Node>,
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
                    nodes += Node.Opaque(i, close + 3)
                    i = close + 3
                }

                text.startsWith("<![CDATA[", i) -> {
                    val close = text.indexOf("]]>", i)
                    if (close < 0 || close + 3 > to) return null
                    nodes += Node.Opaque(i, close + 3)
                    i = close + 3
                }

                c == '<' && i + 1 < to && text[i + 1] == '/' -> {
                    val gt = text.indexOf('>', i)
                    if (gt < 0 || gt >= to) return null
                    nodes += Node.Opaque(i, gt + 1)
                    i = gt + 1
                }

                c == '<' && i + 1 < to && (text[i + 1].isLetter() || text[i + 1] == '_') -> {
                    val tag = XmlTagScan.openTagAt(text, i) ?: return null
                    if (tag.endExclusive > to) return null
                    if (tag.selfClosing) {
                        nodes += Node.Element(tag.name, i, tag.endExclusive, tag.endExclusive, emptyList())
                        i = tag.endExclusive
                    } else {
                        val close = matchClose(text, tag.name, tag.endExclusive, to) ?: return null
                        val children = parse(text, tag.endExclusive, close.first) ?: return null
                        nodes += Node.Element(tag.name, i, tag.endExclusive, close.last + 1, children)
                        i = close.last + 1
                    }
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
        val closeRegex = Regex("</" + Regex.escape(name) + """\s*>""", RegexOption.IGNORE_CASE)
        while (cursor < limit) {
            val close = closeRegex.find(text, cursor)
            if (close == null || close.range.first >= limit) return null
            val openEnd = XmlTagScan.nextOpenEnd(text, name, cursor)
            if (openEnd == null || openEnd > limit || close.range.first < openEnd) {
                depth--
                if (depth == 0) return close.range
                cursor = close.range.last + 1
            } else {
                depth++
                cursor = openEnd
            }
        }
        return null
    }

    // --- Walk ---------------------------------------------------------------------------

    private class State {
        var depth = 0
        var fromSeen = false
        var prevSqlColumn: Int? = null
        var lineHasText = false
    }

    private fun walk(
        nodes: List<Node>,
        rootLevel: Boolean,
        text: String,
        layout: LineLayout,
        state: State,
        baseColumn: Int,
        unit: Int,
    ) {
        for (node in nodes) {
            when (node) {
                is Node.Text -> scanText(node.start, node.end, text, layout, state)
                is Node.Opaque -> Unit
                is Node.Element -> visitElement(node, rootLevel, text, layout, state, baseColumn, unit)
            }
        }
    }

    private fun visitElement(
        element: Node.Element,
        rootLevel: Boolean,
        text: String,
        layout: LineLayout,
        state: State,
        baseColumn: Int,
        unit: Int,
    ) {
        val name = element.name.lowercase()
        val container = name in CONTAINER_TAGS
        val leaf = name in LEAF_TAGS
        if (!container && !leaf) {
            // A nested statement element (`<selectKey>`) is not a boundary tag and keeps its own
            // layout; inside a boundary subtree every nested tag is part of the shifted block.
            if (!rootLevel) walk(element.children, false, text, layout, state, baseColumn, unit)
            return
        }
        if (rootLevel && state.fromSeen) {
            alignRoot(element, container, text, layout, state, baseColumn, unit)
        }
        walk(element.children, false, text, layout, state, baseColumn, unit)
    }

    private fun alignRoot(
        element: Node.Element,
        container: Boolean,
        text: String,
        layout: LineLayout,
        state: State,
        baseColumn: Int,
        unit: Int,
    ) {
        val startLine = layout.lineOf(element.start)
        if (text.substring(layout.lineStart(startLine), element.start).isNotBlank()) {
            // A tag that shares its line with SQL is not split (Q7); the SQL grid owns that line.
            return
        }
        val target = if (container) baseColumn + unit * state.depth else state.prevSqlColumn
        if (target == null) return
        val delta = target - layout.columnOf(startLine)
        if (delta == 0) return
        val endLine = layout.lineOf((element.end - 1).coerceAtLeast(element.start))
        layout.shiftRange(startLine, endLine, delta)
    }

    private fun scanText(start: Int, end: Int, text: String, layout: LineLayout, state: State) {
        var quote: Char? = null
        var inComment = false
        var i = start
        while (i < end) {
            val c = text[i]
            if (c == '\n') {
                finishLine(layout.lineOf(i), layout, state)
                inComment = false
                i++
                continue
            }
            if (inComment) {
                i++
                continue
            }
            if (quote != null) {
                if (c == quote) {
                    if (i + 1 < end && text[i + 1] == quote) {
                        i += 2
                        continue
                    }
                    quote = null
                }
                i++
                continue
            }
            when (c) {
                '\'', '"' -> {
                    quote = c
                    state.lineHasText = true
                }

                '-' -> {
                    if (i + 1 < end && text[i + 1] == '-') {
                        inComment = true
                        state.lineHasText = true
                        i += 2
                        continue
                    }
                    state.lineHasText = true
                }

                '(' -> {
                    state.depth++
                    state.lineHasText = true
                }

                ')' -> {
                    if (state.depth > 0) state.depth--
                    state.lineHasText = true
                }

                else -> if (!c.isWhitespace()) state.lineHasText = true
            }
            i++
        }
    }

    private fun finishLine(line: Int, layout: LineLayout, state: State) {
        if (!state.lineHasText) return
        state.prevSqlColumn = layout.columnOf(line)
        if (!state.fromSeen && FROM_START.containsMatchIn(layout.lineText(line).trimStart())) {
            state.fromSeen = true
        }
        state.lineHasText = false
    }

    // --- Line edits ---------------------------------------------------------------------

    private class LineLayout(private val text: String, tabSize: Int) {
        private val tabWidth = tabSize.coerceAtLeast(1)
        private val lineStarts: IntArray
        val shifts: IntArray

        init {
            val starts = mutableListOf(0)
            for (index in text.indices) if (text[index] == '\n') starts += index + 1
            lineStarts = starts.toIntArray()
            shifts = IntArray(lineStarts.size)
        }

        fun lineOf(offset: Int): Int {
            val safe = offset.coerceIn(0, text.length)
            var lo = 0
            var hi = lineStarts.size - 1
            while (lo < hi) {
                val mid = (lo + hi + 1) / 2
                if (lineStarts[mid] <= safe) lo = mid else hi = mid - 1
            }
            return lo
        }

        fun lineStart(line: Int): Int = lineStarts[line]

        fun lineText(line: Int): String {
            val start = lineStarts[line]
            val end = if (line + 1 < lineStarts.size) lineStarts[line + 1] - 1 else text.length
            return text.substring(start, end)
        }

        fun columnOf(line: Int): Int = leadingWidth(line) + shifts[line]

        fun shiftRange(fromLine: Int, toLine: Int, delta: Int) {
            for (line in fromLine..toLine) {
                if (lineText(line).isNotBlank()) shifts[line] += delta
            }
        }

        fun render(): String {
            val builder = StringBuilder(text.length)
            for (line in lineStarts.indices) {
                val raw = lineText(line)
                if (shifts[line] == 0 || raw.isBlank()) {
                    builder.append(raw)
                } else {
                    val width = (leadingWidth(line) + shifts[line]).coerceAtLeast(0)
                    builder.append(" ".repeat(width)).append(raw.trimStart())
                }
                if (line + 1 < lineStarts.size) builder.append('\n')
            }
            return builder.toString()
        }

        private fun leadingWidth(line: Int): Int {
            var column = 0
            for (ch in lineText(line)) {
                when (ch) {
                    ' ' -> column += 1
                    '\t' -> column = ((column / tabWidth) + 1) * tabWidth
                    else -> return column
                }
            }
            return column
        }
    }
}