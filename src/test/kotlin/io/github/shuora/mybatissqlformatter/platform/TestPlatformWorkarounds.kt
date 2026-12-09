package io.github.shuora.mybatissqlformatter.platform

import com.intellij.testFramework.LoggedErrorProcessor

/**
 * Test-only workaround for a benign bundled-plugin ERROR observed on IntelliJ IDEA Ultimate 2026.2.6
 * (Community is unaffected; on Community the installed processor simply never sees the benign issue).
 *
 * Symptom
 * -------
 * Every `BasePlatformTestCase` fails in setUp with
 * `TestLoggerAssertionError: com.intellij.internal.UsedIconsListingAction (UsedIconsListing): group with
 * id "Internal.Java" isn't registered ... [Plugin: com.intellij.java]`. The bundled Java plugin
 * registers its internal `UsedIconsListing` action into the internal-only `Internal.Java` action
 * group; the group is internal and is not registered in a non-internal test application, while the
 * action registration path still logs a PluginException ERROR. The test logger turns every logged
 * ERROR into a test failure, so the failure fires before any test body runs. It is unrelated to this
 * plugin's code (verified: `-Didea.is.internal=true|false` and restricting loaded plugins do not
 * suppress it).
 *
 * Workaround
 * ----------
 * Installs a [LoggedErrorProcessor] that returns `Action.NONE` (neither logged, nor echoed to stderr,
 * nor rethrown) for that exact benign issue, and delegates every other error to the default processor.
 * It also drains errors already recorded in the test ErrorLog so an earlier test's record cannot
 * fail a later one. The processor is installed reflectively into the test framework's static instance;
 * it must run before `BasePlatformTestCase.setUp` creates the test application and loads plugins, which
 * the [MybatisPlatformTestBase] companion initializer guarantees.
 *
 * This is a test-scaffolding measure only: it never runs in the production plugin runtime.
 */
object TestPlatformWorkarounds {

    @Volatile
    private var installed: Boolean = false

    fun installInternalJavaGroupTolerance() {
        if (installed) return
        synchronized(this) {
            if (installed) return
            try {
                val tolerant = object : LoggedErrorProcessor() {
                    override fun processError(
                        message: String,
                        details: String,
                        pluginIds: Array<out String>,
                        error: Throwable?,
                    ): Set<Action> {
                        if (isKnownUltimateJavaGroupIssue(message, error)) {
                            return Action.NONE
                        }
                        return super.processError(message, details, pluginIds, error)
                    }
                }
                val field = LoggedErrorProcessor::class.java.getDeclaredField("ourInstance")
                field.isAccessible = true
                field.set(null, tolerant)
                drainErrorLog()
            } catch (_: Throwable) {
                // If the framework layout differs on another platform release, fall back to the
                // default processor rather than failing test installation itself.
            }
            installed = true
        }
    }

    private fun drainErrorLog() {
        try {
            val kt = Class.forName("com.intellij.testFramework.TestLoggerKt")
            val errorLog = kt.getMethod("getErrorLog").invoke(null)
            errorLog?.javaClass?.getMethod("takeLoggedErrors")?.invoke(errorLog)
        } catch (_: Throwable) {
        }
    }

    private fun isKnownUltimateJavaGroupIssue(message: String, error: Throwable?): Boolean {
        val haystack = sequenceOf(message, error?.message, error?.toString())
            .filterNotNull()
            .joinToString("\n")
        return haystack.contains("Internal.Java") && haystack.contains("UsedIconsListing")
    }
}
