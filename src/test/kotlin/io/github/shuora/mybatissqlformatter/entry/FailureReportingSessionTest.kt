package io.github.shuora.mybatissqlformatter.entry

import com.intellij.openapi.editor.Document
import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.psi.PsiDocumentManager
import com.intellij.testFramework.PlatformTestUtil
import io.github.shuora.mybatissqlformatter.failure.DedupingFailureReporter
import io.github.shuora.mybatissqlformatter.failure.FailureCategory
import io.github.shuora.mybatissqlformatter.failure.RecordingFailureReporter
import io.github.shuora.mybatissqlformatter.platform.MybatisPlatformTestBase
import io.github.shuora.mybatissqlformatter.spike.SpikeUndoAccess
import io.github.shuora.mybatissqlformatter.sql.PureSqlStatementFormatter
import io.github.shuora.mybatissqlformatter.style.SqlCodeStyle
import io.github.shuora.mybatissqlformatter.style.XmlCodeStyle
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue

/**
 * Headless platform tests for the issue #29 failure-notice contract on the transaction boundary:
 *
 *  * cancellation is not a failure: the reporter is never called and the Document/undo stack are
 *    untouched;
 *  * an unexpected plan throw is reported once per `(file, INTERNAL_ERROR)`, swallowed, and never
 *    escapes to the ReformatCode flow;
 *  * a deferred write failure is reported the same way;
 *  * the repeat of the same `(file, category)` through the deduping reporter is suppressed.
 *
 * Layer degradations (SQL unavailable, parse failure, backfill mismatch, XML fragment failure,
 * malformed document) are pinned by the pure-JUnit sink tests; this file pins the session boundary
 * and the cancellation distinction.
 */
class FailureReportingSessionTest : MybatisPlatformTestBase() {

    private lateinit var doc: Document
    private lateinit var original: String
    private lateinit var fileKey: String

    override fun setUp() {
        super.setUp()
        SpikeUndoAccess.resetHistory(myFixture.project)
        myFixture.configureByText("UserMapper.xml", MAPPER_XML)
        doc = myFixture.editor.document
        original = doc.text
        fileKey = myFixture.file.virtualFile.url
    }

    override fun tearDown() {
        SpikeUndoAccess.resetHistory(myFixture.project)
        super.tearDown()
    }

    private fun drain() {
        PlatformTestUtil.dispatchAllEventsInIdeEventQueue()
    }

    private fun commit() {
        PsiDocumentManager.getInstance(myFixture.project).commitDocument(doc)
    }

    /** Cancellation before the plan: no failure notice, no warn-driven report, Document untouched. */
    fun testCanceledBeforePlan_reporterIsNotCalled() {
        val recording = RecordingFailureReporter()
        val runner = ImmediateFormatTaskRunner()
        runner.indicator.cancel()

        FormatSession(myFixture.project, runner, fileKey, recording).run {
            FormatSession.Result.Unchanged
        }
        drain()
        commit()

        assertTrue("cancellation must not reach the failure reporter", recording.reports.isEmpty())
        assertEquals(original, doc.text)
    }

    /** Plan throw: one INTERNAL_ERROR notice for this file, exception swallowed, Document untouched. */
    fun testPlanThrows_reportsInternalErrorOnce_andDoesNotEscape() {
        val recording = RecordingFailureReporter()
        val reporter = DedupingFailureReporter(recording)

        try {
            FormatSession(myFixture.project, ImmediateFormatTaskRunner(), fileKey, reporter).run {
                throw RuntimeException("boom from plan")
            }
        } catch (t: Throwable) {
            fail("format session must swallow plan failure, but escaped: $t")
        }
        drain()
        commit()

        assertEquals(original, doc.text)
        assertEquals("one internal-error notice for the file", 1, recording.reportCount)
        val report = recording.reports.single()
        assertEquals(fileKey, report.fileKey)
        assertEquals(FailureCategory.INTERNAL_ERROR, report.category)
        assertTrue("detail carries throwable class and message, no stack", report.detail!!.startsWith("java.lang.RuntimeException: boom from plan"))
    }

