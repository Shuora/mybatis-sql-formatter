package io.github.shuora.mybatissqlformatter.failure

/**
 * Callback seam used by the IDE-free formatting layers to record a detected failure without
 * knowing the current [VirtualFile][com.intellij.openapi.vfs.VirtualFile] or any platform
 * notification API (issue #29, ADR-0014, ADR-0004 test-seam contract).
 *
 * The boundary layer binds one sink per format run: it resolves the file key and forwards the
 * category and detail to a [FormatFailureReporter]. A sink call is raw — it does not dedup,
 * does not touch the notification surface and must never throw; dedup and platform reporting
 * live in the reporter above it. Layers keep their existing failure semantics untouched: a
 * sink record accompanies a degradation that already returned the original text, it never
 * changes what the layer returns.
 */
fun interface FailureSink {

    /** Records one layer-level failure. [detail] is a one-line, decidable explanation; no stack. */
    fun onFailure(category: FailureCategory, detail: String?)

    companion object {
        /** Disabled sink used when no reporter is bound (pure seams, disabled collaborators, tests). */
        @JvmField
        val NONE: FailureSink = FailureSink { _, _ -> }
    }
}
