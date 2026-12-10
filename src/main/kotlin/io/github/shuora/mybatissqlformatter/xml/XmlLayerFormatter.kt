package io.github.shuora.mybatissqlformatter.xml

import io.github.shuora.mybatissqlformatter.MapperXmlDetector
import io.github.shuora.mybatissqlformatter.backfill.BackfillResult
import io.github.shuora.mybatissqlformatter.backfill.TokenAnchoredBackfill
import io.github.shuora.mybatissqlformatter.failure.FailureCategory
import io.github.shuora.mybatissqlformatter.failure.FailureDescriptions
import io.github.shuora.mybatissqlformatter.failure.FailureSink
import io.github.shuora.mybatissqlformatter.progress.FormatPerfTracer
import io.github.shuora.mybatissqlformatter.progress.FormatProgress

/**
 * XML Layer orchestration for issue #13 (`docs/adr/0009-xml-layer.md`): the pure, IDE-free
 * composition behind the [io.github.shuora.mybatissqlformatter.MapperXmlFormatter] seam.
 *
 * Pipeline, in order (the single insertion point later tickets compose around):
 *
 *  1. **Mapper gate.** Non-Mapper XML and non-XML text leave untouched ([MapperXmlDetector]); the
 *     detector negative path is a strict no-op, same characters and line endings.
 *  2. **Region split.** [MapperDocument] carves the opaque prolog / root open tag / body fragment /
 *     close tag / trailing tail. A document that exposes no anchorable region keeps the original.
 *  3. **Platform XML formatting (injected).** [XmlFragmentHost] — the only platform dependency —
 *     formats the body fragment under `Code Style | XML`. A missing host, a `null` host result or
 *     any host exception means "keep the original fragment": no partial write.
 *  4. **Token-anchored backfill.** [TokenAnchoredBackfill] aligns the trimmed original and formatted
 *     fragment on the ordered token sequence. On any anchor failure (token count / kind / text /
 *     protected-span mismatch) the whole document stays untouched; on success the formatted
 *     fragment contributes whitespace only — interior token gaps and the leading/trailing fragment
 *     whitespace — while every token text (including SQL island words, placeholders, attribute
 *     values, CDATA and entities) comes from the original. The backfill's own leading/trailing
 *     gap preservation applies to a replaced *region*; here the fragment is an interior region of
 *     a whole-document reassembly, so the boundary whitespace is adopted from the formatted
 *     fragment instead of the source.
 *  5. **Reassembly.** Prolog, root open/close tags and trailing tail are concatenated back
 *     byte-for-byte around the backfilled body; adopted whitespace follows the source body's
 *     dominant line ending (LF or CRLF).
 *
 * Cancellation and progress (issue #30): a [FormatProgress] checkpoint runs before the detached XML
 * reformat and again before the token-anchored backfill. The detached document is throwaway: even
 * if cancellation lands while the platform formatter runs on it, the real Document is untouched
 * because no write happens in the plan phase (ADR-0008 §"Invariant enforced by shape").
 *
 * Failure reporting (issue #29, ADR-0014): malformed documents, host failures and backfill
 * mismatches are recorded on the [FailureSink] with a mapped [FailureCategory]; the sink observes
 * a degradation that already kept the original bytes and never changes the layer's return.
 *
 * SQL Island boundary (ADR-0009 §"SQL Island preservation"): the XML Layer does not parse SQL and
 * does not call the SQL formatter. A statement element's SQL text reaches the output as original
 * token text; the XML formatter must not rewrite token text, and the backfill refuses to apply a
 * formatted fragment that did. SQL token casing, comma placement and SQL indentation belong to
 * the SQL Layer (issue #14) and are out of scope here.
 *
 * This class holds no Project, PSI, `CodeStyleSettings` or service lookup; inputs and outputs are
 * plain strings.
 */
internal class XmlLayerFormatter(
    private val host: XmlFragmentHost?,
    private val failureSink: FailureSink = FailureSink.NONE,
    private val progress: FormatProgress = FormatProgress.NONE,
) {

    fun format(text: String): String {
        if (!MapperXmlDetector.isMapperXml(text)) return text

        val doc = MapperDocument.parse(text) ?: run {
            failureSink.onFailure(
                FailureCategory.MALFORMED_DOCUMENT,
                "mapper document exposed no anchorable <mapper> ... </mapper> region.",
            )
            return text
        }

        progress.setPhase(PHASE_XML_LAYOUT)
        progress.checkCancelled()

        var hostThrew = false
        val formattedFragment = FormatPerfTracer.measure("XML_HOST") {
            try {
                host?.formatFragment(doc.body)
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

        val originalTrimmed = doc.body.trim()
        val formattedTrimmed = formattedFragment.trim()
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

    private fun dominantEol(text: String): String = if (text.contains("\r\n")) "\r\n" else "\n"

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
    }
}
