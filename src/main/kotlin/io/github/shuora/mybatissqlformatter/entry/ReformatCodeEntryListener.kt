package io.github.shuora.mybatissqlformatter.entry

import com.intellij.ide.highlighter.XmlFileType
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.AnActionResult
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.actionSystem.IdeActions
import com.intellij.openapi.actionSystem.ex.AnActionListener
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.editor.Document
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Computable
import com.intellij.openapi.vfs.VirtualFile
import java.util.Collections
import java.util.WeakHashMap
import io.github.shuora.mybatissqlformatter.MapperXmlDetector
import io.github.shuora.mybatissqlformatter.MapperXmlFormatter
import io.github.shuora.mybatissqlformatter.failure.DefaultFormatFailureReporter
import io.github.shuora.mybatissqlformatter.failure.FailureCategory
import io.github.shuora.mybatissqlformatter.failure.FailureSink
import io.github.shuora.mybatissqlformatter.failure.FormatFailureReporter
import io.github.shuora.mybatissqlformatter.selection.FormattingScope
import io.github.shuora.mybatissqlformatter.selection.RegionEdit
import io.github.shuora.mybatissqlformatter.selection.RegionReplacement
import io.github.shuora.mybatissqlformatter.selection.SelectionResolver
import io.github.shuora.mybatissqlformatter.progress.FormatPerfTracer
import io.github.shuora.mybatissqlformatter.sql.PureSqlStatementFormatter
import io.github.shuora.mybatissqlformatter.sql.TempSqlSqlIslandEngine
import io.github.shuora.mybatissqlformatter.xml.PlatformXmlFragmentHost

/**
 * Production ReformatCode entry point (issue #10, `docs/adr/0007-reformat-entry-wiring.md`;
 * transaction skeleton from issue #12, `docs/adr/0008-format-transaction.md`).
 *
 * Registered on the **application** message bus for [AnActionListener.TOPIC] (see `plugin.xml`).
 * The listener keeps no state and derives Project / editor / file from the action event, so one
 * application-level instance is enough; a per-project listener would only duplicate it.
 *
 * Filter chain, in order. Each earlier gate returns before any later work, and the reasons are
 * recorded in ADR-0007:
 *
 *  1. **Action identity + performed result.** Only [IdeActions.ACTION_EDITOR_REFORMAT] proceeds,
 *     and only when the action result is [AnActionResult.isPerformed].
 *  2. **Editor context.** Project, editor and [VirtualFile] must all be present.
 *  3. **XML file type fast pre-filter.** Non-XML files are skipped before any text is read.
 *  4. **Mapper content gate.** [MapperXmlDetector] decides on the raw Document text; a negative
 *     result returns here with the Document untouched.
 *  5. **Format through the transaction.** Fresh style snapshots are taken on every run (nothing
 *     cached across runs), then the work is handed to [FormatSession]: phase 1 produces the new
 *     text under cancellable read-only progress, phase 2 applies it in one write command. Equal
 *     text reports [FormatSession.Result.Unchanged] and produces no command and no undo point.
 *
 * An injected [MapperXmlFormatter] is the test seam (ADR-0004 §1) and is used as-is; the production
 * default (`null`) binds a [PlatformXmlFragmentHost] to the current Project, so the XML Layer
 * (issue #13) runs against the live project `Code Style | XML`. The SQL Layer collaborator
 * (issue #14) is constructed per run and passed through the four-arg seam overload; it degrades to
 * the original text when SQL support is absent or formatting fails. Detached-document PSI reformat
 * command placement is reconciled with the entry transaction in #16; see `notes/14-sql-layer.md`.
 *
 * The session indicator is adapted to [IndicatorFormatProgress] inside the plan closure, so SQL
 * chunks and the XML phase share phase text, island fraction and cooperative cancellation checkpoints
 * (issue #30). A selection resolves to intersecting Minimal Complete Elements; the session's single
 * write command then replaces either the whole Document or only those element blocks (issue #27,
 * ADR-0017).
 *
 * Failure contract: any throwable anywhere in the chain is caught, logged and swallowed. The
 * Document is left untouched and IDEA's own ReformatCode flow is never broken by this plugin.
 * Cancellation ([ProcessCanceledException]) is handled inside [FormatSession] as an expected
 * cooperative cancel, not as a failure, and never produces a notice. Layer degradations are
 * reported through the injected [FormatFailureReporter] at most once per `(file, category)`;
 * the reporter itself must never throw (issue #29, ADR-0014).
 */
