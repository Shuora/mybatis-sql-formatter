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
 * [reformBatch] is the issue #30 chunk entry point: pure-island statements may be grouped by the
 * SQL Layer before their platform engine calls run together in one write command. Position and the
 * per-island failure contract stay intact: each island is still masked, backfilled and restored
 * independently, and a failed island returns `null` while its siblings keep their own outcomes.
 * Dynamic bodies do not use this batch path because [io.github.shuora.mybatissqlformatter.dynamic.DynamicStatementFormatter]
 * carves one body into several islands.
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
        restore: (maskedText: String, placeholders: List<String>) -> String? = PlaceholderGuard::restore,
    ): String? {
        if (raw.isBlank()) return ""
        val masked = PlaceholderGuard.mask(raw)
        val outcome = try {
            engine.formatIsland(masked.masked)
        } catch (t: Throwable) {
            sink.onFailure(FailureCategory.SQL_PARSE_FAILED, FailureDescriptions.describe(t))
            return null
        }
        return reformOutcome(outcome, raw, masked, style, sink, restore)
    }

    /**
     * Reform [raws] positionally. A [BatchedSqlIslandEngine] receives the masked chunk together;
     * every non-batching engine is still called through the single-island [reform] pipeline. A batch
     * engine throwable fails all chunk islands as one platform command fault, matching the
     * never-partial-write contract of a chunked write command.
     */
    fun reformBatch(
        engine: SqlIslandEngine,
        raws: List<String>,
        style: SqlCodeStyle,
        sink: FailureSink,
        restore: (maskedText: String, placeholders: List<String>) -> String? = PlaceholderGuard::restore,
    ): List<String?> {
        if (engine !is BatchedSqlIslandEngine) return raws.map { reform(engine, it, style, sink, restore) }

        val masked = raws.map { raw ->
            if (raw.isBlank()) null else PlaceholderGuard.mask(raw)
        }
        val outcomes = try {
            engine.formatBatch(masked.map { it?.masked ?: "" })
        } catch (t: Throwable) {
            sink.onFailure(FailureCategory.SQL_PARSE_FAILED, FailureDescriptions.describe(t))
            return raws.map { null }
        }
        check(outcomes.size == raws.size) {
            "batch engine returned ${outcomes.size} outcomes for ${raws.size} islands"
        }
        return raws.zip(masked.zip(outcomes)) { raw, (mask, outcome) ->
            if (raw.isBlank()) return@zip ""
            reformOutcome(outcome, raw, mask!!, style, sink, restore)
        }
    }

    private fun reformOutcome(
        outcome: SqlIslandOutcome,
        raw: String,
        masked: PlaceholderGuard.MaskedIsland,
        style: SqlCodeStyle,
        sink: FailureSink,
        restore: (maskedText: String, placeholders: List<String>) -> String?,
    ): String? {
        if (outcome is SqlIslandOutcome.Unavailable) {
            sink.onFailure(categoryFor(outcome.reason), outcome.detail)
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

        val restored = restore(backfilledMasked, masked.placeholders)
        if (restored == null) {
            // The placeholder sentinel inventory did not round-trip after the anchor succeeded:
            // a protected-span (placeholder) mismatch one layer later. The island stays original;
            // reuse BACKFILL_MISMATCH because the user-visible situation is the same — the
            // formatted fragment could not be anchored back onto the original (ADR-0021).
            sink.onFailure(
                FailureCategory.BACKFILL_MISMATCH,
                "placeholder sentinel inventory did not round-trip after backfill; the island was kept unchanged.",
            )
        }
        return restored
    }

    /**
     * Collapses the plain `SqlIslandOutcome.Unavailable.reason` string onto the closed failure
     * category set. Environment-level preconditions are [FailureCategory.SQL_UNAVAILABLE];
     * PSI creation, reformat and detached-command faults are [FailureCategory.SQL_PARSE_FAILED].
     * An unrecognized forward-compat reason defaults to the format-fault category; the reason
     * itself still reaches the notice through the Unavailable detail. Shared with
     * [SqlFragmentReformer] so the reason-to-category mapping stays in one place (issue #25).
     */
    internal fun categoryFor(reason: String): FailureCategory = when (reason) {
        "SQL_LANGUAGE_MISSING", "PROJECT_REQUIRED" -> FailureCategory.SQL_UNAVAILABLE
        "PSI_CREATION_FAILED", "FORMAT_FAILED", "COMMAND_FAILED" -> FailureCategory.SQL_PARSE_FAILED
        else -> FailureCategory.SQL_PARSE_FAILED
    }
}
