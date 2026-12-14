package io.github.shuora.mybatissqlformatter.entry

import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.AnActionResult
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.actionSystem.DataContext
import com.intellij.openapi.actionSystem.IdeActions
import com.intellij.openapi.actionSystem.Presentation
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.util.Computable
import com.intellij.psi.PsiDocumentManager
import com.intellij.testFramework.PlatformTestUtil
import io.github.shuora.mybatissqlformatter.MapperXmlFormatter
import io.github.shuora.mybatissqlformatter.failure.FailureCategory
import io.github.shuora.mybatissqlformatter.failure.RecordingFailureReporter
import io.github.shuora.mybatissqlformatter.platform.MybatisPlatformTestBase
import io.github.shuora.mybatissqlformatter.progress.FormatProgress
import io.github.shuora.mybatissqlformatter.selection.FormattingScope
import io.github.shuora.mybatissqlformatter.selection.MapperTopLevelElements
import io.github.shuora.mybatissqlformatter.selection.SelectionResolver
import io.github.shuora.mybatissqlformatter.spike.SpikeUndoAccess
import io.github.shuora.mybatissqlformatter.sql.PureSqlStatementFormatter
import io.github.shuora.mybatissqlformatter.style.SqlCodeStyle
import io.github.shuora.mybatissqlformatter.style.XmlCodeStyle
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue

/**
 * Headless coverage for the issue #50 follow-up that re-anchors a selection after the platform
 * ReformatCode processor has already rewritten the Document.
 *
 * The real entry runs after the platform's own XML layout pass: on a fresh, unformatted mapper the
 * post-action Document text and offsets therefore differ from the pre-action snapshot. Treating that
 * drift as an unrecoverable [FailureCategory.BACKFILL_MISMATCH] left the plugin inactive — the SQL
 * Layer never ran and only platform tag layout survived. The replacement planner now re-locates each
 * selected block in the current Document by its stable ElementKey (`name` + `id`, otherwise unnamed
 * ordinal); only a key that matches neither the current Document nor the formatter output keeps the
 * Document untouched.
 *
 * Only external behavior is asserted: selected block formatting, bytes outside the selection being
 * equal to the platform-rewritten text, undo depth, the reported failure category, and second-pass
 * idempotency (ADR-0004 §3).
 */
class PlatformRewrittenDocumentReanchorPlatformTest : MybatisPlatformTestBase() {

    private class MarkerFormatter : MapperXmlFormatter() {
        var lastScope: FormattingScope? = null
            private set

        override fun format(
            text: String,
            xmlStyle: XmlCodeStyle,
            sqlStyle: SqlCodeStyle,
            sqlStatementFormatter: PureSqlStatementFormatter?,
            progress: FormatProgress,
            scope: FormattingScope,
        ): String {
            lastScope = scope
            if (text.contains(MARKER)) return text
            return text.replace("WHERE id = #{id}", "WHERE id = #{id} $MARKER")
        }
    }

    override fun setUp() {
        super.setUp()
        SpikeUndoAccess.resetHistory(project)
        myFixture.configureByText("UserMapper.xml", ORIGINAL)
    }

    override fun tearDown() {
        SpikeUndoAccess.resetHistory(project)
        super.tearDown()
    }

    fun testPlatformRewroteDocument_selectedBlockReplacedByKey_outsideBytesPreserved_oneUndo_secondPassUnchanged() {
        val document = myFixture.editor.document
        val entry = ReformatCodeEntryListener(MarkerFormatter(), taskRunner = ImmediateFormatTaskRunner())
        val reporter = RecordingFailureReporter()
        val selected = islandRange(ORIGINAL)
        myFixture.editor.selectionModel.setSelection(selected.first, selected.last)

        // Capture the pre-action snapshot exactly as beforeActionPerformed does, then simulate the
        // platform processor rewriting Document indentation/offsets before afterActionPerformed runs.
        entry.beforeActionPerformed(action(), event())
        rewrite(REWRITTEN)
        val rewrittenBaseline = SpikeUndoAccess.stacks(project, document)

        entry.afterActionPerformed(action(), event(), AnActionResult.PERFORMED)
        PlatformTestUtil.dispatchAllEventsInIdeEventQueue()
        commit()

        val afterFirst = document.text
        assertTrue("the selected element is reformed by the plugin", afterFirst.contains(MARKER))

        val rewrittenElement = parse(REWRITTEN).first { it.id == "selectById" }
        val finalElement = parse(afterFirst).first { it.id == "selectById" }
        val rewrittenGap = SelectionResolver.leadingGapStart(REWRITTEN, rewrittenElement.openStart)
        val finalGap = SelectionResolver.leadingGapStart(afterFirst, finalElement.openStart)
        assertEquals(
            "bytes before the selected block must stay equal to the platform-rewritten Document",
            REWRITTEN.substring(0, rewrittenGap),
            afterFirst.substring(0, finalGap),
        )
        assertEquals(
            "bytes after the selected block must stay equal to the platform-rewritten Document",
            REWRITTEN.substring(rewrittenElement.end),
            afterFirst.substring(finalElement.end),
        )
        assertTrue(
            "the unselected insert block keeps its rewritten (unformatted) SQL spacing",
            afterFirst.contains("INSERT  INTO  users  (name)  VALUES (#{name})"),
        )

        val undoAfterFirst = SpikeUndoAccess.stacks(project, document)
        assertTrue(
            "one plugin write command adds at most one undo unit on top of the simulated rewrite",
            undoAfterFirst.first <= rewrittenBaseline.first + 1,
        )

        // Idempotency: re-anchor the selection to the current Document and run a second ReformatCode;
        // the already-formatted selected block plans no replacement and the stamp must stay unchanged.
        val secondRange = statementRange(afterFirst, "selectById")
        myFixture.editor.selectionModel.setSelection(secondRange.first, secondRange.last)
        val stampAfterFirst = document.modificationStamp
        entry.beforeActionPerformed(action(), event())
        entry.afterActionPerformed(action(), event(), AnActionResult.PERFORMED)
        PlatformTestUtil.dispatchAllEventsInIdeEventQueue()
        commit()

        assertEquals("second ReformatCode leaves the Document bytes unchanged", afterFirst, document.text)
        assertEquals(
            "second ReformatCode leaves the modification stamp unchanged",
            stampAfterFirst,
            document.modificationStamp,
        )
        val undoAfterSecond = SpikeUndoAccess.stacks(project, document)
        assertTrue(
            "second ReformatCode adds no more than the conservative headless one-step upper bound",
            undoAfterSecond.first <= undoAfterFirst.first + 1,
        )
    }