class ReformatCodeEntryListener @JvmOverloads constructor(
    private val formatter: MapperXmlFormatter? = null,
    private val snapshotProvider: CodeStyleSnapshotProvider = DefaultCodeStyleSnapshotProvider,
    private val taskRunner: FormatTaskRunner = BackgroundableFormatTaskRunner,
    private val failureReporter: FormatFailureReporter = DefaultFormatFailureReporter,
) : AnActionListener {

    /**
     * The standard ReformatCode processor applies the platform's own XML layout before this
     * `afterActionPerformed` listener runs. The XML-first seam derives tag layout and the SQL Base
     * Column from the input document, so formatting the post-processor Document would make the
     * entry a second pass over platform output and diverge from the same-runtime direct chain.
     * Capture the pre-action source and selection; the post-action write still happens after the
     * platform action, as required by ADR-0007 §4.
     */
    private val preActionState = Collections.synchronizedMap(WeakHashMap<Editor, PreReformatState>())

    override fun beforeActionPerformed(action: AnAction, event: AnActionEvent) {
        try {
            if (ActionManager.getInstance().getId(action) != IdeActions.ACTION_EDITOR_REFORMAT) return
            val context = ApplicationManager.getApplication().runReadAction(Computable {
                EntryContext(
                    project = event.getData(CommonDataKeys.PROJECT),
                    editor = event.getData(CommonDataKeys.EDITOR),
                    file = event.getData(CommonDataKeys.VIRTUAL_FILE),
                )
            })
            val editor = context.editor ?: return
            val file = context.file ?: return
            if (!isXmlFile(file)) return
            preActionState[editor] = PreReformatState(
                original = editor.document.text,
                selection = selectionRange(editor),
            )
        } catch (t: Throwable) {
            logger.warn("Mybatis SQL Formatter: ReformatCode pre-action snapshot failed; Document untouched", t)
        }
    }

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
        //    which is a pure-JUnit/headless case MVP does not handle. Issue #41: the VirtualFile
        //    data rule resolves the PSI file through PsiManager, which on the EDT requires read
        //    access; resolve the whole context under one read action. The read action runs
        //    synchronously on the calling thread and closes before the backgroundable plan is
        //    queued: it adds no thread switch, and the deferred single write command plus the
        //    one-undo-unit invariant stay untouched. Gate checks and their order are unchanged.
        val context = ApplicationManager.getApplication().runReadAction(Computable {
            EntryContext(
                project = event.getData(CommonDataKeys.PROJECT),
                editor = event.getData(CommonDataKeys.EDITOR),
                file = event.getData(CommonDataKeys.VIRTUAL_FILE),
            )
        })
        val project = context.project ?: return
        val editor = context.editor ?: return
        val file = context.file ?: return

        // 3. XML fast pre-filter; content detection below remains authoritative.
        if (!isXmlFile(file)) return

        val document = editor.document
        val preState = preActionState.remove(editor)
        val original = preState?.original ?: document.text
        val selection = preState?.selection ?: selectionRange(editor)

        // 4. Mapper content gate on raw Document text.
        if (!MapperXmlDetector.isMapperXml(original)) return

        // 5. Fresh snapshots every run (read on the entry thread; the pure formatter runs in the
        //    session's plan phase), then hand the read-only plan and the deferred write to the
        //    two-phase transaction. A selection resolves to the intersecting Minimal Complete
        //    Elements; the session's single write command then replaces either the whole Document
        //    or only those element blocks (issue #27, ADR-0017).
        val snapshots = snapshotProvider.snapshots(project, file)
        // Issue #29 failure reporting: one file-bound sink forwards layer degradations to the
        // reporter, which dedups per (file, category) and shows a platform notice once. The
        // sink carries no file or platform type; the reporter owns dedup and notification.
        val fileKey = file.url
        val failureSink = FailureSink { category, detail ->
            failureReporter.report(fileKey, category, detail)
        }
        // Boundary wiring for the issue #14 SQL Layer: the Project-bound temp-document engine is
        // constructed here (the pure seam never sees a Project); the SQL Layer degrades to the
        // original text when SQL support is absent or formatting fails.
        val sqlFormatter = PureSqlStatementFormatter(TempSqlSqlIslandEngine(project), failureSink)

        // Issue #50 / spec #49 §1: the Formatting Scope is resolved before any formatter runs and
        // travels into the XML Layer, the SQL Layer and this replacement plan as one shared input.
        val scope = FormatPerfTracer.measure("SCOPE_RESOLVE") {
            SelectionResolver.resolve(original, selection)
        }

        FormatSession(project, taskRunner, fileKey, failureReporter).run { indicator ->
            val progress = IndicatorFormatProgress(indicator)
            val effectiveFormatter = formatter
                ?: MapperXmlFormatter(
                    xmlHost = PlatformXmlFragmentHost(project, failureSink),
                    failureSink = failureSink,
                    progress = progress,
                    // Issue #57: the delivered entry converges, so a second Reformat Code on an
                    // already-formatted mapper is a no-op even where the platform formatter's
                    // margin-clamped alignment needs one more pass to settle.
                    convergeToFixedPoint = true,
                )
            // The scope-aware six-arg seam receives the resolved [scope]; the legacy four-arg test
            // fakes keep working through the WholeFile delegation inside the stored-progress path.
            val formatted = effectiveFormatter.format(
                original, snapshots.xml, snapshots.sql, sqlFormatter, progress, scope,
            )

            when (scope) {
                FormattingScope.WholeFile -> {
                    if (formatted == document.text) FormatSession.Result.Unchanged
                    else FormatSession.Result.Changed { document.setText(formatted) }
                }
                is FormattingScope.Regions -> {
                    // The platform ReformatCode processor applies its own XML layout before this
                    // listener runs, so the current Document text and offsets usually differ from the
                    // pre-action snapshot on a fresh mapper. In that case the selected blocks are
                    // re-located in the current Document by their stable ElementKey; original
                    // blockStart/blockEnd offsets are never reused against a moved Document. A key
                    // that matches neither the current Document nor the formatter output leaves the
                    // Document untouched and reports a mismatch. Issue #50 removes the pre-#27
                    // whole-file fallback, which rewrote bytes outside the selection (spec #49 §8,
                    // acceptance criterion 4).
                    val current = document.text
                    val edits = if (current == original) {
                        RegionReplacement.plan(original, formatted, scope)
                    } else {
                        RegionReplacement.planForCurrent(current, formatted, scope)
                    }
                    when {
                        edits == null -> {
                            // Selected elements could not be matched onto the current Document or
                            // the formatted text: keep the Document verbatim and report the anchor
                            // mismatch. No whole-file replacement is scheduled.
                            failureReporter.report(
                                fileKey,
                                FailureCategory.BACKFILL_MISMATCH,
                                "selected elements could not be anchored onto the current Document; " +
                                    "Document kept verbatim instead of a whole-file replacement.",
                            )
                            FormatSession.Result.Unchanged
                        }
                        edits.isEmpty() -> FormatSession.Result.Unchanged
                        else -> FormatSession.Result.Changed { applyRegionEdits(document, edits) }
                    }
                }
            }
        }
    }

    private fun selectionRange(editor: Editor): IntRange? {
        val model = editor.selectionModel
        if (!model.hasSelection()) return null
        val start = model.selectionStart
        val end = model.selectionEnd
        if (start == end) return null
        return minOf(start, end)..maxOf(start, end)
    }

    private fun applyRegionEdits(document: Document, edits: List<RegionEdit>) {
        // Descending offsets keep earlier replacements from shifting later original offsets.
        edits.sortedByDescending { it.start }.forEach { edit ->
            document.replaceString(edit.start, edit.end, edit.replacement)
        }
    }

    private fun isXmlFile(file: VirtualFile): Boolean {
        if (file.fileType === XmlFileType.INSTANCE) return true
        return file.name.lowercase().endsWith(XML_SUFFIX)
    }

    private data class EntryContext(
        val project: Project?,
        val editor: Editor?,
        val file: VirtualFile?,
    )

    private data class PreReformatState(
        val original: String,
        val selection: IntRange?,
    )

    private companion object {
        const val XML_SUFFIX = ".xml"
        val logger: Logger = Logger.getInstance(ReformatCodeEntryListener::class.java)
    }
}
