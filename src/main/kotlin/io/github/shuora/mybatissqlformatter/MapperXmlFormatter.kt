package io.github.shuora.mybatissqlformatter

import io.github.shuora.mybatissqlformatter.failure.FailureSink
import io.github.shuora.mybatissqlformatter.progress.FormatPerfTracer
import io.github.shuora.mybatissqlformatter.progress.FormatProgress
import io.github.shuora.mybatissqlformatter.selection.FormattingScope
import io.github.shuora.mybatissqlformatter.sql.PureSqlStatementFormatter
import io.github.shuora.mybatissqlformatter.style.SqlCodeStyle
import io.github.shuora.mybatissqlformatter.style.XmlCodeStyle
import io.github.shuora.mybatissqlformatter.xml.XmlFragmentHost
import io.github.shuora.mybatissqlformatter.xml.XmlLayerFormatter

/**
 * Core formatting seam (spec #1, Seam 1): a pure function from input text and style snapshots to
 * output text.
 *
 * Contract for every later ticket:
 *  * no Project, PSI, `CodeStyleSettings`, platform formatter or service lookup inside this class;
 *  * inputs and outputs are plain strings; style inputs are immutable snapshots;
 *  * implementations must be idempotent on already-formatted text (verified by the idempotence ticket).
 *
 * Non-Mapper guarantee (issue #9): when [MapperXmlDetector] does not recognize the input as a
 * MyBatis Mapper XML, [format] returns the input text unchanged — same characters, whitespace and
 * line endings, no exception, no normalization. The plugin stays a zero-side-effect pass-through
 * for ordinary XML, configuration XML and non-XML files (spec #1 stories 24-25).
 *
 * Layer composition (ADR-0023 §2, superseding ADR-0010 §5): after the detector gate the XML Layer
 * runs first and owns the final tag, attribute and blank-line layout through the injected
 * [xmlHost]; the SQL Layer then runs on that XML-layer result and replaces only the opaque SQL
 * text segment of eligible Pure statements, equal-shifting it to the Base Column. Each
 * collaborator being `null` keeps that layer out; both `null` reproduces the original pass-through
 * seam, which is what the default constructor and the pure-JUnit golden host use.
 *
 * Formatting Scope (issue #50, spec #49 §1): the [FormattingScope] is resolved before any formatter
 * runs and is a first-class input to this seam. Under [FormattingScope.Regions] the XML Layer
 * formats only the selected Minimal Complete Element subtrees and the SQL Layer reforms only their
 * islands; bytes outside the selection are never rewritten. The one-, four- and five-arg overloads
 * delegate to [FormattingScope.WholeFile], so historical whole-file test semantics are unchanged.
 *
 * The four-arg overload is the collaborator injection seam. The stored constructor [failureSink]
 * observes layer degradations without changing the return (issue #29, ADR-0014); the stored
 * constructor [progress] is the per-run default used by the three- and four-arg overloads, so
 * injected test fakes overriding those overloads keep intercepting the entry without knowing about
 * the progress parameter. The five-arg overload supplies a plan-phase [FormatProgress] for issue
 * #30 (phase names, island-level fraction and cooperative cancel checkpoints).
 *
 * The class and [format] are `open` only as a test seam (ADR-0004 §1, ADR-0007): the headless
 * integration tests inject a recording fake subclass to observe that the ReformatCode entry
 * reached the formatter. Production depends on this concrete class; no other subclassing point is
 * intended.
 *
 * @param sqlStatementFormatter boundary-supplied SQL Layer (issue #14); `null` skips the SQL step.
 * @param xmlHost boundary-supplied XML fragment formatter (issue #13); `null` skips the XML step.
 *   The production entry supplies a [PlatformXmlFragmentHost] bound to the current Project; pure
 *   JUnit tests inject a scripted fake.
 * @param failureSink boundary-supplied degradation observer (issue #29); defaults to a no-op sink.
 * @param progress per-run plan-phase progress; defaults to [FormatProgress.NONE] for seams without
 *   a background task indicator (pure-JUnit fakes, golden hosts).
 * @param maskSqlText issue #53 WholeFile SQL-island text mask (spec #49 §7); `true` by default so the
 *   production entry masks eligible SQL island interiors before the XML host parses the body and
 *   restores them before the backfill. The flag is a seam for legacy-contract tests that assert the
 *   XML host receives the raw source fragment or compare XML-layer output byte-for-byte against a
 *   pre-mask checked-in golden; it never affects the Regions subtree path.
 */
