package io.github.shuora.mybatissqlformatter.sql

import com.intellij.openapi.project.Project

/**
 * Production adapter: binds the platform [TempSqlDocumentFormatter] (detached in-memory `.sql`
 * document) to the IDE-free [SqlIslandEngine] seam used by [PureSqlStatementFormatter].
 *
 * The only platform dependency held here is the open [Project] passed in by the boundary layer
 * (the ReformatCode entry or a headless platform test). As with [TempSqlDocumentFormatter], this
 * class references no `com.intellij.database` type directly: SQL support detection and dialect
 * reflection stay inside the temp-document formatter.
 *
 * Threading follows the temp-document formatter's contract: the caller must invoke [formatIsland]
 * inside a write command action, because `CodeStyleManager.reformat` opens a PSI transaction.
 * The adapter itself acquires neither a command nor a write action; see `notes/06-sql.md` and
 * `docs/adr/0010-sql-layer.md`.
 */
class TempSqlSqlIslandEngine(
    private val project: Project?,
) : SqlIslandEngine {

    override fun formatIsland(sql: String): SqlIslandOutcome =
        when (val result = TempSqlDocumentFormatter.format(project, sql)) {
            is TempSqlDocumentFormatter.Result.Available ->
                SqlIslandOutcome.Available(result.formattedText, result.dialectName)
            is TempSqlDocumentFormatter.Result.Unavailable ->
                SqlIslandOutcome.Unavailable(result.reason.name, result.detail)
        }
}
