package io.github.shuora.mybatissqlformatter.failure

import com.intellij.notification.Notification
import com.intellij.notification.NotificationType
import com.intellij.openapi.diagnostic.Logger

/**
 * Production [FormatFailureReporter] backed by the platform notification surface
 * (issue #29, ADR-0014). This is the only class in the failure seam that links a platform
 * notification type; the seam above it stays IDE-free so pure-JUnit tests can exercise dedup
 * with a recording fake.
 *
 * The notice carries one human sentence locating the failure class and one detail line
 * (`throwable class: message` when applicable). It never carries a stack trace: the warn log
 * keeps the full throwable; the balloon keeps the decidable cause.
 *
 * Defensive contract: any failure to look up or show the platform notice is caught, logged at
 * warn and reported as `false` (repeat-suppressed) instead of escaping into the ReformatCode
 * flow. The degraded Document behavior is unaffected: formatting already returned the original
 * text before this reporter is called.
 *
 * Dedup is deliberately *not* implemented here: [DefaultFormatFailureReporter] wraps this object
 * in a [DedupingFailureReporter], so the same failure class for the same file reaches the
 * platform notification at most once.
 */
internal object PlatformNotificationFailureReporter : FormatFailureReporter {

    private const val PLUGIN_GROUP_ID = "io.github.shuora.mybatissqlformatter"
    private const val NOTIFICATION_TITLE = "MyBatis SQL Formatter"

    private val logger: Logger = Logger.getInstance(PlatformNotificationFailureReporter::class.java)

    override fun report(fileKey: String, category: FailureCategory, detail: String?): Boolean {
        return try {
            val content = buildString {
                append(sentence(category))
                if (!detail.isNullOrBlank()) {
                    append("<br/>")
                    append(escape(detail.trim()))
                }
            }
            val notification = Notification(
                PLUGIN_GROUP_ID,
                NOTIFICATION_TITLE,
                content,
                NotificationType.WARNING,
            )
            notification.notify(null)
            true
        } catch (t: Throwable) {
            logger.warn("Mybatis SQL Formatter: failure notice could not be shown; document already left untouched", t)
            false
        }
    }

    private fun sentence(category: FailureCategory): String = when (category) {
        FailureCategory.SQL_UNAVAILABLE ->
            "SQL formatting is unavailable in this IDE; the SQL island was left unchanged."
        FailureCategory.SQL_PARSE_FAILED ->
            "The SQL island could not be reformatted; it was left unchanged."
        FailureCategory.BACKFILL_MISMATCH ->
            "The formatted fragment could not be anchored back onto the original; the original was kept."
        FailureCategory.ENTITY_GUARD_FAILED ->
            "The SQL island could not be prepared for entity anchoring; it was left unchanged."
        FailureCategory.XML_FRAGMENT_FAILED ->
            "The mapper XML fragment could not be formatted; the original was kept."
        FailureCategory.MALFORMED_DOCUMENT ->
            "The mapper XML did not expose a valid formatting region; the original was kept."
        FailureCategory.DEFERRED_CONTENT ->
            "The statement contains unsupported deferred dynamic content (e.g. <bind>); it was left unchanged."
        FailureCategory.INTERNAL_ERROR ->
            "The formatter hit an unexpected internal error; the document was left untouched."
    }

    private fun escape(raw: String): String =
        raw.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
}

/**
 * Application-lifetime production binding: process-local dedup over the platform notification
 * reporter. The ReformatCode entry holds this singleton as its default; tests inject a
 * [DedupingFailureReporter] wrapping a recording fake, or the recording fake directly.
 */
object DefaultFormatFailureReporter : FormatFailureReporter {
    private val delegate = DedupingFailureReporter(PlatformNotificationFailureReporter)

    override fun report(fileKey: String, category: FailureCategory, detail: String?): Boolean =
        delegate.report(fileKey, category, detail)
}
