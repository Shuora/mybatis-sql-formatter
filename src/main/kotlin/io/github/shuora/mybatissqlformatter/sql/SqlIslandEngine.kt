package io.github.shuora.mybatissqlformatter.sql

/**
 * IDE-free boundary abstraction over the platform SQL formatter (issue #14, ADR-0010).
 *
 * The pure [PureSqlStatementFormatter] orchestrates island extraction, failure degradation and
 * token-anchored backfill without ever seeing a Project, PSI file or `CodeStyleSettings`. The
 * platform interaction is supplied through this one function-interface seam: the production
 * adapter wraps [TempSqlDocumentFormatter] behind it, and headless / pure-JUnit tests inject a
 * fake. Production code must not link `com.intellij.database`; the reason carried by
 * [Unavailable] is a plain string, not a platform enum.
 */
fun interface SqlIslandEngine {

    /**
     * Reformats one raw SQL island. Implementations must never throw: an unavailable platform,
     * a missing SQL language or a formatter failure surfaces as [SqlIslandOutcome.Unavailable],
     * and the SQL Layer then keeps the original island text.
     */
    fun formatIsland(sql: String): SqlIslandOutcome
}

/**
 * Optional chunk extension of [SqlIslandEngine] (issue #30): several eligible islands are formatted
 * inside one platform write command instead of acquiring one command per island. Each island still
 * keeps its own detached `.sql` document and per-island anchoring; a shared detached document for a
 * chunk was tried and measured as a regression on IntelliJ Ultimate (parser recovery could not be
 * anchored back onto MyBatis placeholder bodies, see `docs/research/progress-cancel-perf.md`).
 * Chunk outcomes stay position-aligned with the input island list, and the per-island failure
 * contract of [formatIsland] is preserved: no half-formatted island, no exception escaping the seam.
 */
interface BatchedSqlIslandEngine : SqlIslandEngine {

    /** Format [sqls] in order; one outcome per input island, position-aligned. */
    fun formatBatch(sqls: List<String>): List<SqlIslandOutcome>

    override fun formatIsland(sql: String): SqlIslandOutcome = formatBatch(listOf(sql)).single()
}

/**
 * Engine that can lay out a whole statement (spec #64, ticket #65): the statement text between
 * boundary-tag markers, optionally carrying ghost SQL fragments, is submitted in one call and the
 * platform returns its own layout. Platform adapters opt in; pure-JUnit fakes for the per-island
 * fallback pipeline do not, so they observe the 0.4.x own-rule path unchanged.
 */
interface WholeStatementSqlEngine : SqlIslandEngine

/** Outcome of one island formatting attempt, mirroring the seam contract of `TempSqlDocumentFormatter.Result`. */
sealed interface SqlIslandOutcome {

    /** The island was reformatted; [formattedText] is the reformatted island text. */
    data class Available(
        val formattedText: String,
        /** Resolved dialect display name; `Generic` when unresolved. */
        val dialectName: String,
    ) : SqlIslandOutcome

    /** The platform could not format the island; the caller keeps the original island text. */
    data class Unavailable(
        /** Stable reason name (e.g. `SQL_LANGUAGE_MISSING`, `FORMAT_FAILED`), plain for seam safety. */
        val reason: String,
        /** Human-readable, decidable explanation (class/exception name and message when applicable). */
        val detail: String,
    ) : SqlIslandOutcome
}
