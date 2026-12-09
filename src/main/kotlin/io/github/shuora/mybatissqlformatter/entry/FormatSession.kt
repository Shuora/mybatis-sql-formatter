package io.github.shuora.mybatissqlformatter.entry

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.project.Project
import io.github.shuora.mybatissqlformatter.failure.FailureCategory
import io.github.shuora.mybatissqlformatter.failure.FailureDescriptions
import io.github.shuora.mybatissqlformatter.failure.FormatFailureReporter

/**
 * Two-phase format transaction skeleton (issue #12, ADR-0008).
 *
 * Phase 1 — read-only plan, cancellable: [plan] runs under a [ProgressIndicator] on the runner's
 * thread (background by default) and must not touch the Document. Checkpoints are placed before
 * the plan, after the plan, and immediately before the write is scheduled. The plan returns
 * [Result.Unchanged] or [Result.Changed] carrying the write closure for phase 2.
 *
 * Phase 2 — single write command: the [Result.Changed] closure runs inside one
 * [WriteCommandAction], so one Reformat produces one undo unit regardless of whether the closure
 * replaces the whole Document (whole-file path) or a selected region (the #13 selection path).
 * Unchanged text is reported as [Result.Unchanged] by the caller; the session schedules no command
 * and records no undo point for it.
 *
 * Failure contract:
 *  - [ProcessCanceledException] is normal cooperative cancellation: Document bytes and the undo
 *    stack stay untouched, and no warn log or failure notice is written. Cancellation is not a
 *    failure and never reaches the [FormatFailureReporter].
 *  - any other [Throwable] from the plan is logged at warn, swallowed, and reported once per
 *    `(file, [FailureCategory.INTERNAL_ERROR])` through the optional reporter; the Document is
 *    left untouched and nothing escapes to the platform ReformatCode flow.
 *  - a deferred write failure is logged at warn and reported the same way; the Document is left
 *    untouched.
 *
 * Invariant enforced by shape (spike #8 §4, case 2d): no Document write happens inside the
 * cancellable progress section. The write closure runs only after the post-plan checkpoint has
 * passed, in a separate EDT write command.
 */
class FormatSession(
    private val project: Project?,
    private val runner: FormatTaskRunner = BackgroundableFormatTaskRunner,
    private val fileKey: String? = null,
    private val failureReporter: FormatFailureReporter? = null,
) {

    sealed interface Result {
        /** The formatting produced no change: no command, no undo point. */
        object Unchanged : Result

        /**
         * [write] applies the formatting result inside the session's single write command. It
         * must touch the Document only through this closure; it must not open another command or
         * run on the plan thread.
         */
        data class Changed(val write: () -> Unit) : Result
    }

    fun run(plan: (ProgressIndicator) -> Result) {
        runner.runCancellable(project, TASK_TITLE, true) { indicator ->
            try {
                checkpoint(indicator)
                val result = plan(indicator)
                checkpoint(indicator)
                when (result) {
                    Result.Unchanged -> Unit
                    is Result.Changed -> scheduleWrite(result.write)
                }
            } catch (pce: ProcessCanceledException) {
                // Cooperative cancellation: leave Document and undo stack alone. Cancellation is
                // an expected user action, not a failure: no warn log and no failure notice.
            } catch (t: Throwable) {
                logger.warn("Mybatis SQL Formatter: format session failed; Document left untouched", t)
                reportInternalFailure(t)
            }
        }
    }

    private fun checkpoint(indicator: ProgressIndicator) {
        ProgressManager.checkCanceled()
        indicator.checkCanceled()
    }

    private fun scheduleWrite(write: () -> Unit) {
        // Defer to the EDT: the plan runs on a background thread, and the platform forbids write
        // commands during fireAfterActionPerformed anyway (ADR-0007 §4). The write closure was
        // built against the text captured at action time; no live Document state is read here.
        ApplicationManager.getApplication().invokeLater {
            try {
                WriteCommandAction.runWriteCommandAction(project, COMMAND_NAME, null, Runnable {
                    write()
                })
            } catch (t: Throwable) {
                logger.warn("Mybatis SQL Formatter: deferred Document write failed; Document left untouched", t)
                reportInternalFailure(t)
            }
        }
    }

    /**
     * Reports an unexpected session-level failure as [FailureCategory.INTERNAL_ERROR]. Layer
     * degradations (unavailable SQL, backfill mismatch, ...) never reach here: they keep the
     * original text inside their own layer and record their own category on the bound sink.
     */
    private fun reportInternalFailure(t: Throwable) {
        val key = fileKey ?: return
        failureReporter?.report(key, FailureCategory.INTERNAL_ERROR, FailureDescriptions.describe(t))
    }

    private companion object {
        const val TASK_TITLE = "Formatting MyBatis Mapper XML"
        const val COMMAND_NAME = "Format Mapper XML"
        val logger: Logger = Logger.getInstance(FormatSession::class.java)
    }
}
