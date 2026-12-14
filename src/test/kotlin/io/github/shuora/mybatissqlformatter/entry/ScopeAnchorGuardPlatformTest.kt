package io.github.shuora.mybatissqlformatter.entry

import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.AnActionResult
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.actionSystem.DataContext
import com.intellij.openapi.actionSystem.IdeActions
import com.intellij.openapi.actionSystem.Presentation
import com.intellij.psi.PsiDocumentManager
import com.intellij.testFramework.PlatformTestUtil
import io.github.shuora.mybatissqlformatter.MapperXmlFormatter
import io.github.shuora.mybatissqlformatter.failure.FailureCategory
import io.github.shuora.mybatissqlformatter.failure.RecordingFailureReporter
import io.github.shuora.mybatissqlformatter.platform.MybatisPlatformTestBase
import io.github.shuora.mybatissqlformatter.selection.FormattingScope
import io.github.shuora.mybatissqlformatter.spike.SpikeUndoAccess
import io.github.shuora.mybatissqlformatter.sql.PureSqlStatementFormatter
import io.github.shuora.mybatissqlformatter.style.SqlCodeStyle
import io.github.shuora.mybatissqlformatter.style.XmlCodeStyle
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue

/**
 * Headless entry coverage for issue #50's anchor guard: when a `Regions` scope cannot be anchored
 * onto a replacement plan, the entry leaves the Document untouched and reports
 * [FailureCategory.BACKFILL_MISMATCH]. The pre-#50 fallback replaced the whole Document in that
 * case, which rewrote bytes outside the selection; that fallback is removed by this ticket.
 *
 * Only external behavior is asserted: Document bytes, undo stack depth, the reported failure
 * category, and the scope handed to the formatter (ADR-0004 §3).
 */
class ScopeAnchorGuardPlatformTest : MybatisPlatformTestBase() {

    private class ScopeCapturingFormatter : MapperXmlFormatter() {
        var lastScope: FormattingScope? = null
            private set

        override fun format(
            text: String,
            xmlStyle: XmlCodeStyle,
            sqlStyle: SqlCodeStyle,
            sqlStatementFormatter: PureSqlStatementFormatter?,
            progress: io.github.shuora.mybatissqlformatter.progress.FormatProgress,
            scope: FormattingScope,
        ): String {
            lastScope = scope
            // Drop the selected element's id so the region replacement plan cannot match it back.
            return text.replace("selectById", "selectByIdRenamed")
        }
    }

    override fun setUp() {
        super.setUp()
        SpikeUndoAccess.resetHistory(project)
        myFixture.configureByText("UserMapper.xml", MAPPER)
    }

    override fun tearDown() {
        SpikeUndoAccess.resetHistory(project)
        super.tearDown()
    }

    fun testRegionsPlanUnanchored_documentUntouched_reportedBackfillMismatch_noWholeFileFallback() {
        val original = myFixture.editor.document.text
        val baseline = SpikeUndoAccess.stacks(project, myFixture.editor.document)
        val reporter = RecordingFailureReporter()
        val formatter = ScopeCapturingFormatter()
        val entry = ReformatCodeEntryListener(formatter, taskRunner = ImmediateFormatTaskRunner(), failureReporter = reporter)

        val island = original.indexOf("SELECT id, name FROM users")
        myFixture.editor.selectionModel.setSelection(island, island + 6)

        dispatch(entry)
        PlatformTestUtil.dispatchAllEventsInIdeEventQueue()
        PsiDocumentManager.getInstance(project).commitDocument(myFixture.editor.document)

        assertEquals("anchor mismatch must not write any Document byte", original, myFixture.editor.document.text)
        assertEquals("scope is resolved before the formatter and handed to it", FormattingScope.Regions::class.java, formatter.lastScope?.javaClass)
        assertTrue("the unanchored plan is reported as a backfill mismatch", reporter.reports.any { it.category == FailureCategory.BACKFILL_MISMATCH })
        assertEquals("no write command leaves an undo unit", baseline, SpikeUndoAccess.stacks(project, myFixture.editor.document))
    }

    private fun dispatch(entry: ReformatCodeEntryListener) {
        val action: AnAction = ActionManager.getInstance().getAction(IdeActions.ACTION_EDITOR_REFORMAT)
            ?: error("ReformatCode action not registered")
        val dataContext = DataContext { dataId ->
            when (dataId) {
                CommonDataKeys.PROJECT.name -> project
                CommonDataKeys.EDITOR.name -> myFixture.editor
                CommonDataKeys.VIRTUAL_FILE.name -> myFixture.file.virtualFile
                CommonDataKeys.PSI_FILE.name -> myFixture.file
                else -> null
            }
        }
        val event = AnActionEvent.createFromDataContext("test", Presentation(), dataContext)
        entry.afterActionPerformed(action, event, AnActionResult.PERFORMED)
    }

    private companion object {
        val MAPPER = """
            <?xml version="1.0" encoding="UTF-8"?>
            <mapper namespace="com.example.Mapper">
                <select id="selectById" resultType="map">
                    SELECT id, name FROM users WHERE id = #{id}
                </select>
            </mapper>
        """.trimIndent()
    }
}
