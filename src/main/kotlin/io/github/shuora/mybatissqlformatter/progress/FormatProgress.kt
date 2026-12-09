package io.github.shuora.mybatissqlformatter.progress

import com.intellij.openapi.progress.ProcessCanceledException

/**
 * Read-only plan-phase progress and cancellation seam for issue #30 (progress, cancel and large-file
 * performance).
 *
 * The pure formatter layers never touch a [com.intellij.openapi.progress.ProgressIndicator] directly;
 * they report phase, fraction and cooperative cancellation through this plain interface so the seam
 * stays IDE-free (ADR-0004 §1) and the platform indicator mapping lives at the entry boundary
 * (`IndicatorFormatProgress`). A checkpoint that cancels throws [ProcessCanceledException], which
 * propagates through the pure layers unchanged; the `FormatSession` catches it as an expected
 * cooperative cancel and leaves the Document and undo stack untouched.
 */
interface FormatProgress {

    /** Throw [ProcessCanceledException] when the user canceled; return normally otherwise. */
    @Throws(ProcessCanceledException::class)
    fun checkCancelled()

    /** Human-readable phase name shown in the background task progress. */
    fun setPhase(name: String)

    /** Report [done] of [total] processing units completed; [total] <= 0 means indeterminate. */
    fun update(done: Int, total: Int)

    companion object {
        /** No-op progress: checkpoints never cancel, phase and fraction are discarded. */
        val NONE: FormatProgress = NoopFormatProgress
    }
}

private object NoopFormatProgress : FormatProgress {
    override fun checkCancelled() = Unit
    override fun setPhase(name: String) = Unit
    override fun update(done: Int, total: Int) = Unit
}
