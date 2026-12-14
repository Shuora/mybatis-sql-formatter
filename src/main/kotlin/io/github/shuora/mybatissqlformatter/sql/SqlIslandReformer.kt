package io.github.shuora.mybatissqlformatter.sql

import io.github.shuora.mybatissqlformatter.backfill.BackfillPolicy
import io.github.shuora.mybatissqlformatter.backfill.BackfillResult
import io.github.shuora.mybatissqlformatter.backfill.TokenAnchoredBackfill
import io.github.shuora.mybatissqlformatter.failure.FailureCategory
import io.github.shuora.mybatissqlformatter.failure.FailureDescriptions
import io.github.shuora.mybatissqlformatter.failure.FailureSink
import io.github.shuora.mybatissqlformatter.progress.FormatPerfTracer
import io.github.shuora.mybatissqlformatter.style.SqlCodeStyle

/**
 * Shared one-island reform pipeline extracted from [PureSqlStatementFormatter] so every SQL
 * segment — Pure statement body or nested structural text node — goes through the exact same
 * engine call, placeholder guard, token-anchored backfill policy and failure semantics.
 *
 * [reformBatch] is the issue #30 chunk entry point: segments may be grouped by the SQL Layer
 * before their platform engine calls run together in one write command. Position and the
 * per-segment failure contract stay intact: each segment is still masked, backfilled and restored
 * independently, and a failed segment returns `null` while its siblings keep their own outcomes.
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
        guard: (maskedText: String) -> EntityGuard.GuardedIsland = EntityGuard::decode,
    ): String? {
        val engineRaw = normalizeIslandForEngine(raw)
        if (engineRaw.isBlank()) return ""
        val masked = FormatPerfTracer.measure("SQL_MASK") { PlaceholderGuard.mask(engineRaw) }
        val guarded = prepareGuarded(masked, sink, guard) ?: return null
        val outcome = try {
            engine.formatIsland(guarded.engineText)
        } catch (t: Throwable) {
            sink.onFailure(FailureCategory.SQL_PARSE_FAILED, FailureDescriptions.describe(t))
            return null
        }
        return reformOutcome(outcome, raw, masked, guarded, style, sink, restore)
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
        guard: (maskedText: String) -> EntityGuard.GuardedIsland = EntityGuard::decode,
    ): List<String?> {
        if (engine !is BatchedSqlIslandEngine) {
            return raws.map { reform(engine, it, style, sink, restore, guard) }
        }

        val masked = FormatPerfTracer.measure("SQL_MASK") {
            raws.map { raw ->
                val engineRaw = normalizeIslandForEngine(raw)
                if (engineRaw.isBlank()) null else PlaceholderGuard.mask(engineRaw)
            }
        }
        val guarded = masked.map { entry -> entry?.let { prepareGuarded(it, sink, guard) } }
        val outcomes = try {
            engine.formatBatch(guarded.map { it?.engineText ?: "" })
        } catch (t: Throwable) {
            sink.onFailure(FailureCategory.SQL_PARSE_FAILED, FailureDescriptions.describe(t))
            return raws.map { null }
        }
        check(outcomes.size == raws.size) {
            "batch engine returned ${outcomes.size} outcomes for ${raws.size} islands"
        }
        return raws.indices.map { index ->
            val raw = raws[index]
            if (raw.isBlank()) return@map ""
            val islandGuarded = guarded[index] ?: return@map null
            reformOutcome(outcomes[index], raw, masked[index]!!, islandGuarded, style, sink, restore)
        }
    }

    private fun prepareGuarded(
        masked: PlaceholderGuard.MaskedIsland,
        sink: FailureSink,
        guard: (maskedText: String) -> EntityGuard.GuardedIsland,
    ): EntityGuard.GuardedIsland? = try {
        FormatPerfTracer.measure("SQL_ENTITY_GUARD") { guard(masked.masked) }
    } catch (t: Throwable) {
        sink.onFailure(FailureCategory.ENTITY_GUARD_FAILED, FailureDescriptions.describe(t))
        null
    }

    private fun reformOutcome(
        outcome: SqlIslandOutcome,
        raw: String,
        masked: PlaceholderGuard.MaskedIsland,
        guarded: EntityGuard.GuardedIsland,
        style: SqlCodeStyle,
        sink: FailureSink,
        restore: (maskedText: String, placeholders: List<String>) -> String?,
    ): String? {
        if (outcome is SqlIslandOutcome.Unavailable) {
            sink.onFailure(categoryFor(outcome.reason), outcome.detail)
            return null
        }
        // A second-level escape is opaque SQL grammar: keep the source spelling and layout instead
        // of anchoring the formatter's malformed token split (which is not second-pass stable).
        if (guarded.preserveVerbatim) return raw
        val formatted = (outcome as SqlIslandOutcome.Available).formattedText
        if (formatted == guarded.engineText) return raw

        return FormatPerfTracer.measure("SQL_BACKFILL") {
            val backfill = TokenAnchoredBackfill.backfill(
                guarded.engineText,
                guarded.parsed,
                formatted,
                BackfillPolicy.SQL_WORD_CASE,
                guarded.spellings,
            )
            val backfilledMasked = when (backfill) {
                is BackfillResult.Success -> backfill.text
                is BackfillResult.Failure -> {
                    sink.onFailure(FailureCategory.BACKFILL_MISMATCH, backfill.message)
                    return@measure null
                }
            }

            val restored = restore(backfilledMasked, masked.placeholders)
            if (restored == null) {
                sink.onFailure(
                    FailureCategory.BACKFILL_MISMATCH,
                    "placeholder sentinel inventory did not round-trip after backfill; the island was kept unchanged.",
                )
            }
            restored
        }
    }

    /**
     * Removes the island's own XML-derived common leading indentation and edge blank whitespace
     * before it reaches the SQL engine. The engine must see SQL text that is independent of the
     * mapper's Base Column; the SQL Layer re-applies the Base Column after the island is reformed.
     */
    internal fun normalizeIslandForEngine(raw: String): String {
        val lines = raw.replace("\r\n", "\n").split("\n")
        val nonBlank = lines.filter { it.isNotBlank() }
        if (nonBlank.isEmpty()) return ""
        val common = nonBlank.minOf { leadingIndent(it) }
        return lines.joinToString("\n") { line ->
            if (line.isBlank()) "" else line.drop(common.coerceAtMost(leadingIndent(line)))
        }.trim()
    }

    private fun leadingIndent(line: String): Int =
        line.takeWhile { it == ' ' || it == '\t' }.length

    /**
     * Collapses the plain `SqlIslandOutcome.Unavailable.reason` string onto the closed failure
     * category set. Environment-level preconditions are [FailureCategory.SQL_UNAVAILABLE];
     * PSI creation, reformat and detached-command faults are [FailureCategory.SQL_PARSE_FAILED].
     * An unrecognized forward-compat reason defaults to the format-fault category; the reason
     * itself still reaches the notice through the Unavailable detail.
     */
    internal fun categoryFor(reason: String): FailureCategory = when (reason) {
        "SQL_LANGUAGE_MISSING", "PROJECT_REQUIRED" -> FailureCategory.SQL_UNAVAILABLE
        "PSI_CREATION_FAILED", "FORMAT_FAILED", "COMMAND_FAILED" -> FailureCategory.SQL_PARSE_FAILED
        else -> FailureCategory.SQL_PARSE_FAILED
    }
}
