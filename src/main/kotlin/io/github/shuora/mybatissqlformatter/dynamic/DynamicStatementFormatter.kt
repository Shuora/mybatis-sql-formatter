package io.github.shuora.mybatissqlformatter.dynamic

import io.github.shuora.mybatissqlformatter.style.SqlCodeStyle

/**
 * Reassembly side of the dynamic statement pipeline (issue #17, ADR-0016; issue #21 opaque
 * `<include>`, issue #23 opaque CDATA): takes the parts carved by [DynamicStatementSplitter],
 * reformats each non-empty SQL island through the injected [reformIsland] closure (the shared engine
 * + token-anchored backfill pipeline from the SQL Layer), and lays boundary tags, opaque reference
 * elements and CDATA sections out on their own lines at XML nesting depth.
 *
 * Failure contract (ADR-0006, "failure default is leave the original untouched"): the body is
 * reassembled only when every non-empty island reforms and backfills successfully. Any rejected
 * split, unavailable engine outcome, engine throwable or backfill anchor failure returns the
 * original whole body. No half-reformatted statement is ever produced, and no island slice is
 * applied without its siblings.
 *
 * Boundary tag and opaque-element layout follows XML nesting, not SQL rules: source — tag name,
 * every attribute name and value, for `<include>` its `<property>` children, and a CDATA section's
 * whole source slice — is copied verbatim from the source. The SQL engine never sees a tag: island
 * text is carved before the engine call, so an attribute value such as `separator=","` or an
 * include `refid` can never be parsed as SQL.
 *
 * @param reformIsland shared island pipeline: raw island text + style → backfilled island text, or
 *   `null` when the island must fail safe. Supplied by the SQL Layer over its injected engine.
 */
class DynamicStatementFormatter(
    private val reformIsland: (raw: String, style: SqlCodeStyle) -> String?,
) {

    /**
     * Reform one statement body that contains at least one supported boundary tag or opaque
     * reference element. Returns the original [body] unchanged on any rejected or failed path.
     *
     * @param body statement body as extracted from its statement element, including its original
     *   leading / trailing whitespace.
     * @param style SQL style snapshot, passed through to the island pipeline.
     * @param indentSize XML indent size in spaces, read from the XML style snapshot at the boundary;
     *   boundary tag indentation follows this XML rule, never the SQL style.
     */
    fun formatBody(body: String, style: SqlCodeStyle, indentSize: Int): String {
        val parts = when (val result = DynamicStatementSplitter.split(body)) {
            is SplitResult.Parts -> result.parts
            is SplitResult.Rejected -> return body
        }

        val eol = if (body.contains("\r\n")) "\r\n" else "\n"
        val indentUnit = " ".repeat(indentSize.coerceAtLeast(0))
        val outcomes = mutableListOf<Outcome>()

        for (part in parts) {
            when (part) {
                is BoundaryTagPart -> outcomes += Outcome.Tag(part)

                is OpaquePart -> outcomes += when (part.kind) {
                    OpaqueKind.CDATA, OpaqueKind.OPAQUE_TAG -> Outcome.Opaque(part)
                    OpaqueKind.XML_COMMENT -> return body
                }

                is SqlIslandPart -> {
                    val raw = part.source.trim()
                    if (raw.isEmpty()) continue
                    // Any island failure aborts the whole statement: keep the original body.
                    val reformed = reformIsland(raw, style) ?: return body
                    val interior = reformed.trim()
                    if (interior.isEmpty()) continue
                    outcomes += Outcome.Island(interior, part.depth)
                }
            }
        }

        // No SQL island was owned by the SQL Layer: keep the original body rather than recomputing
        // the tag / opaque layout. This covers an opaque-only statement and a tag-only gap body, and
        // keeps the SQL-unavailable degradation byte-identical to the XML-only composition.
        if (outcomes.none { it is Outcome.Island }) return body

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
                }
            }
            append(trailingGap)
        }
    }

    private sealed interface Outcome {
        data class Tag(val part: BoundaryTagPart) : Outcome
        data class Island(val text: String, val depth: Int) : Outcome
        data class Opaque(val part: OpaquePart) : Outcome
    }
}