open class MapperXmlFormatter(
    private val sqlStatementFormatter: PureSqlStatementFormatter? = null,
    private val xmlHost: XmlFragmentHost? = null,
    private val failureSink: FailureSink = FailureSink.NONE,
    private val progress: FormatProgress = FormatProgress.NONE,
    private val maskSqlText: Boolean = true,
    /**
     * Issue #57: repeat a pass while the text still moves, so the output this class returns is a
     * fixed point of its own chain. The platform SQL formatter's layout is not always one: a select
     * list whose `as` column is clamped at the right margin moves that column again once the text it
     * produced is formatted a second time (measured on a real 1038-line mapper, six columns, stable
     * on the third pass). A second `Reformat Code` would then edit the document again.
     *
     * Only the production entry turns this on. Test seams and recording fakes stay single-pass on
     * purpose: they observe "one island, one engine call", and a converging chain would double every
     * count. Convergence is a property of the delivered entry, not of the unit seam.
     */
    private val convergeToFixedPoint: Boolean = false,
) {
    open fun format(text: String, xmlStyle: XmlCodeStyle, sqlStyle: SqlCodeStyle): String =
        format(text, xmlStyle, sqlStyle, sqlStatementFormatter)

    /**
     * Four-arg overload kept open as the collaborator injection seam. The [sqlStatementFormatter]
     * is the boundary-supplied SQL Layer; passing `null` skips the SQL step.
     */
    open fun format(
        text: String,
        xmlStyle: XmlCodeStyle,
        sqlStyle: SqlCodeStyle,
        sqlStatementFormatter: PureSqlStatementFormatter?,
    ): String = format(text, xmlStyle, sqlStyle, sqlStatementFormatter, progress)

    /**
     * Five-arg overload: the [progress] receives SQL-island and XML-layout phase updates and the
     * cancellation checkpoints between chunks and layers (issue #30). Delegates to the WholeFile
     * scope; the scope-aware six-arg overload is the issue #50 seam.
     */
    open fun format(
        text: String,
        xmlStyle: XmlCodeStyle,
        sqlStyle: SqlCodeStyle,
        sqlStatementFormatter: PureSqlStatementFormatter?,
        progress: FormatProgress,
    ): String = format(text, xmlStyle, sqlStyle, sqlStatementFormatter, progress, FormattingScope.WholeFile)

    /**
     * Six-arg scope overload (issue #50, spec #49 §1): [scope] is resolved before this call and
     * shared by the XML Layer, the SQL Layer and the replacement plan. The legacy overloads all
     * pass [FormattingScope.WholeFile]. Internal because the scope value types stay IDE-free
     * seam types alongside the rest of the selection package.
     */
    internal open fun format(
        text: String,
        xmlStyle: XmlCodeStyle,
        sqlStyle: SqlCodeStyle,
        sqlStatementFormatter: PureSqlStatementFormatter?,
        progress: FormatProgress,
        scope: FormattingScope,
    ): String {
        if (!FormatPerfTracer.measure("DETECT") { MapperXmlDetector.isMapperXml(text) }) return text
        return converge(
            { input -> formatOnce(input, xmlStyle, sqlStyle, sqlStatementFormatter, progress, scope) },
            text,
            // See [convergeToFixedPoint]: the platform formatter's own layout is not always a fixed
            // point, so the production entry keeps formatting while the text still moves. A clean
            // file costs exactly one pass; only text that still moves pays for another.
            enabled = convergeToFixedPoint && sqlStatementFormatter != null && xmlHost != null,
        )
    }

    private fun formatOnce(
        text: String,
        xmlStyle: XmlCodeStyle,
        sqlStyle: SqlCodeStyle,
        sqlStatementFormatter: PureSqlStatementFormatter?,
        progress: FormatProgress,
        scope: FormattingScope,
    ): String {
        // XML step first (ADR-0023 §2, superseding ADR-0010 §5): the XML Layer produces the final
        // tag, attribute and blank-line layout, keeping SQL token text opaque. The SQL step then
        // runs on that XML-layer result and replaces only the SQL text segment of eligible Pure
        // statements; it never touches a tag node. The XML indent settings travel in [xmlStyle]
        // so the SQL segment can derive its Base Column from the XML nesting. Both layers receive
        // the same [scope]; an out-of-scope statement keeps its XML Layer body and its original island.
        val afterXml = XmlLayerFormatter(
            xmlHost,
            failureSink,
            progress,
            maskSqlText,
            mapperAlreadyDetected = true,
        ).format(text, scope)
        return if (sqlStatementFormatter == null) {
            afterXml
        } else {
            sqlStatementFormatter.formatAfterXml(afterXml, text, sqlStyle, xmlStyle, progress, scope)
        }
    }

    private fun converge(formatPass: (String) -> String, text: String, enabled: Boolean): String {
        val first = formatPass(text)
        if (!enabled || first == text) return first
        var current = first
        repeat(MAX_CONVERGENCE_PASSES - 1) {
            val next = formatPass(current)
            if (next == current) return current
            current = next
        }
        return current
    }

    private companion object {
        /** Upper bound on the convergence passes; three is the observed bound on real mappers. */
        const val MAX_CONVERGENCE_PASSES = 3
    }
}
