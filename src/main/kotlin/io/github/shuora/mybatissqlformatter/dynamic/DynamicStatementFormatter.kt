package io.github.shuora.mybatissqlformatter.dynamic

import io.github.shuora.mybatissqlformatter.style.SqlCodeStyle

/**
 * Reassembly side of the dynamic statement pipeline (issue #17, ADR-0016; issue #21 opaque
 * `<include>`, issue #23 opaque CDATA, issue #24 `<selectKey>`): takes the parts carved by
 * [DynamicStatementSplitter], reformats each non-empty SQL island through the injected [reformIsland]
 * closure (the shared engine + token-anchored backfill pipeline from the SQL Layer), and lays
 * boundary tags, opaque reference elements, CDATA sections and SQL-bearing elements out on their
 * own lines at XML nesting depth.
 *
 * SQL-bearing elements (`NestedStatementPart`, e.g. `<selectKey>`) format their interior through the
 * injected [formatNestedBody] closure, which runs the same strict statement-body split + island
 * reform pipeline as the parent statement. The nested statement therefore owns its own islands,
 * placeholder masks and backfill; a nested island never shares an engine call with a parent
 * statement island.
 *
 * Failure contract (ADR-0006, "failure default is leave the original untouched"): the body is
 * reassembled only when every non-empty island reforms and backfills successfully, every opaque
 * reference is preserved and every nested statement formats successfully. Any rejected split,
 * unavailable engine outcome, engine throwable, backfill anchor failure or nested-statement failure
 * returns the original whole body. No half-reformatted statement is ever produced, and no island
 * slice is applied without its siblings.
 *
 * Boundary tag and opaque-element layout follows XML nesting, not SQL rules: source — tag name,
 * every attribute name and value, for `<include>` its `<property>` children, for `<selectKey>`
 * its `order`/`keyProperty`/`resultType`, and a CDATA section's whole source slice — is copied
 * verbatim from the source. The SQL engine never sees a tag: island text is carved before the
 * engine call, so an attribute value such as `separator=","` or an include `refid` can never be
 * parsed as SQL.
 *
 * @param reformIsland shared island pipeline: raw island text + style → backfilled island text, or
 *   `null` when the island must fail safe. Supplied by the SQL Layer over its injected engine.
 * @param formatNestedBody strict nested-statement pipeline: raw nested statement body + style +
 *   indent size → reassembled nested body, or `null` when the nested statement must fail safe.
 *   Supplied by the SQL Layer over its own statement-body formatter.
 */
class DynamicStatementFormatter(
    private val reformIsland: (raw: String, style: SqlCodeStyle) -> String?,
    private val formatNestedBody: (body: String, style: SqlCodeStyle, indentSize: Int) -> String?,
) {

    /**
     * Reform one statement body that contains at least one supported boundary tag, opaque reference
     * or SQL-bearing element. Returns the original [body] unchanged on any rejected or failed path.
     *
     * @param body statement body as extracted from its statement element, including its original
     *   leading / trailing whitespace.
     * @param style SQL style snapshot, passed through to the island pipeline.
     * @param indentSize XML indent size in spaces, read from the XML style snapshot at the boundary;
     *   boundary tag indentation follows this XML rule, never the SQL style.
     */
    fun formatBody(body: String, style: SqlCodeStyle, indentSize: Int): String =
        formatBodyOrNull(body, style, indentSize) ?: body

    /**
     * Strict variant of [formatBody]: returns `null` instead of the original body on any rejected
     * or failed path, so a nested SQL-bearing statement can abort its parent statement as part of
     * the same failure-safe contract.
     */
    fun formatBodyOrNull(body: String, style: SqlCodeStyle, indentSize: Int): String? {
        val parts = when (val result = DynamicStatementSplitter.split(body)) {
            is SplitResult.Parts -> result.parts
            is SplitResult.Rejected -> return null
        }

        val eol = if (body.contains("\r\n")) "\r\n" else "\n"
        val indentUnit = " ".repeat(indentSize.coerceAtLeast(0))
        val outcomes = mutableListOf<Outcome>()

        for (part in parts) {
            when (part) {
                is BoundaryTagPart -> outcomes += Outcome.Tag(part)

                is OpaquePart -> outcomes += when (part.kind) {
                    OpaqueKind.CDATA, OpaqueKind.OPAQUE_TAG -> Outcome.Opaque(part)
                    OpaqueKind.XML_COMMENT -> return null
                }

                is SqlIslandPart -> {
                    val raw = part.source.trim()
                    if (raw.isEmpty()) continue
                    // Any island failure aborts the whole statement: keep the original body.
                    val reformed = reformIsland(raw, style) ?: return null
                    val interior = reformed.trim()
                    if (interior.isEmpty()) continue
                    outcomes += Outcome.Island(interior, part.depth)
                }

                is NestedStatementPart -> {
                    // The nested statement runs its own strict pipeline; any rejection or island
                    // failure aborts the parent statement too — no mixed parent / nested output.
                    val nested = formatNestedBody(part.interior, style, indentSize) ?: return null
                    val interior = nested.trim()
                    outcomes += Outcome.BearingOpen(part)
                    if (interior.isNotEmpty()) outcomes += Outcome.BearingBody(interior, part.depth + 1)
                    if (part.closeSource.isNotEmpty()) outcomes += Outcome.BearingClose(part)
                }
            }
        }

        // No SQL island is owned at any level (a top-level island or a nested statement body): keep
        // the original body rather than recomputing the tag / opaque / bearing layout. This covers an
        // opaque-only statement, a tag-only gap body and a bearing-only gap body, and keeps the
        // SQL-unavailable degradation byte-identical to the XML-only composition; [formatBody] wraps
        // the `null` back to the original body at the top level.
        if (outcomes.none { it is Outcome.Island || it is Outcome.BearingBody }) return null

        val leadingEol = when {
            body.startsWith("\r\n") -> "\r\n"
            body.startsWith('\n') -> "\n"
            body.indexOf('\n') >= 0 && body.substringBefore('\n').isBlank() -> eol
            else -> ""
        }
        val trailingGap = body.takeLastWhile { it.isWhitespace() }

        return buildString {
            append(leadingEol)
            outcomes.forEachIndexed { index, outcome ->
                if (index > 0) append(eol)
                when (outcome) {
                    is Outcome.Tag -> {
                        append(indentUnit.repeat(outcome.part.depth))
                        append(outcome.part.source)
                    }
                    is Outcome.Island -> {
                        append(indentUnit.repeat(outcome.depth))
                        append(outcome.text)
                    }
                    is Outcome.Opaque -> {
                        append(indentUnit.repeat(outcome.part.depth))
                        append(outcome.part.source)
                    }
                    is Outcome.BearingOpen -> {
                        append(indentUnit.repeat(outcome.part.depth))
                        append(outcome.part.openSource)
                    }
                    is Outcome.BearingBody -> {
                        append(indentUnit.repeat(outcome.depth))
                        append(outcome.text)
                    }
                    is Outcome.BearingClose -> {
                        append(indentUnit.repeat(outcome.part.depth))
                        append(outcome.part.closeSource)
                    }
                }
            }
            append(trailingGap)
        }
    }

    private sealed interface Outcome {
        data class Tag(val part: BoundaryTagPart) : Outcome
        data class Island(val text: String, val depth: Int) : Outcome
        data class Opaque(val part: OpaquePart) : Outcome
        data class BearingOpen(val part: NestedStatementPart) : Outcome
        data class BearingBody(val text: String, val depth: Int) : Outcome
        data class BearingClose(val part: NestedStatementPart) : Outcome
    }
}
