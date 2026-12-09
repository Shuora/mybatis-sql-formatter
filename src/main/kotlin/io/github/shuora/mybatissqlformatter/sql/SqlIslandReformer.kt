package io.github.shuora.mybatissqlformatter.sql

import io.github.shuora.mybatissqlformatter.backfill.BackfillPolicy
import io.github.shuora.mybatissqlformatter.backfill.BackfillResult
import io.github.shuora.mybatissqlformatter.backfill.TokenAnchoredBackfill
import io.github.shuora.mybatissqlformatter.failure.FailureCategory
import io.github.shuora.mybatissqlformatter.failure.FailureDescriptions
import io.github.shuora.mybatissqlformatter.failure.FailureSink
import io.github.shuora.mybatissqlformatter.style.SqlCodeStyle

/**
 * Shared one-island reform pipeline extracted from [PureSqlStatementFormatter] so the dynamic
 * statement formatter (issue #17, ADR-0016) sends every SQL island through the exact same engine
 * call, placeholder guard, token-anchored backfill policy and failure semantics as the #14 Pure
 * SQL baseline.
 *
 * Failure contract mirrors ADR-0006 and ADR-0015: an unavailable engine outcome, an engine
 * throwable, a token-anchor backfill failure or a placeholder round-trip failure all return `null`.
 * The caller then keeps the whole surrounding statement body untouched; there is no path that
 * applies a slice of a reformatted island. A recorded [FailureSink] failure accompanies — but
 * never changes — that untouched return. An island the engine leaves byte-identical returns its
 * original text rather than `null`.
 */
internal object SqlIslandReformer {

    fun reform(
        engine: SqlIslandEngine,
        raw: String,
        style: SqlCodeStyle,
        sink: FailureSink,
    ): String? {
        if (raw.isBlank()) return ""

        val masked = PlaceholderGuard.mask(raw)

        val outcome = try {
            engine.formatIsland(masked.masked)
        } catch (t: Throwable) {
            sink.onFailure(FailureCategory.SQL_PARSE_FAILED, FailureDescriptions.describe(t))
            return null
        }
        if (outcome is SqlIslandOutcome.Unavailable) {
            sink.onFailure(sqlCategory(outcome.reason), outcome.detail)
            return null
        }
        val formatted = (outcome as SqlIslandOutcome.Available).formattedText
        if (formatted == masked.masked) return raw

        val backfill = TokenAnchoredBackfill.backfill(masked.masked, formatted, BackfillPolicy.SQL_WORD_CASE)
        val backfilledMasked = when (backfill) {
            is BackfillResult.Success -> backfill.text
            is BackfillResult.Failure -> {
                sink.onFailure(FailureCategory.BACKFILL_MISMATCH, backfill.message)
                return null
            }
        }

        return PlaceholderGuard.restore(backfilledMasked, masked.placeholders)
    }

    /**
     * Collapses the plain `SqlIslandOutcome.Unavailable.reason` string onto the closed failure
     * category set. Environment-level preconditions are [FailureCategory.SQL_UNAVAILABLE];
     * PSI creation, reformat and detached-command faults are [FailureCategory.SQL_PARSE_FAILED].
     * An unrecognized forward-compat reason defaults to the format-fault category; the reason
     * itself still reaches the notice through the Unavailable detail.
     */
    private fun sqlCategory(reason: String): FailureCategory = when (reason) {
        "SQL_LANGUAGE_MISSING", "PROJECT_REQUIRED" -> FailureCategory.SQL_UNAVAILABLE
        "PSI_CREATION_FAILED", "FORMAT_FAILED", "COMMAND_FAILED" -> FailureCategory.SQL_PARSE_FAILED
        else -> FailureCategory.SQL_PARSE_FAILED
    }
}
