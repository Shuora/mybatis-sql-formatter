package io.github.shuora.mybatissqlformatter.sql

import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Computable

/**
 * Production adapter: binds the platform [TempSqlDocumentFormatter] (detached in-memory `.sql`
 * document) to the IDE-free [SqlIslandEngine] seam used by [PureSqlStatementFormatter].
 *
 * The only platform dependency held here is the open [Project] passed in by the boundary layer
 * (the ReformatCode entry or a headless platform test). As with [TempSqlDocumentFormatter], this
 * class references no `com.intellij.database` type directly: SQL support detection and dialect
 * reflection stay inside the temp-document formatter.
 *
 * Command ownership (issue #16, ADR-0012 §"Command and undo ownership"): `CodeStyleManager.reformat`
 * opens a PSI transaction, so the detached `.sql` reformat runs inside a [WriteCommandAction] owned
 * by this adapter, mirroring [io.github.shuora.mybatissqlformatter.xml.PlatformXmlFragmentHost]. The
 * synthetic file has no VirtualFile and no Document, so this command creates no undoable on the real
 * Mapper Document; the document-level replacement and its single undo unit stay owned by
 * `FormatSession` (issue #12, ADR-0008). The adapter still never throws: a missing project, a
 * command failure or any other [Throwable] degrades to [SqlIslandOutcome.Unavailable], and the SQL
 * Layer keeps the original island text.
 *
 * Chunk formatting ([formatBatch]) acquires one write command for several eligible islands instead
 * of one command per island; each island still keeps its own detached `.sql` document and its own
 * per-island outcome, so the single-island failure contract is unchanged (issue #30).
 */
class TempSqlSqlIslandEngine(
    private val project: Project?,
) : BatchedSqlIslandEngine {

    override fun formatIsland(sql: String): SqlIslandOutcome = formatBatch(listOf(sql)).single()

    override fun formatBatch(sqls: List<String>): List<SqlIslandOutcome> {
        val project = project
            ?: return sqls.map {
                SqlIslandOutcome.Unavailable(
                    "PROJECT_REQUIRED",
                    "an open Project is required to create the detached SQL PSI file.",
                )
            }
        if (!TempSqlDocumentFormatter.isSqlSupportPresent()) {
            return sqls.map {
                SqlIslandOutcome.Unavailable(
                    "SQL_LANGUAGE_MISSING",
                    "Language.findLanguageByID(\"SQL\") returned null: the Database Tools and SQL plugin is not installed.",
                )
            }
        }
        return try {
            WriteCommandAction.runWriteCommandAction(project, Computable {
                // Detached documents inherit the project default dialect; resolve it once for the
                // chunk instead of reflectively per island.
                var dialectName: String? = null
                sqls.map { sql ->
                    when (val result = TempSqlDocumentFormatter.format(project, sql)) {
                        is TempSqlDocumentFormatter.Result.Available -> {
                            val resolved = dialectName ?: result.dialectName
                            dialectName = resolved
                            SqlIslandOutcome.Available(result.formattedText, resolved)
                        }
                        is TempSqlDocumentFormatter.Result.Unavailable ->
                            SqlIslandOutcome.Unavailable(result.reason.name, result.detail)
                    }
                }
            })
        } catch (t: Throwable) {
            sqls.map {
                SqlIslandOutcome.Unavailable(
                    "COMMAND_FAILED",
                    "${t.javaClass.name}: ${t.message ?: "(no message)"}",
                )
            }
        }
    }
}
