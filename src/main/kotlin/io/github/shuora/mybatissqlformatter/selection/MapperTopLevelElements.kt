package io.github.shuora.mybatissqlformatter.selection

import io.github.shuora.mybatissqlformatter.xml.MapperEnvelope
import java.util.Locale

/**
 * Plain-text decomposition of a mapper's top-level elements (issue #27, ADR-0017). This mirrors
 * the IDE-free seam rules of the rest of the formatter: no PSI, no Project, no XML parser. The
 * scan only needs enough structure to (a) decide whether an offset range intersects an element and
 * (b) match the same element between the original and the formatted whole-file text.
 *
 * The mapper root / prolog region is delegated to the shared [MapperEnvelope] parse point
 * (issue #35, ADR-0021); this type keeps only the selection policy: the anchorable root is a
 * paired `<mapper>` tag (name matched case-insensitively, as the previous scanner did), and the
 * element scan lives inside the envelope body region.
 *
 * Recognized top-level elements are the Statement Elements (`select`, `insert`, `update`,
 * `delete`, `sql`) and the non-SQL top-level MyBatis elements (`resultMap`, `cache`, `cache-ref`,
 * `parameterMap`, `include`). Boundary tags (`if`, `where`, `foreach`, ...) live inside statement
 * bodies and are never top-level elements here.
 */
internal data class MapperElement(
    val name: String,
    val id: String?,
    val openStart: Int,
    val openEnd: Int,
    val end: Int,
    val selfClosing: Boolean,
    val unnamedOrdinal: Int,
) {
    val key: ElementKey get() = ElementKey(name, id, unnamedOrdinal)
}

internal object MapperTopLevelElements {

    /**
     * Single ElementKey match rule shared by the SQL Layer's scope ranges and the XML replacement
     * plan (issue #50, spec #49 §3). Matching is `name` + `id` for identified elements, and document
     * ordinal among unnamed elements of the same tag for idless elements; callers must not rebuild
     * this grouping rule in another layer.
     */
    fun findByKey(elements: List<MapperElement>, key: ElementKey): MapperElement? =
        elements.firstOrNull { it.key == key }

    // The `/` is excluded from the attribute group so it is reserved for the self-closing group:
    // otherwise a greedy attribute group swallows `/>` and the tag is mistaken for a paired tag.
    private val OPEN_TAG = Regex(
        "<([A-Za-z_][\\w.-]*)((?:[^>\"'/]|\"[^\"]*\"|'[^']*')*)(/?)>",
        RegexOption.IGNORE_CASE,
    )
    private val ID_ATTR = Regex("\\bid\\s*=\\s*\"([^\"]*)\"", RegexOption.IGNORE_CASE)
    private val COMMENT = Regex("<!--[\\s\\S]*?-->")
    private val CDATA = Regex("<!\\[CDATA\\[[\\s\\S]*?\\]\\]>")

    private val KNOWN = setOf(
        "select", "insert", "update", "delete", "sql",
        "resultmap", "cache", "cache-ref", "parametermap", "include",
    )

    /**
     * Scans [text] for top-level mapper elements. Returns `null` when no anchorable
     * `<mapper> ... </mapper>` region exists; the caller then falls back to the whole-file path.
     * Offsets are offsets inside [text].
     */
    fun parse(text: String): List<MapperElement>? {
        val envelope = MapperEnvelope.parse(text) as? MapperEnvelope.Present ?: return null
        if (!envelope.rootName.equals("mapper", ignoreCase = true) ||
            envelope.selfClosing ||
            envelope.closeStart == null
        ) {
            return null
        }

        val bodyStart = envelope.bodyStart
        val bodyEnd = envelope.bodyEnd

        val elements = mutableListOf<MapperElement>()
        val unnamedCount = mutableMapOf<String, Int>()
        var cursor = bodyStart

        while (cursor < bodyEnd) {
            val openMatch = OPEN_TAG.find(text, cursor)
            val commentMatch = COMMENT.find(text, cursor)
            val cdataMatch = CDATA.find(text, cursor)
            val next = listOfNotNull(openMatch, commentMatch, cdataMatch)
                .minByOrNull { it.range.first }
                ?: break
            if (next.range.first >= bodyEnd) break

            when {
                next === commentMatch || next === cdataMatch -> {
                    cursor = next.range.last + 1
                    continue
                }
            }

            val name = openMatch!!.groupValues[1].lowercase(Locale.ROOT)
            val selfClosing = openMatch.groupValues[3] == "/"
            if (!KNOWN.contains(name)) {
                // Unknown top-level tag: skip past the open tag opaquely; its internals are not a
                // formatting unit for this ticket, and a selection inside it falls back whole-file.
                cursor = openMatch.range.last + 1
                continue
            }

            val id = ID_ATTR.find(openMatch.groupValues[2])?.groupValues[1]?.takeIf { it.isNotEmpty() }
            val openStart = openMatch.range.first
            val openEnd = openMatch.range.last + 1
            val end: Int = if (selfClosing) {
                openEnd
            } else {
                val closeTag = Regex(
                    "</" + Regex.escape(openMatch.groupValues[1]) + "\\s*>",
                    RegexOption.IGNORE_CASE,
                ).find(text, openEnd) ?: break
                closeTag.range.last + 1
            }
            val ordinal = if (id == null) (unnamedCount[name] ?: 0) + 1 else 0
            if (id == null) unnamedCount[name] = ordinal

            elements += MapperElement(name, id, openStart, openEnd, end, selfClosing, ordinal)
            cursor = end
        }
        return elements
    }
}
