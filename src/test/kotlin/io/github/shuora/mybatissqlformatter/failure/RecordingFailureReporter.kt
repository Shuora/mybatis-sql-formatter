package io.github.shuora.mybatissqlformatter.failure

/**
 * Recording [FormatFailureReporter] for tests: stores every forwarded report and returns `true`
 * as a first notice. It performs no dedup itself; wrap it in a [DedupingFailureReporter] when the
 * test pins the "same file, same category once" behavior.
 */
class RecordingFailureReporter : FormatFailureReporter {

    data class Report(
        val fileKey: String,
        val category: FailureCategory,
        val detail: String?,
    )

    private val lock = Any()
    private val stored = mutableListOf<Report>()

    val reports: List<Report>
        get() = synchronized(lock) { stored.toList() }

    val reportCount: Int
        get() = reports.size

    fun reportsFor(fileKey: String): List<Report> =
        reports.filter { it.fileKey == fileKey }

    override fun report(fileKey: String, category: FailureCategory, detail: String?): Boolean {
        synchronized(lock) { stored += Report(fileKey, category, detail) }
        return true
    }
}
