package io.github.shuora.mybatissqlformatter.entry

import com.intellij.ide.highlighter.XmlFileType
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.AnActionResult
import com.intellij.openapi.actionSystem.ex.AnActionListener
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.actionSystem.IdeActions
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.vfs.VirtualFile
import io.github.shuora.mybatissqlformatter.MapperXmlDetector
import io.github.shuora.mybatissqlformatter.MapperXmlFormatter

/**
 * Production ReformatCode entry point (issue #10, `docs/adr/0007-reformat-entry-wiring.md`).
 *
 * Registered on the **application** message bus for [AnActionListener.TOPIC] (see `plugin.xml`).
 * The listener keeps no state and derives Project / editor / file from the action event, so one
 * application-level instance is enough; a per-project listener would only duplicate it.
 *
 * Filter chain, in order. Each earlier gate returns before any later work, and the reasons are
 * recorded in ADR-0007:
 *
 *  1. **Action identity + performed result.** Only [IdeActions.ACTION_EDITOR_REFORMAT] proceeds,
 *     and only when the action result is [AnActionResult.isPerformed]. Save-on-reformat,
 *     pre-commit and Project-view bulk formatting run the formatter pipeline directly and do not
 *     dispatch this action, so they never reach this listener. `FormatterUtil.isFormatterCalledExplicitly()`
 *     is deliberately **not** consulted: spike #4 measured it reads `false` at the action layer;
 *     it is a formatter-pipeline-local marker and cannot answer the explicit-call question here.
 *  2. **Editor context.** Project, editor and [VirtualFile] must all be present. MVP handles
 *     editor-triggered ReformatCode only; no-editor contexts (Project view bulk, tool windows)
 *     are a no-op.
 *  3. **XML file type fast pre-filter.** Non-XML files are skipped before any text is read.
 *     Detection itself stays content-authoritative (issue #9): file type / extension never upgrades
 *     a content-negative file to Mapper.
 *  4. **Mapper content gate.** [MapperXmlDetector] decides on the raw Document text; a negative
 *     result returns here with the Document untouched.
 *  5. **Format and write.** Fresh style snapshots are taken on every run (nothing cached across
 *     runs), the text goes through the injected [MapperXmlFormatter], and when the result equals
 *     the original text the Document is **not written at all** — no empty edit, no meaningless
 *     undo unit. Otherwise the whole Document is replaced inside one write command; undo
 *     granularity is refined by #12, but this entry never emits several undo units for one Reformat.
 *
 * Failure contract: any throwable anywhere in the chain is caught, logged and swallowed. The
 * Document is left untouched and IDEA's own ReformatCode flow is never broken by this plugin.
 */
class ReformatCodeEntryListener @JvmOverloads constructor(
    private val formatter: MapperXmlFormatter = MapperXmlFormatter(),
    private val snapshotProvider: CodeStyleSnapshotProvider = DefaultCodeStyleSnapshotProvider,
) : AnActionListener {

    override fun afterActionPerformed(
        action: AnAction,
        event: AnActionEvent,
        result: AnActionResult,
    ) {
        try {
            handle(action, event, result)
        } catch (t: Throwable) {
            logger.warn("Mybatis SQL Formatter: ReformatCode entry failed; Document left untouched", t)
        }
    }

    private fun handle(action: AnAction, event: AnActionEvent, result: AnActionResult) {
        // 1. Action identity: this entry only ever reacts to the standard ReformatCode action.
        val actionId = ActionManager.getInstance().getId(action)
        if (actionId != IdeActions.ACTION_EDITOR_REFORMAT) return
        if (!result.isPerformed) return

        // 2. Editor context: no Project / editor / VirtualFile means a non-editor invocation,
        //    which MVP does not handle.
        val project = event.getData(CommonDataKeys.PROJECT) ?: return
        val editor = event.getData(CommonDataKeys.EDITOR) ?: return
        val file = event.getData(CommonDataKeys.VIRTUAL_FILE) ?: return

        // 3. XML fast pre-filter; content detection below remains authoritative.
        if (!isXmlFile(file)) return

        val document = editor.document
        val original = document.text

        // 4. Mapper content gate on raw Document text.
        if (!MapperXmlDetector.isMapperXml(original, file.name)) return

        // 5. Fresh snapshots every run; format; skip the write when nothing changed.
        val snapshots = snapshotProvider.snapshots(project)
        val formatted = formatter.format(original, snapshots.xml, snapshots.sql)
        if (formatted == original) return

        // The platform fires afterAction listeners before the action dispatch leaves its
        // prohibition scope: a synchronous write command there flushes the event queue and posts
        // an AWT event, which the platform forbids inside fireAfterActionPerformed. Defer the
        // Document write to the next EDT cycle; the pure formatting above already ran against the
        // text captured at action time.
        ApplicationManager.getApplication().invokeLater {
            try {
                WriteCommandAction.runWriteCommandAction(project) {
                    document.setText(formatted)
                }
            } catch (t: Throwable) {
                logger.warn("Mybatis SQL Formatter: deferred Document write failed; Document left untouched", t)
            }
        }
    }

    private fun isXmlFile(file: VirtualFile): Boolean {
        if (file.fileType === XmlFileType.INSTANCE) return true
        return file.name.lowercase().endsWith(XML_SUFFIX)
    }

    private companion object {
        const val XML_SUFFIX = ".xml"
        val logger: Logger = Logger.getInstance(ReformatCodeEntryListener::class.java)
    }
}
