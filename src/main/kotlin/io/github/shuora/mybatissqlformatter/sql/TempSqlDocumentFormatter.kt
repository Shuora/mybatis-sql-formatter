package io.github.shuora.mybatissqlformatter.sql

import com.intellij.lang.Language
import com.intellij.openapi.project.Project
import io.github.shuora.mybatissqlformatter.style.SqlCodeStyle

/**
 * Reformatting of a raw SQL island through a synthetic, in-memory `.sql` document, delegating token
 * casing, wrapping, alignment and comma placement to the platform SQL formatter under
 * `Settings | Editor | Code Style | SQL`.
 *
 * Rationale (see spec #1 "Two-Layer Formatting → SQL Layer" and spike research
 * `docs/research/spike-temp-sql.md`): each SQL island is wrapped in its own detached `.sql`
 * document and formatted by the same platform SQL formatter that formats a standalone `.sql` file;
 * the formatted text is later backfilled token-by-token (anchored on the token sequence, never on
 * line numbers or offsets).
 *
 * Threading and preconditions
 * --------------------------
 * * The caller must invoke [format] inside a write command action (`WriteCommandAction` or a
 *   `CommandProcessor` command), which implies a write action. `CodeStyleManager.reformat` opens a
 *   PSI transaction: the platform rejects PSI changes made outside a command even inside a plain
 *   write action (verified for the XML layer by the spike stack trace:
 *   `IncorrectOperationException: Must not change PSI outside command or undo-transparent action`).
 * * [project] must be an open, alive project. The synthetic document is an in-memory PSI file
 *   created with [com.intellij.psi.PsiFileFactory]; it is never written to disk and has no virtual
 *   file. SQL code style is resolved from the project's current `CodeStyleSettings` at call time.
 * * The input is one raw SQL island as extracted from the Mapper XML; it must not contain boundary
 *   tags (`<if>`, `<where>`, `<foreach>`, ...), `${}`/`#{}` placeholders or CDATA bodies. Splitting
 *   dynamic statements into islands and preserving placeholders are upstream responsibilities.
 *
 * SQL support and dialect resolution (no `com.intellij.database` link)
 * --------------------------------------------------------------------
 * Production code must compile against the default IntelliJ Platform (Community), which ships no
 * Database/SQL plugin. SQL support is detected only through `Language.findLanguageByID("SQL")`;
 * every Database plugin type is accessed reflectively and referenced by string only. When SQL
 * support is absent, [format] returns [Result.Unavailable] instead of throwing; the caller keeps the
 * original island text and records the [Result.Unavailable.reason].
 *
 * The dialect reported in [Result.Available.dialectName] is read reflectively from the produced
 * PSI (`com.intellij.sql.psi.SqlFile#getSqlLanguage` → its database dialect display name). Per-file
 * dialect mappings are keyed by a virtual file; a detached document has none and inherits the
 * project default (Generic when nothing is configured).
 *
 * Issue #36: the per-run PSI-file reuse lives in [TempSqlDocumentSession]; this stateless entry
 * delegates each call to a short-lived session, so direct callers (spike/fidelity tests) keep the
 * one-detached-file-per-call contract and no cross-run state.
 */
object TempSqlDocumentFormatter {

    /** Language ID of the platform SQL language (`com.intellij.sql.psi.SqlLanguage`). */
    const val SQL_LANGUAGE_ID: String = "SQL"

    /** Outcome of a formatting attempt. Never an exception: failure surfaces as [Result.Unavailable]. */
    sealed interface Result {
        /** The synthetic document was formatted; [formattedText] is the reformatted island text. */
        data class Available(
            /** Reformatted SQL as it appears in the detached PSI file (whole document; SQL has no wrapper root). */
            val formattedText: String,

            /** `Language.id` of the SQL language that parsed the document (expected `SQL`). */
            val languageId: String,

            /** Resolved dialect display name; [SqlCodeStyle.DEFAULT_DIALECT] when unresolved. */
            val dialectName: String,
        ) : Result

        /** SQL support or a precondition was unavailable; the caller must keep the original text. */
        data class Unavailable(
            val reason: Reason,
            /** Human-readable, decidable explanation class/exception name and message when applicable. */
            val detail: String,
        ) : Result
    }

    /** Why formatting could not run. */
    sealed class Reason(val name: String) {
        /** `Language.findLanguageByID("SQL")` returned null: the Database Tools and SQL plugin is absent. */
        object SQL_LANGUAGE_MISSING : Reason("SQL_LANGUAGE_MISSING")

        /** An open [Project] was required to create the detached PSI file but was not supplied. */
        object PROJECT_REQUIRED : Reason("PROJECT_REQUIRED")

        /** `PsiFileFactory` could not produce a SQL PSI file from the island text. */
        object PSI_CREATION_FAILED : Reason("PSI_CREATION_FAILED")

        /** `CodeStyleManager.reformat` failed; [Result.Unavailable.detail] carries the failure. */
        object FORMAT_FAILED : Reason("FORMAT_FAILED")
    }

    /** `true` when the runtime platform exposes the SQL language (Database Tools plugin present). */
    fun isSqlSupportPresent(): Boolean = Language.findLanguageByID(SQL_LANGUAGE_ID) != null

    /**
     * Creates a detached `.sql` PSI file for [sql] and reformats it with the platform SQL formatter.
     * A fresh [TempSqlDocumentSession] is used per call; no PSI, document or dialect state is cached
     * across calls.
     *
     * @param project open project supplying the current `CodeStyleSettings`; `null` yields a decidable
     *   [Result.Unavailable] rather than a crash.
     * @param sql raw SQL island text; boundary tags, placeholders and CDATA must have been stripped upstream.
     */
    fun format(project: Project?, sql: String): Result = TempSqlDocumentSession(project).format(sql)
}