    /** Second session failing the same way on the same file: repeat notice is suppressed. */
    fun testSecondPlanThrows_sameFileAndCategory_reportSuppressed() {
        val recording = RecordingFailureReporter()
        val reporter = DedupingFailureReporter(recording)

        repeat(2) {
            FormatSession(myFixture.project, ImmediateFormatTaskRunner(), fileKey, reporter).run {
                throw RuntimeException("boom from plan")
            }
        }
        drain()
        commit()

        assertEquals(original, doc.text)
        assertEquals("same file + same category reaches the delegate once", 1, recording.reportCount)
    }

    /** A throwable thrown by the deferred write closure is still a reported internal failure. */
    fun testDeferredWriteThrows_reportsInternalError() {
        val recording = RecordingFailureReporter()
        val reporter = DedupingFailureReporter(recording)

        FormatSession(myFixture.project, ImmediateFormatTaskRunner(), fileKey, reporter).run {
            FormatSession.Result.Changed { throw RuntimeException("boom from deferred write") }
        }
        drain()
        commit()

        assertEquals(original, doc.text)
        assertEquals(1, recording.reportCount)
        assertEquals(FailureCategory.INTERNAL_ERROR, recording.reports.single().category)
    }

    /**
     * Entry-level wiring: the file key reaches the session reporter from the entry, and a throwing
     * formatter surfaces as one INTERNAL_ERROR notice without escaping the entry.
     */
    fun testEntryThrowsFormatter_reportsInternalError_withEntryFileKey() {
        val recording = RecordingFailureReporter()
        val broken = object : io.github.shuora.mybatissqlformatter.MapperXmlFormatter() {
            override fun format(
                text: String,
                xmlStyle: XmlCodeStyle,
                sqlStyle: SqlCodeStyle,
                sqlStatementFormatter: PureSqlStatementFormatter?,
                progress: io.github.shuora.mybatissqlformatter.progress.FormatProgress,
                scope: io.github.shuora.mybatissqlformatter.selection.FormattingScope,
            ): String = throw RuntimeException("boom from formatter")
        }
        val entry = ReformatCodeEntryListener(broken, taskRunner = ImmediateFormatTaskRunner(), failureReporter = recording)

        try {
            val action = com.intellij.openapi.actionSystem.ActionManager.getInstance()
                .getAction(com.intellij.openapi.actionSystem.IdeActions.ACTION_EDITOR_REFORMAT)
                ?: error("ReformatCode action not registered")
            val dataContext = com.intellij.openapi.actionSystem.DataContext { dataId ->
                when (dataId) {
                    com.intellij.openapi.actionSystem.CommonDataKeys.PROJECT.name -> myFixture.project
                    com.intellij.openapi.actionSystem.CommonDataKeys.EDITOR.name -> myFixture.editor
                    com.intellij.openapi.actionSystem.CommonDataKeys.VIRTUAL_FILE.name -> myFixture.file.virtualFile
                    com.intellij.openapi.actionSystem.CommonDataKeys.PSI_FILE.name -> myFixture.file
                    else -> null
                }
            }
            val event = com.intellij.openapi.actionSystem.AnActionEvent.createFromDataContext(
                "test", com.intellij.openapi.actionSystem.Presentation(), dataContext,
            )
            entry.afterActionPerformed(action, event, com.intellij.openapi.actionSystem.AnActionResult.PERFORMED)
        } catch (t: Throwable) {
            fail("entry must swallow formatter failure, but escaped: $t")
        }
        drain()
        commit()

        assertEquals(original, doc.text)
        assertEquals(1, recording.reportCount)
        assertEquals(fileKey, recording.reports.single().fileKey)
        assertEquals(FailureCategory.INTERNAL_ERROR, recording.reports.single().category)
    }

    private companion object {
        private val MAPPER_XML = """
            <?xml version="1.0" encoding="UTF-8"?>
            <mapper namespace="com.example.UserMapper">
                <select id="selectById" resultType="com.example.User">
                    SELECT id, name
                    FROM users
                    WHERE id = #{id}
                </select>
            </mapper>
        """.trimIndent()
    }
}
