package io.github.shuora.mybatissqlformatter.selection

/**
 * One original-offset Document replacement produced by the region-scoped selection path.
 *
 * @property start original Document offset (leading indentation gap included).
 * @property end original Document offset just past the element end.
 * @property replacement the matching element's block slice taken from the whole-file formatted text.
 */
internal data class RegionEdit(
    val start: Int,
    val end: Int,
    val replacement: String,
)

/**
 * Plans region-scoped replacements for resolved selection regions (issue #27). The formatting
 * chain still produces a whole-file formatted text; only the selected elements' block slices are
 * spliced back onto the original Document. Every unselected byte stays outside an edit.
 *
 * Matching pairs an original selected element with its formatted counterpart by `id` when
 * present, otherwise by ordinal among unnamed elements of the same tag. A selected element that
 * cannot be matched makes [plan] return `null`: the entry then falls back to replacing the whole
 * Document instead of splicing an unmatched or wrong slice (fail-safe, no partial write).
 */
internal object RegionReplacement {

    fun plan(
        original: String,
        formatted: String,
        scope: SelectionScope.Regions,
    ): List<RegionEdit>? {
        val formattedElements = MapperTopLevelElements.parse(formatted) ?: return null
        val byId = formattedElements
            .filter { it.id != null }
            .groupBy { it.name to it.id!! }
        val unnamed = formattedElements
            .filter { it.id == null }
            .groupBy { it.name }

        val edits = mutableListOf<RegionEdit>()
        for (selected in scope.elements) {
            val match = selected.key.id?.let { byId[selected.key.name to it]?.firstOrNull() }
                ?: unnamed[selected.key.name]?.getOrNull(selected.key.unnamedOrdinal - 1)
                ?: return null

            val sliceStart = SelectionResolver.leadingGapStart(formatted, match.openStart)
            val replacement = formatted.substring(sliceStart, match.end)
            val originalSlice = original.substring(selected.blockStart, selected.blockEnd)

            // A replacement equal to the source slice changes nothing; skipping it lets the
            // session report Unchanged (no command, no undo point) on the second, idempotent pass.
            if (replacement != originalSlice) {
                edits += RegionEdit(selected.blockStart, selected.blockEnd, replacement)
            }
        }
        return edits.sortedBy { it.start }
    }

    /** Applies [edits] to [text] in descending offset order, mirroring the Document write closure. */
    fun apply(text: String, edits: List<RegionEdit>): String {
        val sb = StringBuilder(text)
        edits.sortedByDescending { it.start }.forEach { edit ->
            sb.replace(edit.start, edit.end, edit.replacement)
        }
        return sb.toString()
    }
}
