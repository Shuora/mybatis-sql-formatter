package io.github.shuora.mybatissqlformatter.failure

import java.util.concurrent.ConcurrentHashMap

/**
 * Process-local dedup wrapper over a [FormatFailureReporter] (issue #29, ADR-0014).
 *
 * The pair `(fileKey, category)` is forwarded to [delegate] at most once per reporter instance;
 * every later report for the same pair is suppressed and returns `false`. A different category
 * for the same file, or the same category for another file, is forwarded as a fresh first notice.
 *
 * ### Lifecycle of the dedup state
 *
 * State is held in memory only, inside this reporter instance: it is never persisted to disk or
 * to the plugin's configuration, and it does not survive an IDE restart or a plugin reload. The
 * production binding keeps one instance for the application lifetime, so a repeat degradation
 * for the same file and reason is noticed once per IDE session; closing and reopening the file,
 * or running Reformat Code a second time in the same session, does not repeat the notice. There
 * is no per-project eviction: a transient file key (a synthetic or detached document has no
 * URL) never reaches this wrapper because the reporting entry key is a real `VirtualFile` URL.
 *
 * [clear] exists solely to reset state between headless tests; production code never calls it.
 *
 * The wrapper is thread-safe: the format plan runs on a background thread and several islands
 * can degrade in one run, but the `(fileKey, category)` set is shared through a concurrent set.
 */
class DedupingFailureReporter(
    private val delegate: FormatFailureReporter? = null,
) : FormatFailureReporter {

    private val seen = ConcurrentHashMap.newKeySet<Key>()

    override fun report(fileKey: String, category: FailureCategory, detail: String?): Boolean {
        val firstTime = seen.add(Key(fileKey, category))
        if (firstTime) {
            delegate?.report(fileKey, category, detail)
        }
        return firstTime
    }

    /** Resets the dedup set. Test-only; production keeps the instance-level lifetime above. */
    fun clear() {
        seen.clear()
    }

    private data class Key(
        val fileKey: String,
        val category: FailureCategory,
    )
}
