package io.github.shuora.mybatissqlformatter.failure

/**
 * Failure-reporting seam between the formatting pipeline and the platform notification surface
 * (issue #29, ADR-0014).
 *
 * One report carries:
 *  * [fileKey] — a stable per-file key (the production entry uses `VirtualFile.getUrl()`; tests
 *    use any stable string). It identifies the file the degraded Document belongs to; the seam
 *    intentionally holds no `VirtualFile`, Project or PSI type, so pure-JUnit tests can exercise
 *    dedup without a platform fixture.
 *  * [category] — one of the closed [FailureCategory] classes.
 *  * [detail] — one human-readable line locating the cause (throwable class + message when
 *    applicable). It must not carry a stack trace; platform-facing notices show the category
 *    sentence and this detail line only.
 *
 * Implementations own the "same file, same category once" decision: [report] returns `true`
 * when this is the first notice for the `(fileKey, category)` pair, and `false` when the report
 * is suppressed as a repeat. A different category for the same file, or the same category for a
 * different file, is a fresh first notice. Implementations must never throw: a reporting
 * failure degrades to a warn log and must not escape into the IDE ReformatCode flow.
 */
interface FormatFailureReporter {

    /**
     * Records one failure. Returns `true` iff this pair has not been reported before through
     * this reporter instance; `false` when suppressed as a repeat.
     */
    fun report(fileKey: String, category: FailureCategory, detail: String?): Boolean
}
