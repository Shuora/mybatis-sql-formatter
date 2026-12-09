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
            indicator.fraction = done.toDouble() / total
            indicator.text2 = "$done / $total"
        }
    }
}
