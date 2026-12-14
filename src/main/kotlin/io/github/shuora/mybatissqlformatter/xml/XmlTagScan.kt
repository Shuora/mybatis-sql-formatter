package io.github.shuora.mybatissqlformatter.xml

/**
 * Quote-aware XML open-tag scanning (issue #57).
 *
 * Every structural carve in the SQL Layer has to find where an open tag ends. A plain `indexOf('>')`
 * or a `[^>]*>` regex is wrong for Mapper XML: a raw `>` is legal inside an attribute value, and
 * OGNL tests write it constantly — `<if test="bsflagList != null and bsflagList.length > 0">`. A
 * scan that stops at the first `>` truncates that open tag into `<if test="…length `, so the
 * remainder (` 0">`) is carved as *SQL text*: it leaks into the island, the SQL handed to the
 * engine stops being parseable, and the platform formatter silently stops formatting everything
 * after that point in the statement (`issue #57`, `docs/research/issue-57-tag-scan.md`).
 *
 * The scanner only understands what the carve needs: a tag name, whether the tag closes itself, and
 * the offset just past the closing `>`. Attribute quoting follows XML rules — `"` and `'` both
 * delimit, and the delimiter ends at the next matching quote.
 */
internal object XmlTagScan {

    /** One open tag: [name] as written, `[start, endExclusive)` covering `<` through `>`. */
    data class OpenTag(
        val name: String,
        val start: Int,
        val endExclusive: Int,
        val selfClosing: Boolean,
    )

    /** Tag names whose body is a SQL region (issue #16 / ADR-0016, unchanged set). */
    private val STATEMENT_TAGS = setOf("select", "insert", "update", "delete", "sql")

    /**
     * Parses the open tag that starts at [lt]. Returns `null` when [lt] does not start an element
     * open tag (comment, CDATA, close tag, bogus markup) or when the tag never closes.
     */
    fun openTagAt(text: String, lt: Int): OpenTag? {
        if (lt < 0 || lt >= text.length || text[lt] != '<') return null
        var i = lt + 1
        if (i >= text.length) return null
        if (!text[i].isLetter() && text[i] != '_') return null
        val nameStart = i
        while (i < text.length && (text[i].isLetterOrDigit() || text[i] == '_' || text[i] == ':' ||
                text[i] == '.' || text[i] == '-')
        ) {
            i++
        }
        val name = text.substring(nameStart, i)
        var quote: Char? = null
        while (i < text.length) {
            val c = text[i]
            if (quote != null) {
                if (c == quote) quote = null
            } else {
                when (c) {
                    '"', '\'' -> quote = c
                    '>' -> return OpenTag(name, lt, i + 1, i > lt && text[i - 1] == '/')
                    '<' -> return null
                }
            }
            i++
        }
        return null
    }

    /** First statement-element open tag at or after [from], skipping anything that is not one. */
    fun findStatementOpen(text: String, from: Int): OpenTag? {
        var i = from
        while (i < text.length) {
            val lt = text.indexOf('<', i)
            if (lt < 0) return null
            val tag = openTagAt(text, lt)
            if (tag != null && tag.name.lowercase() in STATEMENT_TAGS) return tag
            i = if (tag != null) tag.endExclusive else lt + 1
        }
        return null
    }

    /**
     * Offset just past the next `<name …>` open tag at or after [from], or `null`. Used for
     * depth-counted close matching: an open tag of the same name has to be recognised with the same
     * quote rule, otherwise a `>` inside its attribute value looks like a close.
     */
    fun nextOpenEnd(text: String, name: String, from: Int): Int? {
        var i = from
        while (i < text.length) {
            val lt = text.indexOf('<', i)
            if (lt < 0) return null
            val tag = openTagAt(text, lt)
            if (tag != null && tag.name.equals(name, ignoreCase = true)) return tag.endExclusive
            i = if (tag != null) tag.endExclusive else lt + 1
        }
        return null
    }
}