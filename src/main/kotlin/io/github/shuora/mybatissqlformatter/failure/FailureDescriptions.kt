package io.github.shuora.mybatissqlformatter.failure

/** Shared one-line throwable description used on every failure point. */
internal object FailureDescriptions {

    /**
     * `throwable class: message`, never the stack trace. The class name and message are enough to
     * decide the cause; the stack belongs in the warn log, not in a user notice.
     */
    fun describe(t: Throwable): String =
        "${t.javaClass.name}: ${t.message ?: "(no message)"}"
}
