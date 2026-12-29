package io.github.shuora.mybatissqlformatter.xml

import io.github.shuora.mybatissqlformatter.MapperXmlDetector
import io.github.shuora.mybatissqlformatter.backfill.BackfillResult
import io.github.shuora.mybatissqlformatter.backfill.TokenAnchoredBackfill
import io.github.shuora.mybatissqlformatter.failure.FailureCategory
import io.github.shuora.mybatissqlformatter.failure.FailureDescriptions
import io.github.shuora.mybatissqlformatter.failure.FailureSink
import io.github.shuora.mybatissqlformatter.progress.FormatPerfTracer
import io.github.shuora.mybatissqlformatter.progress.FormatProgress
import io.github.shuora.mybatissqlformatter.selection.FormattingScope
import io.github.shuora.mybatissqlformatter.selection.MapperTopLevelElements
import io.github.shuora.mybatissqlformatter.selection.SelectionResolver

/**
 * XML Layer orchestration for issue #13 (`docs/adr/0009-xml-layer.md`; issue #50, spec #49 §2):
 * the pure, IDE-free composition behind the [io.github.shuora.mybatissqlformatter.MapperXmlFormatter] seam.
 *
 * Two paths share the mapper gate, the injected [XmlFragmentHost] boundary and the token-anchored
 * backfill:
 *
 *  * **WholeFile path** ([FormattingScope.WholeFile], unchanged since issue #13): [MapperDocument]
 *    carves prolog / root open tag / body fragment / close tag / trailing tail; the host formats
 *    the whole body fragment; the backfilled body is reassembled between the opaque prolog and
 *    close tag. Issue #53 (spec #49 §7, "Whole-file SQL 文本遮罩（B）") masks each SQL island interior
 *    with a short [SqlTextMasker] sentinel before the host sees the body, and restores the captured
 *    interiors after the host laid out the tags; the Regions path never masks.
 *  * **Subtree path** ([FormattingScope.Regions], issue #50): each selected Minimal Complete
 *    Element's block is de-indented to column 0 before it reaches the existing host, so the
 *    synthetic wrapper root sees the element as a root child in the same layout level as a
 *    WholeFile body element. Token-anchored backfill adopts the formatter's relative whitespace
 *    only; every anchored token's text stays verbatim. The element's original block prefix is then
 *    restored as a constant indent on every nonblank backfilled line, while the host owns the
 *    nested relative layout. The backfilled block is spliced back onto its original
 *    `blockStart..blockEnd`, and every byte outside a region is copied untouched. Regions are
 *    processed in document order; replacements are applied to the reassembled text in descending
 *    offset order.
 *
 * Pipeline, in order:
 *
 *  1. **Mapper gate.** Non-Mapper XML and non-XML text leave untouched ([MapperXmlDetector]); the
 *     detector negative path is a strict no-op, same characters and line endings.
 *  2. **Document parse.** [MapperDocument] exposes the anchorable `<mapper> ... </mapper>` region; a
 *     document without one keeps the original and reports [FailureCategory.MALFORMED_DOCUMENT].
 *  3. **SQL-island mask (WholeFile only).** [SqlTextMasker] replaces island interiors with sentinels,
 *     keeping boundary whitespace; tags, attributes, comments, CDATA, placeholders and entities are
 *     untouched. A sentinel-collision or structural mismatch skips masking and leaves the host input
 *     as the original body.
 *  4. **Platform XML formatting (injected).** A missing host, a `null` host result or any host
 *     exception means "keep the original block": no partial write.
 *  5. **Sentinel restore.** Captured interiors are substituted back into the host result before the
 *     backfill runs, so the backfill anchors the original token sequence against a fragment that
 *     carries original island text; the invariant "token text from the original, whitespace from the
 *     formatter" is unchanged (issue #53 acceptance #5). A restore round-trip failure leaves the
 *     sentinel-bearing fragment for the backfill, which fails safe on the token mismatch.
 *  6. **Token-anchored backfill.** [TokenAnchoredBackfill] aligns trimmed original and formatted
 *     fragment on the ordered token sequence. On any anchor failure the whole region stays
 *     untouched; on success the formatted fragment contributes whitespace only, while every token
 *     text (SQL island words, placeholders, attribute values, CDATA and entities) comes from the
 *     original.
 *  7. **Reassembly.** WholeFile keeps the opaque prolog, root tags and trailing tail; the subtree
 *     path replaces only the selected block slices, leaving all other source bytes in place.
 *
 * Cancellation and progress (issue #30): a [FormatProgress] checkpoint runs before the detached XML
 * reformat and again before the token-anchored backfill. The detached document is throwaway: even
 * if cancellation lands while the platform formatter runs on it, the real Document is untouched
 * because no write happens in the plan phase (ADR-0008 §"Invariant enforced by shape").
 *
 * Failure reporting (issue #29, ADR-0014): malformed documents, host failures and backfill
 * mismatches are recorded on the [FailureSink] with a mapped [FailureCategory]; the sink observes
 * a degradation that already kept the original bytes and never changes the layer's return. A
 * failed region in the subtree path keeps its own original block; other regions are unaffected.
 *
 * SQL Island boundary (ADR-0009 §"SQL Island preservation"): the XML Layer does not parse SQL and
 * does not call the SQL formatter. A statement element's SQL text reaches the output as original
 * token text; the XML formatter must not rewrite token text, and the backfill refuses to apply a
 * formatted fragment that did not. SQL token casing, comma placement and SQL indentation belong to
 * the SQL Layer (issue #14) and are out of scope here.
 *
 * This class holds no Project, PSI, `CodeStyleSettings` or service lookup; inputs and outputs are
 * plain strings.
 */
