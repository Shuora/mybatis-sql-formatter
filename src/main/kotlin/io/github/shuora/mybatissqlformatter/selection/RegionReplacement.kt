package io.github.shuora.mybatissqlformatter.selection

/**
 * One original-offset Document replacement produced by the region-scoped selection path.
 *
 * @property start original Document offset (leading indentation gap included).
 * @property end original Document offset just past the element end.
 * @property replacement the matching element's block slice taken from the scoped formatter output.
 */
internal data class RegionEdit(
    val start: Int,
    val end: Int,
    val replacement: String,
)

/**
 * Plans region-scoped replacements for resolved selection regions (issue #27; issue #50 keeps this
 * planner as the replacement-anchor seam, but removes the pre-#50 whole-file fallback).
 *
 * The #50 Formatting Scope itself limits XML and SQL formatting to the selected subtrees; this
 * planner only decides whether each selected element's block can be matched back onto the
 * formatter output. Matching pairs a selected element with its counterpart by [ElementKey]:
 * `name` + `id` when an `id` attribute is present, otherwise by 1-based ordinal among unnamed
 * elements of the same tag.
 *
 * A selected element that cannot be matched in either the formatter output or the current Document
 * makes the planner return `null`. Under issue #50 the entry then leaves the Document untouched and
 * reports [io.github.shuora.mybatissqlformatter.failure.FailureCategory.BACKFILL_MISMATCH]; it must
 * **not** fall back to replacing the whole Document, because that would rewrite bytes outside the
 * selection (spec #49 §8, issue #50 acceptance criterion 4).
 */
internal object RegionReplacement {

    /**
     * Plans edits anchored on the pre-action source offsets carried by [SelectedElement.blockStart]
     * / [SelectedElement.blockEnd]. This overload stays unchanged for the common no-platform-rewrite
     * entry path and for the existing selection seam tests.
     */
    fun plan(
        original: String,
        formatted: String,
        scope: FormattingScope.Regions,
    ): List<RegionEdit>? {
        val formattedElements = MapperTopLevelElements.parse(formatted) ?: return null

        val edits = mutableListOf<RegionEdit>()
        for (selected in scope.elements) {
            val match = MapperTopLevelElements.findByKey(formattedElements, selected.key) ?: return null

            val sliceStart = SelectionResolver.leadingGapStart(formatted, match.openStart)
            val replacement = formatted.substring(sliceStart, match.end)
            val originalSlice = original.substring(selected.blockStart, selected.blockEnd)

            // Only a byte-identical replacement is a true no-op. Indentation is plugin-owned XML /
            // SQL output, so an indentation correction still requires a RegionEdit; the planner
            // must not collapse a selected formatting fix to "equivalent".
            if (replacement != originalSlice) {
                edits += RegionEdit(selected.blockStart, selected.blockEnd, replacement)
            }
        }
        return edits.sortedBy { it.start }
    }

    /**
     * Plans edits anchored on the **current Document text**, re-locating each selected element by
     * its [ElementKey] instead of reusing the pre-action [SelectedElement.blockStart] /
     * [SelectedElement.blockEnd] offsets.
     *
     * Issue #50 follow-up: the standard ReformatCode processor applies the platform's own XML
     * layout before this entry's `afterActionPerformed` listener runs, so the Document text and
     * offsets almost never match the pre-action snapshot on a fresh, unformatted mapper. The selected
     * block is then found again in [current] by `name` + `id` (or unnamed ordinal), and the
     * formatter-output block for the same key replaces that current block. Bytes outside every
     * matched block stay untouched. When a key matches neither [current] nor [formatted] — element
     * pasted, deleted, renamed, or structurally reordered — the planner returns `null` and the entry
     * reports [io.github.shuora.mybatissqlformatter.failure.FailureCategory.BACKFILL_MISMATCH]
     * without a whole-file replacement.
     */
    fun planForCurrent(
        current: String,
        formatted: String,
        scope: FormattingScope.Regions,
    ): List<RegionEdit>? {
        val formattedElements = MapperTopLevelElements.parse(formatted) ?: return null
        val currentElements = MapperTopLevelElements.parse(current) ?: return null

        val edits = mutableListOf<RegionEdit>()
        for (selected in scope.elements) {
            val formattedMatch = MapperTopLevelElements.findByKey(formattedElements, selected.key) ?: return null
            val currentMatch = MapperTopLevelElements.findByKey(currentElements, selected.key) ?: return null

            val sliceStart = SelectionResolver.leadingGapStart(formatted, formattedMatch.openStart)
            val replacement = formatted.substring(sliceStart, formattedMatch.end)
            val targetStart = SelectionResolver.leadingGapStart(current, currentMatch.openStart)
            val targetEnd = currentMatch.end
            val currentSlice = current.substring(targetStart, targetEnd)

            if (replacement != currentSlice) {
                edits += RegionEdit(targetStart, targetEnd, replacement)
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
