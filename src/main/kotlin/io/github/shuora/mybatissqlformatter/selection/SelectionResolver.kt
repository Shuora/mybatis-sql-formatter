package io.github.shuora.mybatissqlformatter.selection

/**
 * Maps a user caret / offset range over mapper source onto the [FormattingScope] the formatter works
 * on (issue #27, ADR-0017; issue #50, spec #49 §1). Pure, IDE-free: inputs are plain text and an
 * offset range; the only platform adaptation lives in the entry, which reads the editor selection
 * model. The scope is resolved before any formatter runs and travels unchanged through the XML
 * Layer, the SQL Layer and the replacement plan.
 *
 * Resolution rules:
 *  * no selection, caret-only (start == end), or no anchorable mapper region → [FormattingScope.WholeFile];
 *  * an offset range intersecting one top-level element → that element alone. A selection inside a
 *    SQL Island (which lives inside its statement element) therefore extends to the whole Statement
 *    Element;
 *  * an offset range intersecting several elements → all of them, in document order;
 *  * an offset range inside only inter-element whitespace, the prolog or an unrecognized region →
 *    [FormattingScope.WholeFile] (fail-safe: nothing is spliced against an unmatched fragment).
 */
internal object SelectionResolver {

    /**
     * @param text source Document text captured at action time.
     * @param selection editor selection offsets, or `null` when the editor has no selection.
     */
    fun resolve(text: String, selection: IntRange?): FormattingScope {
        if (selection == null) return FormattingScope.WholeFile
        val elements = MapperTopLevelElements.parse(text) ?: return FormattingScope.WholeFile
        if (elements.isEmpty()) return FormattingScope.WholeFile

        val lo = minOf(selection.first, selection.last).coerceIn(0, text.length)
        val hi = maxOf(selection.first, selection.last).coerceIn(0, text.length)
        if (lo == hi) return FormattingScope.WholeFile

        val selected = elements.filter { it.openStart < hi && it.end > lo }
        if (selected.isEmpty()) return FormattingScope.WholeFile

        val regions = selected.map { element ->
            SelectedElement(
                key = element.key,
                blockStart = leadingGapStart(text, element.openStart),
                blockEnd = element.end,
            )
        }
        return FormattingScope.Regions(regions)
    }

    /**
     * Start offset of the indentation whitespace preceding a tag open: the whitespace run between
     * the preceding line break and the tag. The line break itself stays outside the region, so a
     * replacement owns the element's leading indentation without stealing the previous sibling's
     * trailing line break.
     */
    fun leadingGapStart(text: String, openStart: Int): Int {
        var i = openStart - 1
        while (i >= 0 && (text[i] == ' ' || text[i] == '\t')) i--
        return if (i >= 0 && text[i] == '\n') i + 1 else openStart
    }
}
