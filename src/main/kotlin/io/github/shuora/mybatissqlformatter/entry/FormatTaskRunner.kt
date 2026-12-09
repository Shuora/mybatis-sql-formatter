package io.github.shuora.mybatissqlformatter.entry

import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.progress.Task
import com.intellij.openapi.project.Project

/**
 * Boundary seam that runs the read-only planning phase off the EDT (ADR-0008 §3).
 *
 * Production: [BackgroundableFormatTaskRunner] queues a cancellable [Task.Backgroundable]; the
 * plan block runs on a platform background thread and receives the task's [ProgressIndicator],
 * whose cancel button drives cooperative cancellation. Tests inject an immediate or worker-thread
 * runner so checkpoints and cancellation are deterministic in the headless fixture (see
 * `src/test/kotlin/.../entry/FormatTaskRunnersForTests.kt`).
 */
fun interface FormatTaskRunner {
    fun runCancellable(
        project: Project?,
        title: String,
        canBeCanceled: Boolean,
        block: (ProgressIndicator) -> Unit,
    )
}

/** Production runner: a cancellable backgroundable task on the platform background thread pool. */
object BackgroundableFormatTaskRunner : FormatTaskRunner {

    override fun runCancellable(
        project: Project?,
        title: String,
        canBeCanceled: Boolean,
        block: (ProgressIndicator) -> Unit,
    ) {
        object : Task.Backgroundable(project, title, canBeCanceled) {
            override fun run(indicator: ProgressIndicator) {
                block(indicator)
            }
        }.apply { setCancelText(CANCEL_TEXT) }.queue()
    }

    private const val CANCEL_TEXT = "Cancel formatting"
}
