package io.github.shuora.mybatissqlformatter.sql

import com.intellij.lang.Language
import com.intellij.openapi.project.Project
import com.intellij.psi.PsiFile
import com.intellij.psi.PsiFileFactory
import com.intellij.psi.codeStyle.CodeStyleManager
import io.github.shuora.mybatissqlformatter.style.SqlCodeStyle

/**
 * Reformatting of a raw SQL island through a synthetic, in-memory `.sql` document, delegating token
 * casing, wrapping, alignment and comma placement to the platform SQL formatter under
 * `Settings | Editor | Code Style | SQL`.
 *
 * Rationale (see spec #1 "Two-Layer Formatting → SQL Layer" and spike research
 * `docs/research/spike-temp-sql.md`): each SQL island is wrapped in its own temporary `.sql`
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
 *   [format] acquires neither a command nor a write action itself; a `ReformatCode` post-processor
 *   and a `ReformatCodeProcessor` already run inside such a command.
 * * [project] must be an open, alive project. The synthetic document is an in-memory PSI file
 *   created with [PsiFileFactory]; it is never written to disk and has no virtual file. SQL code
 *   style is resolved from the project's current `CodeStyleSettings` at call time (no caching
 *   across format runs).
 * * The input is one raw SQL island as extracted from the Mapper XML; it must not contain boundary
 *   tags (`<if>`, `<where>`, `<foreach>`, ...), `${}`/`#{}` placeholders or CDATA bodies. Splitting
 *   dynamic statements into islands and preserving placeholders are upstream responsibilities.
 *
 * SQL support and dialect resolution (no `com.intellij.database` link)
 * --------------------------------------------------------------------
 * Production code must compile against the default IntelliJ Platform (Community), which ships no
 * Database/SQL plugin. SQL support is therefore detected only through
 * `Language.findLanguageByID("SQL")`; every Database plugin type is accessed reflectively and
 * referenced by string only. When SQL support is absent, [format] returns [Result.Unavailable]
 * instead of throwing; the caller keeps the original island text and reports the [Result.Unavailable.reason].
 *
 * The dialect reported in [Result.Available.dialectName] is read reflectively from the produced
 * PSI (`com.intellij.sql.psi.SqlFile#getSqlLanguage` → its database dialect display name). Per-file
 * dialect mappings are keyed by a virtual file; a detached document has none and inherits the project
 * default (Generic when nothing is configured). If SQL support or the dialect type is absent or
 * unreadable, the dialect falls back to [SqlCodeStyle.DEFAULT_DIALECT]. See
 * `docs/research/spike-temp-sql.md` for the full resolution path and its limitations.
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
            /** Human-readable, decidable explanation (class/exception name and message when applicable). */
            val detail: String,
        ) : Result
    }

    /** Why formatting could not run. */
    enum class Reason {
        /** `Language.findLanguageByID("SQL")` returned null: the Database Tools and SQL plugin is absent. */
        SQL_LANGUAGE_MISSING,

        /** An open [Project] was required to create the detached PSI file but was not supplied. */
        PROJECT_REQUIRED,

        /** `PsiFileFactory` could not produce a SQL PSI file from the island text. */
        PSI_CREATION_FAILED,

        /** `CodeStyleManager.reformat` failed; [Result.Unavailable.detail] carries the failure. */
        FORMAT_FAILED,
    }

    /** `true` when the runtime platform exposes the SQL language (Database Tools plugin present). */
    fun isSqlSupportPresent(): Boolean = Language.findLanguageByID(SQL_LANGUAGE_ID) != null

    /**
     * Creates a detached `.sql` PSI file for [sql] and reformats it with the platform SQL formatter.
     *
     * @param project open project supplying the current `CodeStyleSettings`; `null` yields a decidable
     *   [Result.Unavailable] rather than a crash.
     * @param sql raw SQL island text; boundary tags, placeholders and CDATA must have been stripped upstream.
     */
    fun format(project: Project?, sql: String): Result {
        val language = Language.findLanguageByID(SQL_LANGUAGE_ID)
            ?: return Result.Unavailable(
                Reason.SQL_LANGUAGE_MISSING,
                "Language.findLanguageByID(\"$SQL_LANGUAGE_ID\") returned null: the Database Tools and SQL plugin is not installed.",
            )
        if (project == null) {
            return Result.Unavailable(
                Reason.PROJECT_REQUIRED,
                "an open Project is required to create the detached SQL PSI file.",
            )
        }

        val file: PsiFile = try {
            PsiFileFactory.getInstance(project)
                .createFileFromText("mybatis-island.sql", language, sql)
        } catch (t: Throwable) {
            return Result.Unavailable(Reason.PSI_CREATION_FAILED, describe(t))
        }

        try {
            CodeStyleManager.getInstance(project).reformat(file)
        } catch (t: Throwable) {
            return Result.Unavailable(Reason.FORMAT_FAILED, describe(t))
        }

        return Result.Available(
            formattedText = file.text,
            languageId = language.id,
            dialectName = resolveDialectName(file),
        )
    }

    /**
     * Reflectively reads the dialect display name from the SQL PSI file. Any mismatch between the
     * Database plugin's classes and this release degrades to the Generic default instead of throwing.
     */
    private fun resolveDialectName(file: PsiFile): String {
        return try {
            val sqlFileClass = Class.forName("com.intellij.sql.psi.SqlFile")
            if (!sqlFileClass.isInstance(file)) return SqlCodeStyle.DEFAULT_DIALECT

            val dialectLanguage = sqlFileClass.getMethod("getSqlLanguage").invoke(file)
                ?: return SqlCodeStyle.DEFAULT_DIALECT
            val databaseDialect = dialectLanguage.javaClass
                .getMethod("getDatabaseDialect")
                .invoke(dialectLanguage)
                ?: return SqlCodeStyle.DEFAULT_DIALECT
            val displayName = databaseDialect.javaClass
                .getMethod("getDisplayName")
                .invoke(databaseDialect) as? String

            displayName?.takeIf { it.isNotBlank() } ?: SqlCodeStyle.DEFAULT_DIALECT
        } catch (t: Throwable) {
            SqlCodeStyle.DEFAULT_DIALECT
        }
    }

    private fun describe(t: Throwable): String =
        "${t.javaClass.name}: ${t.message ?: "(no message)"}"
}