internal class XmlLayerFormatter(
    private val host: XmlFragmentHost?,
    private val failureSink: FailureSink = FailureSink.NONE,
    private val progress: FormatProgress = FormatProgress.NONE,
    private val maskSqlText: Boolean = true,
    /** Caller already passed the Mapper gate for this pass; skip the duplicate scan. */
    private val mapperAlreadyDetected: Boolean = false,
) {

    fun format(text: String, scope: FormattingScope = FormattingScope.WholeFile): String {
        if (!mapperAlreadyDetected && !MapperXmlDetector.isMapperXml(text)) return text

        val doc = MapperDocument.parse(text) ?: run {
            failureSink.onFailure(
                FailureCategory.MALFORMED_DOCUMENT,
                "mapper document exposed no anchorable <mapper> ... </mapper> region.",
            )
            return text
        }

        return when (scope) {
            FormattingScope.WholeFile -> formatWholeFile(text, doc)
            is FormattingScope.Regions -> formatRegions(text, scope)
        }
    }

    private fun formatWholeFile(text: String, doc: MapperDocument): String {
        progress.setPhase(PHASE_XML_LAYOUT)
        progress.checkCancelled()

        // Issue #53: mask SQL island interiors before the XML host parses the body; boundary
        // whitespace, tags, attributes, comments, CDATA, placeholders and entities stay as-is.
        // A null mask (sentinel collision or unbalanced structural carve) leaves the host input
        // identical to the unmasked WholeFile path.
        val mask = FormatPerfTracer.measure("XML_MASK") {
            if (maskSqlText) SqlTextMasker.mask(doc.body) else null
        }
        val hostInput = mask?.masked ?: doc.body

        var hostThrew = false
        val formattedFragment = FormatPerfTracer.measure("XML_HOST") {
            try {
                host?.formatFragment(hostInput)
            } catch (t: Throwable) {
                hostThrew = true
                failureSink.onFailure(FailureCategory.XML_FRAGMENT_FAILED, FailureDescriptions.describe(t))
                null
            }
        }
        if (formattedFragment == null) {
            // A `null` host is the disabled-seam case (layer intentionally skipped), not a
            // failure; a supplied host that threw was already reported in the catch above, so
            // only a supplied host that silently yielded no fragment is reported here.
            if (host != null && !hostThrew) {
                failureSink.onFailure(
                    FailureCategory.XML_FRAGMENT_FAILED,
                    "XML fragment host returned no formatted fragment.",
                )
            }
            return text
        }

        progress.checkCancelled()

        // Restore island interiors before anchoring: the backfill then compares the original
        // token sequence against a fragment that carries original island text, while adopting the
        // formatter's whitespace only. A failed restore keeps the sentinel-bearing fragment; the
        // strict token-anchored backfill fails safe instead of writing a half-restored fragment.
        val fragmentForBackfill = if (mask != null) {
            FormatPerfTracer.measure("XML_UNMASK") {
                SqlTextMasker.restore(formattedFragment, mask.islands) ?: formattedFragment
            }
        } else {
            formattedFragment
        }

        val originalTrimmed = doc.body.trim()
        val formattedTrimmed = fragmentForBackfill.trim()
        val backfill = FormatPerfTracer.measure("XML_BACKFILL") {
            TokenAnchoredBackfill.backfill(originalTrimmed, formattedTrimmed)
        }
        if (backfill !is BackfillResult.Success) {
            val failure = backfill as BackfillResult.Failure
            failureSink.onFailure(FailureCategory.BACKFILL_MISMATCH, failure.message)
            return text
        }

        val eol = dominantEol(doc.body)
        val leadingGap = leadingGap(formattedFragment, eol)
        val trailingGap = trailingGap(formattedFragment, eol)

        return doc.prolog + doc.openTag + leadingGap + backfill.text + trailingGap +
            doc.closeTag + doc.trailing
    }

    /**
     * Subtree path (issue #50): format each selected element block as its own fragment and splice
     * the backfilled block back onto its original offsets. A region that fails host formatting or
     * token anchoring keeps its original block; it never blocks another region. The subtree path
     * deliberately does not mask SQL text (spec #49 §7: the selection path keeps the original SQL
     * text and runs the subtree host on it).
     */
    private fun formatRegions(text: String, scope: FormattingScope.Regions): String {
        progress.setPhase(PHASE_XML_SUBTREE)
        progress.checkCancelled()

        val edits = mutableListOf<RegionSlice>()
        val currentElements = MapperTopLevelElements.parse(text)
        scope.elements.forEach { selected ->
            // Issue #50 follow-up: the ElementKey is stable across the XML Layer's own subtree edit,
            // the SQL Layer's island replacement and a later Document layout pass. The pre-action
            // blockStart/blockEnd snapshot must not be reused as a current-text offset: when those
            // offsets have moved, a stale slice can splice the selected replacement into an adjacent
            // unselected element and rewrite its outside bytes.
            val currentMatch = currentElements?.let { MapperTopLevelElements.findByKey(it, selected.key) }
            val blockStart = currentMatch?.let { SelectionResolver.leadingGapStart(text, it.openStart) } ?: -1
            val blockEnd = currentMatch?.end ?: -1
            if (currentMatch == null || blockStart < 0 || blockEnd > text.length || blockStart >= blockEnd) {
                failureSink.onFailure(
                    FailureCategory.BACKFILL_MISMATCH,
                    "selected element ${selected.key} could not be re-anchored in the current Document; " +
                        "the region is kept verbatim.",
                )
                return@forEach
            }

            val originalBlock = text.substring(blockStart, blockEnd)
            val eol = dominantEol(originalBlock)
            val sourceBlockLf = originalBlock.replace("\r\n", "\n")
            val sourcePrefix = blockLeadingGap(sourceBlockLf)
            val bareSource = stripBlockPrefix(sourceBlockLf, sourcePrefix)

            var hostThrew = false
            val formattedBlock = FormatPerfTracer.measure("XML_HOST") {
                try {
                    host?.formatFragment(bareSource)
                } catch (t: Throwable) {
                    hostThrew = true
                    failureSink.onFailure(FailureCategory.XML_FRAGMENT_FAILED, FailureDescriptions.describe(t))
                    null
                }
            }
            if (formattedBlock == null) {
                if (host != null && !hostThrew) {
                    failureSink.onFailure(
                        FailureCategory.XML_FRAGMENT_FAILED,
                        "XML fragment host returned no formatted fragment for a selected region.",
                    )
                }
                return@forEach
            }

            progress.checkCancelled()

            val formattedLf = formattedBlock.replace("\r\n", "\n")
            val hostPrefix = blockLeadingGap(formattedLf)
            val bareFormatted = stripBlockPrefix(formattedLf, hostPrefix)
            val backfill = FormatPerfTracer.measure("XML_BACKFILL") {
                TokenAnchoredBackfill.backfill(bareSource, bareFormatted)
            }
            if (backfill !is BackfillResult.Success) {
                val failure = backfill as BackfillResult.Failure
                failureSink.onFailure(FailureCategory.BACKFILL_MISMATCH, failure.message)
                return@forEach
            }

            val restoredLf = restoreBlockPrefix(backfill.text.replace("\r\n", "\n"), sourcePrefix)
            val restoredBlock = restoredLf.replace("\n", eol)
            if (restoredBlock != originalBlock) {
                edits += RegionSlice(blockStart, blockEnd, restoredBlock)
            }
        }

        if (edits.isEmpty()) return text

        val reassembled = StringBuilder(text)
        edits.sortedByDescending { it.start }.forEach { edit ->
            reassembled.replace(edit.start, edit.end, edit.replacement)
        }
        return reassembled.toString()
    }

    private data class RegionSlice(val start: Int, val end: Int, val replacement: String)

    private fun dominantEol(text: String): String = if (text.contains("\r\n")) "\r\n" else "\n"

    /** Leading indentation on the first nonblank line; any preceding line break belongs to the surrounding document. */
    private fun blockLeadingGap(block: String): String {
        val first = block.indexOfFirst { !it.isWhitespace() }
        if (first < 0) return ""
        val before = block.substring(0, first)
        return before.substringAfterLast('\n', before)
    }

    /** Removes a block's base indentation from every nonblank line, leaving nested relative indentation for the host. */
    private fun stripBlockPrefix(block: String, prefix: String): String =
        block.split("\n").joinToString("\n") { line ->
            when {
                line.isBlank() -> line
                prefix.isEmpty() -> line
                line.startsWith(prefix) -> line.removePrefix(prefix)
                else -> line.trimStart()
            }
        }

    /** Restores the selected block's original base indentation without changing the host-owned nested relative layout. */
    private fun restoreBlockPrefix(block: String, prefix: String): String {
        if (prefix.isEmpty()) return block
        return block.split("\n").joinToString("\n") { line ->
            if (line.isBlank()) line else prefix + line
        }
    }

    /**
     * Leading gap between the root open tag and the first formatted unit: one line break plus
     * the first child's indentation as it appears after the last newline in the formatted
     * fragment. Blank lines the fragment carried after its open boundary are not preserved; the
     * fragment is an interior region of the reassembled document, not a replaced source region.
     */
    private fun leadingGap(formatted: String, eol: String): String {
        val first = formatted.indexOfFirst { !it.isWhitespace() }
        if (first < 0) return ""
        val before = formatted.substring(0, first)
        if (!before.contains('\n')) return before
        val indent = before.substringAfterLast('\n', "")
        return eol + indent
    }

    /** Trailing gap between the last formatted unit and the root close tag: one line break. */
    private fun trailingGap(formatted: String, eol: String): String {
        val last = formatted.indexOfLast { !it.isWhitespace() }
        return if (last < 0) "" else eol
    }

    private companion object {
        private const val PHASE_XML_LAYOUT = "Formatting XML layout"
        private const val PHASE_XML_SUBTREE = "Formatting selected XML elements"
    }
}