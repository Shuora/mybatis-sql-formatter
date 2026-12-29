package io.github.shuora.mybatissqlformatter.sql

import com.intellij.lang.Language
import com.intellij.openapi.project.Project
import com.intellij.psi.PsiDocumentManager
import com.intellij.psi.PsiFile
import com.intellij.psi.PsiFileFactory
import com.intellij.psi.codeStyle.CodeStyleManager
import io.github.shuora.mybatissqlformatter.progress.FormatPerfTracer

/**
 * Stateful, instance-scoped detached `.sql` formatting session (issue #36).
 *
 * The production [TempSqlSqlIslandEngine] constructs one session per ReformatCode run; the session
 * holds **one** reused detached PSI file across that run's islands instead of creating a new
 * detached file per island. The reused file's synthetic (VirtualFile-free, Document-free-of-the-real-mapper)
 * text is swapped through its own view document between islands; nothing here touches the real Mapper
 * `Document`, and the single write-command ownership stays with the engine adapter and `FormatSession`
 * unchanged (ADR-0008, ADR-0010).
 *
 * Lifecycle and failure contract
 * -----------------------------
 *  * No static or cross-run state: the session object dies with the engine instance. Production
 *    constructs the engine per ReformatCode action; pure-JUnit and headless tests construct it per
 *    test. The reused file, its document and the resolved dialect name are never shared between runs.
 *  * Every reuse step degrades to a fresh detached file when the cached file is invalid, its view
 *    document is missing, the text swap fails, or the previous reformat faulted: the reused session
 *    never produces a half-reformatted island and never throws across the seam, matching the existing
 *    unavailable / failure-safe contract.
 *  * The dialect display name is resolved once per session: detached files have no VirtualFile and
 *    inherit the project default dialect, so the dialect is constant across the session's islands.
 *    An unreadable dialect degrades to `SqlCodeStyle.DEFAULT_DIALECT`, same as the per-island path.
 *
 * PSI invalidation handling: after the previous platform reformat, PSI changes stay postponed and the
 * view document stays locked; `PsiDocumentManager.doPostponedOperationsAndUnblockDocument` unblocks it
 * before `Document.setText`, and `commitDocument` rebuilds the PSI tree for the swapped text. The
 * cached file is dropped and recreated when it stops being valid after the swap or a reformat fault.
 */
internal class TempSqlDocumentSession(private val project: Project?) {

    private var cachedFile: PsiFile? = null
    private var cachedDialectName: String? = null

    /** Reformats one raw SQL island through the session's reused detached `.sql` file. */
    fun format(sql: String): TempSqlDocumentFormatter.Result {
        val language = Language.findLanguageByID(TempSqlDocumentFormatter.SQL_LANGUAGE_ID)
            ?: return TempSqlDocumentFormatter.Result.Unavailable(
                TempSqlDocumentFormatter.Reason.SQL_LANGUAGE_MISSING,
                "Language.findLanguageByID(\"${TempSqlDocumentFormatter.SQL_LANGUAGE_ID}\") returned null: " +
                    "the Database Tools and SQL plugin is not installed.",
            )
        if (project == null) {
            return TempSqlDocumentFormatter.Result.Unavailable(
                TempSqlDocumentFormatter.Reason.PROJECT_REQUIRED,
                "an open Project is required to create the detached SQL PSI file.",
            )
        }

        val file = try {
            obtainOrCreateFile(project, language, sql)
        } catch (t: Throwable) {
            return TempSqlDocumentFormatter.Result.Unavailable(
                TempSqlDocumentFormatter.Reason.PSI_CREATION_FAILED,
                describe(t),
            )
        }

        val reformatFault: TempSqlDocumentFormatter.Result.Unavailable? =
            FormatPerfTracer.measure("SQL_REFORMAT") {
                try {
                    CodeStyleManager.getInstance(project).reformat(file)
                    null
                } catch (t: Throwable) {
                    cachedFile = null
                    TempSqlDocumentFormatter.Result.Unavailable(
                        TempSqlDocumentFormatter.Reason.FORMAT_FAILED,
                        describe(t),
                    )
                }
            }
        if (reformatFault != null) return reformatFault

        val dialectName = FormatPerfTracer.measure("SQL_DIALECT") {
            cachedDialectName ?: SqlDialectDisplayNames.displayNameOfFile(file).also {
                cachedDialectName = it
            }
        }

        return TempSqlDocumentFormatter.Result.Available(
            formattedText = file.text,
            languageId = language.id,
            dialectName = dialectName,
        )
    }

    private fun obtainOrCreateFile(project: Project, language: Language, sql: String): PsiFile {
        val cached = cachedFile
        if (cached != null && cached.isValid) {
            val document = cached.viewProvider.document
            if (document != null) {
                val reused = FormatPerfTracer.measure("SQL_PSI_SWAP") {
                    try {
                        val manager = PsiDocumentManager.getInstance(project)
                        manager.doPostponedOperationsAndUnblockDocument(document)
                        document.setText(sql)
                        manager.commitDocument(document)
                        cached.isValid
                    } catch (_: Throwable) {
                        false
                    }
                }
                if (reused) return cached
                cachedFile = null
            }
        }
        val fresh = FormatPerfTracer.measure("SQL_PSI_CREATE") {
            PsiFileFactory.getInstance(project)
                .createFileFromText("mybatis-island.sql", language, sql)
        }
        cachedFile = fresh
        return fresh
    }

    private fun describe(t: Throwable): String =
        "${t.javaClass.name}: ${t.message ?: "(no message)"}"
}
