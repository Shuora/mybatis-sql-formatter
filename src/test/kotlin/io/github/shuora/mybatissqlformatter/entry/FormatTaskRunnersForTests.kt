package io.github.shuora.mybatissqlformatter.entry

import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.progress.util.ProgressIndicatorBase
import com.intellij.openapi.project.Project
import org.junit.Assert.assertFalse

/**
 * Test-only [FormatTaskRunner] implementations (ADR-0008 §"Test seam").
 *
 * The production runner queues a cancellable `Task.Backgroundable` on a platform background
 * thread; the headless fixture cannot wait for that task or reach its indicator deterministically.
 * These runners run the plan block under an explicit [ProgressIndicator], wrapped in
 * [ProgressManager.runProcess] so `ProgressManager.checkCanceled()` checks that indicator (the
 * same arrangement spike #8 used in `CancelSemanticsSpikeTest`).
 */

/** Runs the plan block synchronously on the calling thread under a fresh indicator. */
class ImmediateFormatTaskRunner : FormatTaskRunner {
    val indicator: ProgressIndicatorBase = ProgressIndicatorBase()

    override fun runCancellable(
        project: Project?,
        title: String,
        canBeCanceled: Boolean,
        block: (ProgressIndicator) -> Unit,
    ) {
        ProgressManager.getInstance().runProcess({ block(indicator) }, indicator)
    }
}

/**
 * Runs the plan block on a dedicated worker thread, so a test can cancel the indicator after a
 * known checkpoint and observe cooperative cancellation without racing the (very short) plan.
 */
class WorkerThreadFormatTaskRunner : FormatTaskRunner {
    @Volatile
    var worker: Thread? = null

    @Volatile
    var indicator: ProgressIndicatorBase? = null

    override fun runCancellable(
        project: Project?,
        title: String,
        canBeCanceled: Boolean,
        block: (ProgressIndicator) -> Unit,
    ) {
        val ind = ProgressIndicatorBase()
        indicator = ind
        worker = Thread(
            { ProgressManager.getInstance().runProcess({ block(ind) }, ind) },
            "msf-format-session-test-worker",
        ).also { it.start() }
    }

    fun joinWorker(timeoutMs: Long = 10_000L) {
        val w = worker ?: error("worker thread was never started")
        w.join(timeoutMs)
        assertFalse("format session worker did not finish within ${timeoutMs}ms", w.isAlive)
    }
}
