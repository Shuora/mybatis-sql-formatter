package io.github.shuora.mybatissqlformatter.sql

import io.github.shuora.mybatissqlformatter.backfill.BackfillPolicy
import io.github.shuora.mybatissqlformatter.backfill.BackfillResult
import io.github.shuora.mybatissqlformatter.backfill.TokenAnchoredBackfill
import io.github.shuora.mybatissqlformatter.style.SqlCodeStyle

/**
 * Shared one-island reform pipeline extracted from [PureSqlStatementFormatter] so the dynamic
 * statement formatter (issue #17, ADR-0014) sends every SQL island through the exact same engine
 * call, token-anchored backfill policy and failure semantics as the #14 Pure SQL baseline.
 *
 * Failure contract mirrors ADR-0006: an unavailable engine outcome, an engine throwable or a
 * token-anchor backfill failure all return `null`. The caller then keeps the whole surrounding
 * statement body untouched; there is no path that applies a slice of a reformatted island.
 * An island the engine leaves byte-identical returns its original text rather than `null`.
 */
internal object SqlIslandReformer {

    fun reform(engine: SqlIslandEngine, raw: String, style: SqlCodeStyle): String? {
        if (raw.isBlank()) return ""

        val outcome = try {
            engine.formatIsland(raw)
        } catch (_: Throwable) {
            return null
        }
        val formatted = (outcome as? SqlIslandOutcome.Available)?.formattedText ?: return null
        if (formatted == raw) return raw

        return when (val backfill = TokenAnchoredBackfill.backfill(raw, formatted, BackfillPolicy.SQL_WORD_CASE)) {
            is BackfillResult.Success -> backfill.text
            is BackfillResult.Failure -> null
        }
    }
}