    fun testSelectedKeyMissingAfterRewrite_documentUntouched_reportedBackfillMismatch_noWholeFileFallback() {
        val document = myFixture.editor.document
        val reporter = RecordingFailureReporter()
        val entry = ReformatCodeEntryListener(MarkerFormatter(), taskRunner = ImmediateFormatTaskRunner(), failureReporter = reporter)
        val selected = islandRange(ORIGINAL)
        myFixture.editor.selectionModel.setSelection(selected.first, selected.last)

        entry.beforeActionPerformed(action(), event())
        // The post-processor Document renamed/replaced the selected element; its ElementKey no
        // longer exists there. The planner fails closed: no block is spliced and the Document keeps
        // the rewritten bytes instead of falling back to a whole-file replacement.
        val drifted = REWRITTEN.replace("selectById", "selectByIdRenamed")
        rewrite(drifted)
        val baseline = SpikeUndoAccess.stacks(project, document)

        entry.afterActionPerformed(action(), event(), AnActionResult.PERFORMED)
        PlatformTestUtil.dispatchAllEventsInIdeEventQueue()
        commit()

        assertEquals("anchor mismatch must not write any Document byte", drifted, document.text)
        assertTrue(
            "the unanchored re-anchor is reported as a backfill mismatch",
            reporter.reports.any { it.category == FailureCategory.BACKFILL_MISMATCH },
        )
        assertEquals("no write command leaves an undo unit", baseline, SpikeUndoAccess.stacks(project, document))
    }

    // --- Helpers ----------------------------------------------------------------------------

    private fun rewrite(text: String) {
        WriteCommandAction.runWriteCommandAction(project, Computable { myFixture.editor.document.setText(text) })
        commit()
    }

    private fun commit() {
        PsiDocumentManager.getInstance(project).commitDocument(myFixture.editor.document)
    }

    private fun action(): AnAction =
        ActionManager.getInstance().getAction(IdeActions.ACTION_EDITOR_REFORMAT)
            ?: error("ReformatCode action not registered")

    private fun event(): AnActionEvent {
        val dataContext = DataContext { dataId ->
            when (dataId) {
                CommonDataKeys.PROJECT.name -> project
                CommonDataKeys.EDITOR.name -> myFixture.editor
                CommonDataKeys.VIRTUAL_FILE.name -> myFixture.file.virtualFile
                CommonDataKeys.PSI_FILE.name -> myFixture.file
                else -> null
            }
        }
        return AnActionEvent.createFromDataContext("test", Presentation(), dataContext)
    }

    private fun parse(text: String) = MapperTopLevelElements.parse(text)!!

    private fun islandRange(text: String): IntRange {
        val off = text.indexOf("SELECT id, name FROM users")
        check(off >= 0) { "selection island not found" }
        return off..(off + 6)
    }

    private fun statementRange(text: String, id: String): IntRange {
        val element = parse(text).first { it.id == id }
        return element.openStart..element.openEnd - 1
    }

    private companion object {
        const val MARKER = "/*fmt*/"

        val ORIGINAL = """
            <?xml version="1.0" encoding="UTF-8"?>
            <mapper namespace="com.example.Mapper">
                <resultMap id="userResultMap" type="com.example.User">
                    <id property="id" column="id"/>
                </resultMap>

                <select id="selectById" resultType="map">
                    SELECT id, name FROM users WHERE id = #{id}
                </select>

                <insert id="insertUser" parameterType="com.example.User">
                    INSERT  INTO  users  (name)  VALUES (#{name})
                </insert>
            </mapper>
        """.trimIndent()

        // Simulated platform XML layout: indentation and offsets differ, but every selected ElementKey
        // still resolves to the same top-level element.
        val REWRITTEN = """
            <?xml version="1.0" encoding="UTF-8"?>
            <mapper namespace="com.example.Mapper">
              <resultMap id="userResultMap" type="com.example.User">
                <id property="id" column="id"/>
              </resultMap>

              <select id="selectById" resultType="map">
                SELECT id, name FROM users WHERE id = #{id}
              </select>

              <insert id="insertUser" parameterType="com.example.User">
                INSERT  INTO  users  (name)  VALUES (#{name})
              </insert>
            </mapper>
        """.trimIndent()
    }
}
