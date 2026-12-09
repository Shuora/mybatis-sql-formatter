package io.github.shuora.mybatissqlformatter.test

import org.junit.Assert

/**
 * Test-only byte-conservation facility for XML attribute assignments `name="value"` / `name='value'`
 * (issue #22, "OGNL 表达式不改写"; reused again by the idempotence / failure-dedup ticket #28).
 *
 * The attribute inventory is extracted in document order as an ordered slice: attribute name,
 * opening quote character and the raw inner value bytes (without the surrounding quotes). The
 * conservation claim is deliberately narrower than an XML parse:
 *
 *  * every OGNL expression carried by a `test` attribute — `and` / `or` / `!=` / `==` / `''` /
 *    nested `()` / `.length()` / `@Class@method()` / ternary `?:` / mixed single-double quotes /
 *    `&amp;&amp;` and `&lt;` entity forms — must survive character-for-character;
 *  * every `${...}` substitution carried by an attribute value (e.g. `collection="${prefix}List"`)
 *    must keep its marker and inner bytes;
 *  * an OGNL token shaped like a SQL keyword (`and`, `in`, `like`, `order`, `group`) must not be
 *    re-cased or otherwise rewritten by the SQL formatter's keyword case rule — attribute values
 *    never reach the SQL island engine;
 *  * the attribute quote style (single vs double) must not be switched, and an entity reference
 *    inside a value must not be decoded.
 *
 * Whitespace outside attribute slices is free to change (indentation, line breaks); token text is
 * not. CDATA sections and XML comments are skipped: their interior is literal text, not markup, and
 * an `name="value"`-shaped spelling inside one must not enter the inventory. Boolean attributes
 * without `=` are not captured; unquoted attribute values are not supported by this scanner.
 */
object AttributeConservation {

    /** One captured attribute assignment: the [name], its opening [quote], the raw inner [value]
     *  bytes (quotes excluded), and the full source slice [raw] (`name=quote value quote`). */
    data class AttributeSlice(
        val name: String,
        val quote: Char,
        val value: String,
        val raw: String,
    )

    /** Attribute slices of [text] in document order; an empty list when none occur. */
    fun extract(text: String): List<AttributeSlice> {
        val slices = mutableListOf<AttributeSlice>()
        var i = 0
        val n = text.length
        while (i < n) {
            when {
                text.startsWith("<!--", i) -> i = skipTo(text, i + 4, "-->")
                text.startsWith("<![CDATA[", i, ignoreCase = true) -> i = skipTo(text, i + 9, "]]>")
                text[i] == '<' -> i = scanTag(text, i, slices)
                else -> i++
            }
        }
        return slices
    }

    /**
     * Asserts the ordered attribute inventory of [before] and [after] is identical: same count,
     * same attribute name, same quote character and same inner value bytes at every position;
     * formatting must not add, remove, reorder, rename, requote or re-encode an attribute. Fails
     * with a per-position diff listing the first mismatches.
     */
    fun assertConserved(label: String, before: String, after: String) {
        val beforeSlices = extract(before)
        val afterSlices = extract(after)
        val problems = mutableListOf<String>()

        if (beforeSlices.size != afterSlices.size) {
            problems += "attribute count differs: before=${beforeSlices.size}, after=${afterSlices.size} " +
                "(an attribute was added, removed or unquoted)"
        }

        for (index in 0 until minOf(beforeSlices.size, afterSlices.size)) {
            val b = beforeSlices[index]
            val a = afterSlices[index]
            if (b.name != a.name) {
                problems += "position $index: attribute name before='${b.name}' after='${a.name}'"
            }
            if (b.quote != a.quote) {
                problems += "position $index: quote style for '${b.name}' changed: " +
                    "before='${b.quote}' after='${a.quote}'"
            }
            if (b.value != a.value) {
                problems += "position $index: attribute '${b.name}' value before=${describe(b.value)} " +
                    "after=${describe(a.value)}"
            }
        }

        Assert.assertTrue(
            "[$label] attribute values are not conserved:\n" + problems.joinToString("\n"),
            problems.isEmpty(),
        )
    }

    // --- Scanner ---------------------------------------------------------------

    private fun skipTo(text: String, from: Int, marker: String): Int {
        val end = text.indexOf(marker, from)
        return if (end < 0) text.length else end + marker.length
    }

    private fun scanTag(s: String, start: Int, out: MutableList<AttributeSlice>): Int {
        var i = start + 1
        if (i < s.length && s[i] == '/') i++
        // A `<` that does not open a name-bearing markup declaration is left for the outer loop;
        // jump to the next `>` so a stray comparison character cannot swallow attribute slices.
        if (i >= s.length || !(s[i].isLetter() || s[i] == '_')) {
            return skipTo(s, start + 1, ">")
        }
        while (i < s.length && isNameChar(s[i])) i++

        while (i < s.length && s[i] != '>') {
            when {
                s[i].isWhitespace() -> i++
                s[i] == '/' -> i++
                else -> {
                    val nameStart = i
                    while (i < s.length && isNameChar(s[i])) i++
                    val attrName = s.substring(nameStart, i)

                    var gap = i
                    while (gap < s.length && s[gap].isWhitespace()) gap++
                    if (gap < s.length && s[gap] == '=') {
                        var valueCursor = gap + 1
                        while (valueCursor < s.length && s[valueCursor].isWhitespace()) valueCursor++
                        if (valueCursor < s.length && (s[valueCursor] == '\'' || s[valueCursor] == '"')) {
                            val quote = s[valueCursor]
                            val valueStart = valueCursor + 1
                            var valueEnd = valueStart
                            while (valueEnd < s.length) {
                                val c = s[valueEnd]
                                if (c == '\\') {
                                    valueEnd += 2
                                    continue
                                }
                                if (c == quote) {
                                    if (s.getOrNull(valueEnd + 1) == quote) {
                                        valueEnd += 2 // doubled quote, XML / literal escape spelling
                                        continue
                                    }
                                    break
                                }
                                valueEnd++
                            }
                            val end = minOf(valueEnd, s.length)
                            val raw = s.substring(nameStart, minOf(valueEnd + 1, s.length))
                            out += AttributeSlice(attrName, quote, s.substring(valueStart, end), raw)
                            i = minOf(valueEnd + 1, s.length)
                            continue
                        }
                    }
                    // Boolean attribute or unquoted value: advance past the name to avoid a loop.
                    if (i < s.length && s[i] != '>') i++
                }
            }
        }
        return if (i < s.length && s[i] == '>') i + 1 else s.length
    }

    private fun isNameChar(c: Char): Boolean =
        c.isLetterOrDigit() || c == '_' || c == '-' || c == '.'

    private fun describe(value: String): String {
        val escaped = value.replace("\\", "\\\\").replace("'", "\\'").replace("\n", "\\n").replace("\r", "\\r")
        return "'$escaped'"
    }
}
