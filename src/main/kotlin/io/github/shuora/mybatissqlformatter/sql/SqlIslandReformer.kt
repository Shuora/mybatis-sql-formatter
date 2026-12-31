package io.github.shuora.mybatissqlformatter.sql

import io.github.shuora.mybatissqlformatter.compat.countCompat
import io.github.shuora.mybatissqlformatter.compat.mapIndexedCompat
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

    /**
     * One island as it enters the statement assembly (issue #58). [prefix] / [suffix] are the
     * punctuation the *container tag* supplies at run time but the text node does not contain —
     * `<foreach open="(" close=")">` around an `in` list, a `<where>`/`<trim>` body that starts with
     * a bare conjunction. They are synthesised into the text handed to the engine so the assembled
     * statement parses, and stripped again before the island is backfilled, so no synthetic token
     * ever reaches the document.
     */
    internal data class IslandInput(
        val raw: String,
        val prefix: String = "",
        val suffix: String = "",
    )

    fun reform(
        engine: SqlIslandEngine,
        raw: String,
        style: SqlCodeStyle,
        sink: FailureSink,
        restore: (maskedText: String, placeholders: List<String>) -> String? = { maskedText, placeholders -> PlaceholderGuard.restore(maskedText, placeholders) },
        guard: (maskedText: String) -> EntityGuard.GuardedIsland = { maskedText -> EntityGuard.decode(maskedText) },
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
        return reformOutcome(outcome, IslandPlan(raw, masked, guarded, assemblyText = guarded.engineText), sink, restore)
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
        restore: (maskedText: String, placeholders: List<String>) -> String? = { maskedText, placeholders -> PlaceholderGuard.restore(maskedText, placeholders) },
        guard: (maskedText: String) -> EntityGuard.GuardedIsland = { maskedText -> EntityGuard.decode(maskedText) },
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
            reformOutcome(outcomes[index], IslandPlan(raw, masked[index]!!, islandGuarded, assemblyText = islandGuarded.engineText), sink, restore)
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
    @JvmName("reformStatementTexts")
    fun reformStatements(
        engine: SqlIslandEngine,
        statements: List<List<String>>,
        style: SqlCodeStyle,
        sink: FailureSink,
        checkpoint: () -> Unit = {},
        restore: (maskedText: String, placeholders: List<String>) -> String? = { maskedText, placeholders -> PlaceholderGuard.restore(maskedText, placeholders) },
        guard: (maskedText: String) -> EntityGuard.GuardedIsland = { maskedText -> EntityGuard.decode(maskedText) },
    ): List<List<String?>> = reformStatements(
        engine,
        statements.map { raws -> raws.map { IslandInput(it) } },
        style,
        sink,
        checkpoint,
        restore,
        guard,
    )

    /**
     * Statement-level reform with per-island container punctuation (issue #58).
     *
     * @see IslandInput for what [IslandInput.prefix] / [IslandInput.suffix] are and why they never
     *   reach the document.
     */
    fun reformStatements(
        engine: SqlIslandEngine,
        statements: List<List<IslandInput>>,
        style: SqlCodeStyle,
        sink: FailureSink,
        checkpoint: () -> Unit = {},
        restore: (maskedText: String, placeholders: List<String>) -> String? = { maskedText, placeholders -> PlaceholderGuard.restore(maskedText, placeholders) },
        guard: (maskedText: String) -> EntityGuard.GuardedIsland = { maskedText -> EntityGuard.decode(maskedText) },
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
                inputs.mapIndexedCompat { index, input ->
                    if (index % ENGINE_BATCH_SIZE == 0) checkpoint()
                    engine.formatIsland(input)
                }
            }
        } catch (t: Throwable) {
            sink.onFailure(FailureCategory.SQL_PARSE_FAILED, FailureDescriptions.describe(t))
            return statements.map { inputs -> inputs.map { null } }
        }
        check(outcomes.size == inputs.size) {
            "engine returned ${outcomes.size} outcomes for ${inputs.size} statement inputs"
        }

        var cursor = 0
        return plans.map { plan ->
            val slice = outcomes.subList(cursor, cursor + plan.engineInputs.size)
            cursor += plan.engineInputs.size
            val (effectivePlan, effectiveSlice) = settleLayout(engine, plan, slice, sink)
            completeStatement(effectivePlan, effectiveSlice, sink, restore)
        }
    }

    /** One island of a statement: its raw text plus the prepared masked/guarded engine view. */
    private class IslandPlan(
        val raw: String,
        val masked: PlaceholderGuard.MaskedIsland,
        val guarded: EntityGuard.GuardedIsland,
        val prefix: String = "",
        val suffix: String = "",
        /** The island's engine text as it enters the assembly, container punctuation included. */
        val assemblyText: String,
    )

    /**
     * Sentinel shape used to split an assembled statement back into its islands. [IDENT] is the
     * issue #55 default; [COMMENT] is the issue #57 escape for a statement whose identifier-shaped
     * sentinels cost the formatter its parse (see [settleLayout]).
     */
    private sealed class BoundaryForm {
        object IDENT : BoundaryForm()
        object COMMENT : BoundaryForm()
    }

    /** How one statement reaches the engine. */
    private sealed class StatementMode {
        /** One island, one engine call: the historical pipeline. */
        object SINGLE : StatementMode()

        /** Several islands assembled into one statement text; the result is split back. */
        object ASSEMBLED : StatementMode()

        /** Several islands that cannot be assembled: one engine call per island, historical pipeline. */
        object INDEPENDENT : StatementMode()

        /** The statement failed before the engine call; every island returns `null`. */
        object FAILED : StatementMode()
    }

    private class StatementPlan(
        val islands: List<IslandPlan>,
        val engineInputs: List<String>,
        val mode: StatementMode,
        val islandCount: Int,
        val form: BoundaryForm = BoundaryForm.IDENT,
    ) {
        /** Same islands, reached through a different sentinel shape and its own engine input. */
        fun reAssembled(form: BoundaryForm, engineInput: String): StatementPlan =
            StatementPlan(islands, listOf(engineInput), mode, islandCount, form)
    }

    private fun planStatement(
        inputs: List<IslandInput>,
        guard: (maskedText: String) -> EntityGuard.GuardedIsland,
        sink: FailureSink,
    ): StatementPlan {
        val islands = mutableListOf<IslandPlan>()
        for (input in inputs) {
            val engineRaw = normalizeIslandForEngine(input.raw)
            if (engineRaw.isBlank()) return StatementPlan(emptyList(), emptyList(), StatementMode.FAILED, inputs.size)
            val masked = PlaceholderGuard.mask(engineRaw)
            val guarded = prepareGuarded(masked, sink, guard)
                ?: return StatementPlan(emptyList(), emptyList(), StatementMode.FAILED, inputs.size)
            islands += IslandPlan(
                raw = input.raw,
                masked = masked,
                guarded = guarded,
                prefix = input.prefix,
                suffix = input.suffix,
                assemblyText = assemblyTextOf(guarded.engineText, input.prefix, input.suffix),
            )
        }
        if (islands.isEmpty()) return StatementPlan(emptyList(), emptyList(), StatementMode.FAILED, inputs.size)

        if (islands.size == 1) {
            return StatementPlan(
                islands,
                listOf(islands[0].assemblyText),
                StatementMode.SINGLE,
                inputs.size,
            )
        }
        val engineTexts = islands.map { it.assemblyText }
        val collides = engineTexts.any { text ->
            BOUNDARY_TEXT.containsMatchIn(text)
        }
        if (islands.any { it.guarded.preserveVerbatim } || collides) {
            // A second-level escape is opaque grammar and a sentinel that already occurs in the text
            // cannot be split back; both keep the historical per-island engine calls.
            return StatementPlan(islands, engineTexts, StatementMode.INDEPENDENT, inputs.size)
        }
        return StatementPlan(islands, listOf(assemble(engineTexts)), StatementMode.ASSEMBLED, inputs.size)
    }

    /**
     * The text one island contributes to the assembly (issue #58): its own engine text plus whatever
     * punctuation its container tag supplies at run time. The synthesised punctuation goes on its own
     * line so the splitter can find it again and [stripSynthetic] can cut it before backfill.
     */
    private fun assemblyTextOf(engineText: String, prefix: String, suffix: String): String = buildString {
        if (prefix.isNotEmpty()) append(prefix).append('\n')
        append(engineText)
        if (suffix.isNotEmpty()) append('\n').append(suffix)
    }

    private fun assemble(engineTexts: List<String>, form: BoundaryForm = BoundaryForm.IDENT): String = buildString {
        append(engineTexts[0])
        for (index in 1 until engineTexts.size) {
            append('\n').append(boundary(index, form)).append('\n').append(engineTexts[index])
        }
    }

    private fun boundary(index: Int, form: BoundaryForm): String = when (form) {
        BoundaryForm.IDENT -> "__MSFSTMTBOUND_${index}__"
        BoundaryForm.COMMENT -> "/*__MSFB_${index}__*/"
    }

    /**
     * Issue #57/#58 escape: re-run one assembled statement until every structured island has had a
     * real layout pass.
     *
     * The platform formatter formats a statement only when it can parse it. An identifier sentinel
     * dropped between two clauses is a hard parse error wherever an expression is expected
     * (`and h.scr_code in __SENT__`, `… = __SENT__`), and a statement the parser rejects comes back
     * with whole spans byte-identical to the input; a comment-shaped sentinel is parse-transparent.
     * The comment form is *not* the default: on a short island the formatter then leaves the source
     * spacing alone (`name =   #{name}`), which `dynamic-foreach-open-close` locks down.
     *
     * Issue #58 §A: one statement can hold several degraded islands, and the platform formatter's
     * recovery point is not stable, so a single escape call spends the layout chance on whichever
     * islands happened to sit before the recovery point — on the real mapper the last `left join`
     * and its derived table were left flat while the four before it were laid out. The escape is
     * therefore a *loop with per-island bookkeeping*: islands that came back laid out are frozen,
     * the rest are re-assembled (with their current text, i.e. the previous round's output for the
     * ones already laid out) and formatted again, bounded by [MAX_ESCAPE_ROUNDS]. It stops at the
     * first round that lays nothing new out, so a clean statement never pays for it.
     */
    private fun settleLayout(
        engine: SqlIslandEngine,
        plan: StatementPlan,
        outcomes: List<SqlIslandOutcome>,
        sink: FailureSink,
    ): Pair<StatementPlan, List<SqlIslandOutcome>> {
        if (plan.mode != StatementMode.ASSEMBLED) return plan to outcomes
        var outcome = outcomes.single()
        if (outcome !is SqlIslandOutcome.Available) return plan to outcomes
        // An already-formatted statement comes back unchanged; there is nothing to repair.
        if (outcome.formattedText == plan.engineInputs.single()) return plan to outcomes
        var slices = splitAssembled(outcome.formattedText, plan.islands.size, plan.form) ?: return plan to outcomes
        var pending = pendingIslands(plan, slices)
        if (pending.isEmpty()) return plan to outcomes

        var current = plan
        var texts = plan.islands.map { it.assemblyText }
        repeat(MAX_ESCAPE_ROUNDS) {
            val form = BoundaryForm.COMMENT
            val text = assemble(texts, form)
            val retried = try {
                engine.formatIsland(text)
            } catch (t: Throwable) {
                sink.onFailure(FailureCategory.SQL_PARSE_FAILED, FailureDescriptions.describe(t))
                return plan to outcomes
            }
            if (retried !is SqlIslandOutcome.Available) return current to listOf(outcome)
            val retriedSlices = splitAssembled(retried.formattedText, plan.islands.size, form)
                ?: return current to listOf(outcome)
            val stillPending = pending.filter { index ->
                val island = plan.islands[index]
                lacksLayout(island, retriedSlices[index]) || collapsed(island, retriedSlices[index])
            }
            // Freeze what this round laid out: the next round assembles the engine's own text for
            // those islands, so their layout is not thrown away when another island is retried.
            texts = plan.islands.indices.map { index ->
                if (index in stillPending) texts[index] else retriedSlices[index].trim('\n')
            }
            current = current.reAssembled(form, text)
            outcome = retried
            slices = retriedSlices
            if (stillPending.size == pending.size) return current to listOf(outcome)
            pending = stillPending
            if (pending.isEmpty()) return current to listOf(outcome)
        }
        return current to listOf(outcome)
    }

    /**
     * Island indexes the identifier-sentinel round did not serve: either the island came back with
     * no layout at all ([lacksLayout]) or it came back with *fewer* lines than it went in with, i.e.
     * the formatter collapsed the fragment's structure onto one line (issue #58: the `<where>` tail
     * of the real mapper came back as a single joined line, which is damage, not a no-op).
     */
    private fun pendingIslands(plan: StatementPlan, slices: List<String>): List<Int> =
        plan.islands.indices.filter { index ->
            val island = plan.islands[index]
            val slice = slices[index]
            lacksLayout(island, slice) || collapsed(island, slice)
        }

    private fun collapsed(island: IslandPlan, slice: String): Boolean {
        val engineLines = island.guarded.engineText.lines().countCompat { it.isNotBlank() }
        if (engineLines < 2) return false
        val sliceLines = slice.lines().countCompat { it.isNotBlank() }
        return sliceLines < engineLines
    }

    /**
     * True when an island that *has* structure — more than one line and an opening paren, i.e. the
     * derived-table / join shapes #55 exists for — came back from the engine with no layout at all.
     * A one-line island, or one without parentheses, is left alone: the formatter has nothing to lay
     * out there and "unchanged" says nothing about the parse.
     */
    private fun lacksLayout(island: IslandPlan, slice: String): Boolean {
        val engineText = island.guarded.engineText
        if (engineText.lines().size < 2 || !engineText.contains('(')) return false
        return dedent(slice) == dedent(engineText)
    }

    private fun dedent(text: String): String {
        val lines = text.replace("\r\n", "\n").lines().map { it.trimEnd() }.filter { it.isNotBlank() }
        if (lines.isEmpty()) return ""
        val common = lines.minOf { leadingIndent(it) }
        return lines.joinToString("\n") { it.drop(common).trimStart() }
    }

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
        // Either sentinel shape may be in the text: the identifier form is the default assembly, the
        // comment form is the issue #57 escape (§6). A recorder must see islands either way.
        val matches = BOUNDARY_ANY.findAll(text).toList()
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
    private fun splitAssembled(formatted: String, islandCount: Int, form: BoundaryForm): List<String>? {
        val slices = mutableListOf<String>()
        var from = 0
        for (index in 1 until islandCount) {
            val match = Regex(Regex.escape(boundary(index, form)), RegexOption.IGNORE_CASE).find(formatted, from)
                ?: return null
            slices += formatted.substring(from, match.range.first)
            from = match.range.last + 1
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
            plan.islands.mapIndexedCompat { index, island -> reformOutcome(outcomes[index], island, sink, restore) }

        StatementMode.ASSEMBLED -> {
            val outcome = outcomes.single()
            if (outcome is SqlIslandOutcome.Unavailable) {
                sink.onFailure(categoryFor(outcome.reason), outcome.detail)
                List(plan.islandCount) { null }
            } else {
                val formatted = (outcome as SqlIslandOutcome.Available).formattedText
                val slices = splitAssembled(formatted, plan.islands.size, plan.form)
                if (slices == null) {
                    sink.onFailure(
                        FailureCategory.SQL_PARSE_FAILED,
                        "statement-boundary sentinels did not survive the engine round-trip; " +
                            "the statement's islands were kept unchanged.",
                    )
                    List(plan.islandCount) { null }
                } else {
                    plan.islands.mapIndexedCompat { index, island ->
                        val stripped = stripSynthetic(slices[index], island)
                        if (stripped == null) {
                            sink.onFailure(
                                FailureCategory.BACKFILL_MISMATCH,
                                "synthesised container punctuation did not survive the engine " +
                                    "round-trip for one island; that island was kept unchanged.",
                            )
                            null
                        } else {
                            backfillInto(stripped, island, sink, restore)
                        }
                    }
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
        val formatted = (outcome as SqlIslandOutcome.Available).formattedText
        val stripped = stripSynthetic(formatted, island)
        if (stripped == null) {
            sink.onFailure(
                FailureCategory.BACKFILL_MISMATCH,
                "synthesised container punctuation did not survive the engine round-trip; the " +
                    "island was kept unchanged.",
            )
            return null
        }
        return backfillInto(stripped, island, sink, restore)
    }

    /**
     * Removes the container punctuation synthesised for the assembly (issue #58) from one island
     * slice. The punctuation is placed on its own line, but the formatter may join it to its
     * neighbour, so the *tokens* are matched in order and the slice is cut at the last synthesised
     * token instead of at a line boundary. Returns `null` when the synthesised tokens are not where
     * the assembly put them — the caller then keeps that island unchanged rather than mis-anchoring
     * its own tokens.
     */
    private fun stripSynthetic(slice: String, island: IslandPlan): String? {
        if (island.prefix.isEmpty() && island.suffix.isEmpty()) return slice
        var text = slice
        if (island.prefix.isNotEmpty()) text = cutLeadingTokens(text, island.prefix) ?: return null
        if (island.suffix.isNotEmpty()) text = cutTrailingTokens(text, island.suffix) ?: return null
        return text
    }

    private fun cutLeadingTokens(text: String, prefix: String): String? {
        val expected = synthTokens(prefix)
        var cursor = 0
        var lastEnd = 0
        for (token in expected) {
            val match = SYNTH_TOKEN.findAll(text, cursor).firstOrNull() ?: return null
            if (match.value != token) return null
            lastEnd = match.range.last + 1
            cursor = lastEnd
        }
        return text.substring(lastEnd)
    }

    private fun cutTrailingTokens(text: String, suffix: String): String? {
        val expected = synthTokens(suffix)
        var cursor = text.length
        var start = text.length
        for (token in expected.asReversed()) {
            val match = SYNTH_TOKEN.findAll(text)
                .lastOrNull { it.range.last < cursor && text.substring(it.range.last + 1, cursor).isBlank() }
                ?: return null
            if (match.value != token) return null
            start = match.range.first
            cursor = start
        }
        return text.substring(0, start)
    }

    private fun synthTokens(text: String): List<String> = SYNTH_TOKEN.findAll(text).map { it.value }.toList()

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
     * Upper bound on escape rounds per statement (issue #58 §A). One round freezes every island that
     * came back laid out and re-assembles the rest; the loop also stops as soon as a round lays
     * nothing new out, so a statement that cannot be laid out costs one round, not the bound.
     */
    private const val MAX_ESCAPE_ROUNDS = 3

    /** Token shape used to place and remove synthesised container punctuation (issue #58 §C). */
    private val SYNTH_TOKEN = Regex("""[A-Za-z_][A-Za-z0-9_$#]*|\d+|[(),.+\-*/=<>!]+""")

    /**
     * Statement-boundary sentinel shape. Comment-shaped, not identifier-shaped: the platform SQL
     * formatter's parser ignores a comment wherever it may sit, while an identifier dropped between
     * two clauses (`and __SENTINEL__ and …`, `in __SENTINEL__`) is a hard parse error that makes the
     * formatter abandon the rest of the statement — measured on a real 1038-line mapper in issue #57:
     * every derived table after the first bad sentinel came back byte-identical, while the
     * comment-shaped sentinel leaves exactly the layout the sentinel-free text gets. The prefix is
     * distinctive enough to collide with real SQL only by accident; a collision downgrades the
     * statement to the per-island pipeline instead of corrupting it.
     */
    private val BOUNDARY_MARKER = Regex("""/\*__MSFB_\d+__\*/""", RegexOption.IGNORE_CASE)

    /** Either sentinel shape, for readers that must accept both (recording test doubles). */
    private val BOUNDARY_ANY = Regex("""(?:__MSFSTMTBOUND_\d+__|/\*__MSFB_\d+__\*/)""", RegexOption.IGNORE_CASE)

    /** Sentinel *text* without its comment wrapper, for the collision check. */
    private val BOUNDARY_TEXT = Regex("""__MSFB_\d+__""", RegexOption.IGNORE_CASE)

    /** Statement-opening keywords; see [startsStatement]. */
    private val STATEMENT_START = Regex("""^(select|insert|update|delete|merge|with)\b""", RegexOption.IGNORE_CASE)
}
