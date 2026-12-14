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
        return reformOutcome(outcome, IslandPlan(raw, masked, guarded), sink, restore)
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
            reformOutcome(outcomes[index], IslandPlan(raw, masked[index]!!, islandGuarded), sink, restore)
        }
    }

    /**
     * Reform [statements] with statement context (issue #55). Each entry is one statement's ordered
     * island texts — the SQL Layer splits a statement body at every boundary tag, so an island on its
     * own is often a *fragment* (`from ... left join ( ... ) ...` after an `<include/>`, `and ...`
     * after an `<if>`).
     *
     * The platform SQL formatter formats a statement, not a fragment: handed a fragment it leaves the
     * text byte-identical ([observed](docs/research/issue-55-derived-table-indent.md)), which the
     * island pipeline then reports as an engine no-op and keeps the source layout — flattening every
     * parenthesized derived table and preserving source typos. A statement with more than one island
     * is therefore *assembled* into one statement text for the engine call, with each boundary
     * replaced by an identifier-shaped [boundary] sentinel; the formatted statement is split back at
     * the sentinels and every island still runs its own token-anchored backfill and placeholder
     * round-trip, so per-island failure isolation and the "tokens from the source, whitespace from the
     * formatter" invariant are unchanged.
     *
     * A single-island statement keeps the historical one-island pipeline byte for byte; a statement
     * holding a second-level entity escape ([EntityGuard.GuardedIsland.preserveVerbatim]) cannot be
     * assembled and keeps the historical per-island calls instead.
     *
     * @param checkpoint runs before each engine chunk so the caller keeps its cooperative cancel
     *   granularity while the chunk itself stays one write command.
     */
    fun reformStatements(
        engine: SqlIslandEngine,
        statements: List<List<String>>,
        style: SqlCodeStyle,
        sink: FailureSink,
        checkpoint: () -> Unit = {},
        restore: (maskedText: String, placeholders: List<String>) -> String? = PlaceholderGuard::restore,
        guard: (maskedText: String) -> EntityGuard.GuardedIsland = EntityGuard::decode,
    ): List<List<String?>> {
        val plans = FormatPerfTracer.measure("SQL_MASK") {
            statements.map { raws -> planStatement(raws, guard, sink) }
        }
        val inputs = plans.flatMap { it.engineInputs }
        val outcomes: List<SqlIslandOutcome> = try {
            if (engine is BatchedSqlIslandEngine) {
                inputs.chunked(ENGINE_BATCH_SIZE).flatMap { chunk ->
                    checkpoint()
                    engine.formatBatch(chunk)
                }
            } else {
                inputs.mapIndexed { index, input ->
                    if (index % ENGINE_BATCH_SIZE == 0) checkpoint()
                    engine.formatIsland(input)
                }
            }
        } catch (t: Throwable) {
            sink.onFailure(FailureCategory.SQL_PARSE_FAILED, FailureDescriptions.describe(t))
            return statements.map { raws -> raws.map { null } }
        }
        check(outcomes.size == inputs.size) {
            "engine returned ${outcomes.size} outcomes for ${inputs.size} statement inputs"
        }

        var cursor = 0
        return plans.map { plan ->
            val slice = outcomes.subList(cursor, cursor + plan.engineInputs.size)
            cursor += plan.engineInputs.size
            completeStatement(plan, slice, sink, restore)
        }
    }

    /** One island of a statement: its raw text plus the prepared masked/guarded engine view. */
    private class IslandPlan(
        val raw: String,
        val masked: PlaceholderGuard.MaskedIsland,
        val guarded: EntityGuard.GuardedIsland,
    )

    /** How one statement reaches the engine. */
    private enum class StatementMode {
        /** One island, one engine call: the historical pipeline. */
        SINGLE,

        /** Several islands assembled into one statement text; the result is split back. */
        ASSEMBLED,

        /** Several islands that cannot be assembled: one engine call per island, historical pipeline. */
        INDEPENDENT,

        /** The statement failed before the engine call; every island returns `null`. */
        FAILED,
    }

    private class StatementPlan(
        val islands: List<IslandPlan>,
        val engineInputs: List<String>,
        val mode: StatementMode,
        val islandCount: Int,
    )

    private fun planStatement(
        raws: List<String>,
        guard: (maskedText: String) -> EntityGuard.GuardedIsland,
        sink: FailureSink,
    ): StatementPlan {
        val islands = mutableListOf<IslandPlan>()
        for (raw in raws) {
            val engineRaw = normalizeIslandForEngine(raw)
            if (engineRaw.isBlank()) return StatementPlan(emptyList(), emptyList(), StatementMode.FAILED, raws.size)
            val masked = PlaceholderGuard.mask(engineRaw)
            val guarded = prepareGuarded(masked, sink, guard)
                ?: return StatementPlan(emptyList(), emptyList(), StatementMode.FAILED, raws.size)
            islands += IslandPlan(raw, masked, guarded)
        }
        if (islands.isEmpty()) return StatementPlan(emptyList(), emptyList(), StatementMode.FAILED, raws.size)

        if (islands.size == 1) {
            return StatementPlan(islands, listOf(islands[0].guarded.engineText), StatementMode.SINGLE, raws.size)
        }
        val engineTexts = islands.map { it.guarded.engineText }
        val collides = engineTexts.any { text ->
            BOUNDARY_PREFIX.containsMatchIn(text)
        }
        if (islands.any { it.guarded.preserveVerbatim } || collides) {
            // A second-level escape is opaque grammar and a sentinel that already occurs in the text
            // cannot be split back; both keep the historical per-island engine calls.
            return StatementPlan(islands, engineTexts, StatementMode.INDEPENDENT, raws.size)
        }
        return StatementPlan(islands, listOf(assemble(engineTexts)), StatementMode.ASSEMBLED, raws.size)
    }

    private fun assemble(engineTexts: List<String>): String = buildString {
        append(engineTexts[0])
        for (index in 1 until engineTexts.size) {
            append('\n').append(boundary(index)).append('\n').append(engineTexts[index])
        }
    }

    private fun boundary(index: Int): String = "__MSFSTMTBOUND_${index}__"

    /**
     * True when [island] opens a new SQL statement. Structural carving keeps a nested statement
     * element (`<selectKey>` inside an `<insert>`) in the enclosing statement's segment list, so the
     * segment order alone does not tell statement boundaries apart; assembling two statements into one
     * engine input would make the formatter parse them as one. The check is token-shaped, not
     * tag-shaped: the SQL Layer still never classifies a tag by name (ADR-0023 §2).
     */
    internal fun startsStatement(island: String): Boolean =
        STATEMENT_START.containsMatchIn(island.trimStart())

    /**
     * Splits an assembled statement engine input back into its islands at the boundary sentinels.
     * A single-island input comes back as itself. Recording test doubles and diagnostics use this so
     * they observe islands rather than the assembly envelope the engine actually receives.
     */
    internal fun splitStatementInput(text: String): List<String> {
        val matches = BOUNDARY_PREFIX.findAll(text).toList()
        if (matches.isEmpty()) return listOf(text)
        val islands = mutableListOf<String>()
        var from = 0
        matches.forEach { match ->
            islands += text.substring(from, match.range.first)
            from = match.range.last + 1
        }
        islands += text.substring(from)
        return islands
    }

    /**
     * Splits an assembled statement's formatted text back into its islands. Returns `null` when any
     * sentinel is missing, repeated or out of order: a partial split would attribute one island's
     * whitespace to another, so the caller keeps every island of that statement unchanged instead.
     */
    private fun splitAssembled(formatted: String, islandCount: Int): List<String>? {
        val slices = mutableListOf<String>()
        var from = 0
        for (index in 1 until islandCount) {
            val at = formatted.indexOf(boundary(index), from, ignoreCase = true)
            if (at < 0) return null
            slices += formatted.substring(from, at)
            from = at + boundary(index).length
        }
        slices += formatted.substring(from)
        return slices
    }

    private fun completeStatement(
        plan: StatementPlan,
        outcomes: List<SqlIslandOutcome>,
        sink: FailureSink,
        restore: (maskedText: String, placeholders: List<String>) -> String?,
    ): List<String?> = when (plan.mode) {
        StatementMode.FAILED -> List(plan.islandCount) { null }

        StatementMode.SINGLE, StatementMode.INDEPENDENT ->
            plan.islands.mapIndexed { index, island -> reformOutcome(outcomes[index], island, sink, restore) }

        StatementMode.ASSEMBLED -> {
            val outcome = outcomes.single()
            if (outcome is SqlIslandOutcome.Unavailable) {
                sink.onFailure(categoryFor(outcome.reason), outcome.detail)
                List(plan.islandCount) { null }
            } else {
                val formatted = (outcome as SqlIslandOutcome.Available).formattedText
                val slices = splitAssembled(formatted, plan.islands.size)
                if (slices == null) {
                    sink.onFailure(
                        FailureCategory.SQL_PARSE_FAILED,
                        "statement-boundary sentinels did not survive the engine round-trip; " +
                            "the statement's islands were kept unchanged.",
                    )
                    List(plan.islandCount) { null }
                } else {
                    plan.islands.mapIndexed { index, island -> backfillInto(slices[index], island, sink, restore) }
                }
            }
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
        island: IslandPlan,
        sink: FailureSink,
        restore: (maskedText: String, placeholders: List<String>) -> String?,
    ): String? {
        if (outcome is SqlIslandOutcome.Unavailable) {
            sink.onFailure(categoryFor(outcome.reason), outcome.detail)
            return null
        }
        return backfillInto((outcome as SqlIslandOutcome.Available).formattedText, island, sink, restore)
    }

    /**
     * Apply the engine's layout for one island to that island's own tokens. [formatted] is the
     * engine text for the island itself (single-island statement) or the island's slice of the
     * assembled statement; both carry exactly this island's ordered tokens, so the token-anchored
     * backfill and the placeholder round-trip stay per island.
     */
    private fun backfillInto(
        formatted: String,
        island: IslandPlan,
        sink: FailureSink,
        restore: (maskedText: String, placeholders: List<String>) -> String?,
    ): String? {
        val raw = island.raw
        val masked = island.masked
        val guarded = island.guarded
        // A second-level escape is opaque SQL grammar: keep the source spelling and layout instead
        // of anchoring the formatter's malformed token split (which is not second-pass stable).
        if (guarded.preserveVerbatim) return raw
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

    /** Statement inputs per engine write command; unchanged from the per-island chunk size. */
    private const val ENGINE_BATCH_SIZE = 8

    /**
     * Statement-boundary sentinel shape. Identifier-shaped so the platform SQL formatter keeps it
     * as one token inside any clause, distinctive enough to collide with real SQL only by accident;
     * a collision downgrades the statement to the per-island pipeline instead of corrupting it.
     */
    private val BOUNDARY_PREFIX = Regex("""__MSFSTMTBOUND_\d+__""", RegexOption.IGNORE_CASE)

    /** Statement-opening keywords; see [startsStatement]. */
    private val STATEMENT_START = Regex("""^(select|insert|update|delete|merge|with)\b""", RegexOption.IGNORE_CASE)
}
