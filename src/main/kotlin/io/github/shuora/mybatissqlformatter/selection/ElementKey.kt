package io.github.shuora.mybatissqlformatter.selection

/**
 * Identity of a top-level mapper element used to match the same element across the original
 * Document text and the whole-file formatted text (issue #27).
 *
 * @property name lowercased tag name (e.g. `select`, `resultmap`, `cache`).
 * @property id the element's `id` attribute value, or `null` when the element has none.
 * @property unnamedOrdinal 1-based ordinal among unnamed elements of the same tag; `0` when
 *   [id] is present. Idless elements are matched by document order among their own tag name.
 */
internal data class ElementKey(
    val name: String,
    val id: String?,
    val unnamedOrdinal: Int,
)

/**
 * One Minimal Complete Element (glossary: `Minimal Complete Element`) selected for formatting.
 * Offsets are character offsets inside the source Document text, captured at action time.
 *
 * @property blockStart offset of the element's leading indentation gap (indentation whitespace
 *   after the preceding line break), so a replacement can own the element's block layout.
 * @property blockEnd offset just past the element's close tag (or self-closing tag end).
 */
internal data class SelectedElement(
    val key: ElementKey,
    val blockStart: Int,
    val blockEnd: Int,
)

/**
 * Outcome of resolving a user caret / selection against the mapper source: either the whole file
 * is formatted (no selection, caret only, selection outside any element, or no anchorable mapper
 * region), or a list of selected top-level elements in document order.
 */
internal sealed interface SelectionScope {
    /** Format the whole Document (the #16 whole-file path). */
    object WholeFile : SelectionScope

    /** Format only the selected elements; every other Document byte is left untouched. */
    data class Regions(val elements: List<SelectedElement>) : SelectionScope
}
