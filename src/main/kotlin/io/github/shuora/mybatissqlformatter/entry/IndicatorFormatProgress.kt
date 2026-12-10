package io.github.shuora.mybatissqlformatter.entry

import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.progress.ProgressManager
import io.github.shuora.mybatissqlformatter.progress.FormatProgress

/**
 * [FormatProgress] backed by the platform [ProgressIndicator] handed to the backgroundable format
 * task (issue #30). Cancellation checks both the manager's current indicator and the task indicator,
 * matching the checkpoint arrangement in `FormatSession` and spike #8 §4: `ProgressManager.checkCanceled()`
 * follows the indicator bound to the current `runProcess`, while the explicit task indicator is the
 * cancel button's own state.
 */
class IndicatorFormatProgress(
    private val indicator: ProgressIndicator,
) : FormatProgress {

    override fun checkCancelled() {
        ProgressManager.checkCanceled()
        indicator.checkCanceled()
    }

    override fun setPhase(name: String) {
        indicator.text = name
    }

    override fun update(done: Int, total: Int) {
        if (total > 0) {
            // Issue #41: the backgroundable task indicator starts indeterminate; a fraction write
            // in that state violates the progress contract (the platform logs an
            // IllegalStateException attachment, see docs/research/evidence/mbc-gui-e2e/
            // idea-log-excerpt.txt lines 94-104, trace IndicatorFormatProgress.update:29). Transition
            // to determinate on the first fraction report, before writing the fraction. Cancellation
            // checkpoints stay owned by FormatSession / checkCancelled, phase reporting by setPhase;
            // neither changes here.
            if (indicator.isIndeterminate) {
                indicator.setIndeterminate(false)
            }
            indicator.fraction = done.toDouble() / total
            indicator.text2 = "$done / $total"
        }
    }
}
