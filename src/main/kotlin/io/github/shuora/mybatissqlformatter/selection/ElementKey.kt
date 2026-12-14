package io.github.shuora.mybatissqlformatter.selection

/**
 * Identity of a top-level mapper element used to match the same element across the original
 * Document text and the XML Layer's result (issue #27, spec #49 §3).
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
 * @property key stable identity reused to attribute SQL islands after the XML Layer changed
 *   offsets (spec #49 §3); raw offsets are used only by the final replacement plan.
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
 * Formatting Scope (glossary: `Formatting Scope`, spec #49 §1, issue #50): the formatting reach
 * resolved from the editor selection before any formatter runs. It is a first-class input shared
 * by the XML Layer, the SQL Layer and the replacement plan — the chain never formats the whole
 * Document first and only splices a selected slice afterwards.
 *
 * Resolution rules follow [SelectionResolver] and the Minimal Complete Element rule:
 *  * no selection, caret-only, or zero-length selection → [WholeFile];
 *  * a selection intersecting one or more top-level elements → [Regions], in document order;
 *  * a selection limited to inter-element whitespace, the prolog, the tail, or an unanchorable
 *    region → [WholeFile] (fail-safe: nothing is spliced against an unmatched fragment).
 */
internal sealed interface FormattingScope {
    /** Format the whole Document (the #16 whole-file path); every existing overload delegates here. */
    object WholeFile : FormattingScope

    /** Format only the selected Minimal Complete Elements; every other Document byte is kept untouched. */
    data class Regions(val elements: List<SelectedElement>) : FormattingScope
}
