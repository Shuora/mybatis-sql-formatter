package io.github.shuora.mybatissqlformatter.entry

import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.AnActionResult
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.actionSystem.DataContext
import com.intellij.openapi.actionSystem.IdeActions
import com.intellij.openapi.actionSystem.Presentation
import com.intellij.openapi.actionSystem.ex.AnActionListener
import com.intellij.openapi.application.ApplicationManager
import com.intellij.psi.PsiDocumentManager
import com.intellij.testFramework.PlatformTestUtil
import io.github.shuora.mybatissqlformatter.MapperXmlFormatter
import io.github.shuora.mybatissqlformatter.platform.MybatisPlatformTestBase
import io.github.shuora.mybatissqlformatter.progress.FormatProgress
import io.github.shuora.mybatissqlformatter.selection.FormattingScope
import io.github.shuora.mybatissqlformatter.sql.PureSqlStatementFormatter
import io.github.shuora.mybatissqlformatter.spike.SpikeUndoAccess
import io.github.shuora.mybatissqlformatter.style.SqlCodeStyle
import io.github.shuora.mybatissqlformatter.style.XmlCodeStyle

/**
 * Headless integration tests for the ReformatCode entry point (issue #10, ADR-0007), wired to the
 * two-phase transaction skeleton added by issue #12 (ADR-0008).
 *
 * The production formatter is still passthrough, so to observe that the entry was reached the
 * tests inject a recording fake [MapperXmlFormatter] that transforms the text and counts
 * invocations. The entry under test is subscribed to the real [AnActionListener.TOPIC] bus, the
 * same channel the production registration uses. The transaction runner is injected as a test
 * seam: production queues a cancellable backgroundable task; tests run the plan on the calling
 * thread under an explicit indicator.
 *
 * Only external behavior is asserted: formatter call count, the resulting Document text, undo
 * stack depths, and the style snapshots handed to the formatter. PSI structure, undo internals and
 * platform formatter output are out of scope. Per the test seam (ADR-0004 §3), assertions read the
 * Document, not the PSI file: a write command does not refresh the cached PSI synchronously in the
 * headless fixture.
 */
class ReformatCodeEntryListenerTest : MybatisPlatformTestBase() {

    private class RecordingFormatter(
        private val transform: (String) -> String,
    ) : MapperXmlFormatter() {
        var calls: Int = 0
            private set
        var lastInput: String? = null
            private set
        var lastXmlStyle: XmlCodeStyle? = null
            private set
        var lastSqlStyle: SqlCodeStyle? = null
            private set

        override fun format(
            text: String,
            xmlStyle: XmlCodeStyle,
            sqlStyle: SqlCodeStyle,
            sqlStatementFormatter: PureSqlStatementFormatter?,
        ): String {
            calls++
            lastInput = text
            lastXmlStyle = xmlStyle
            lastSqlStyle = sqlStyle
            return transform(text)
        }

        override fun format(
            text: String,
            xmlStyle: XmlCodeStyle,
            sqlStyle: SqlCodeStyle,
            sqlStatementFormatter: PureSqlStatementFormatter?,
            progress: FormatProgress,
            scope: FormattingScope,
        ): String = format(text, xmlStyle, sqlStyle, sqlStatementFormatter)
    }

    private lateinit var formatter: RecordingFormatter
    private lateinit var runner: ImmediateFormatTaskRunner
    private lateinit var entry: ReformatCodeEntryListener

    override fun setUp() {
        super.setUp()
        SpikeUndoAccess.resetHistory(myFixture.project)
        formatter = RecordingFormatter { original -> "$PREFIX\n$original" }
        runner = ImmediateFormatTaskRunner()
        entry = ReformatCodeEntryListener(formatter, taskRunner = runner)
        ApplicationManager.getApplication().messageBus
            .connect(testRootDisposable)
            .subscribe(AnActionListener.TOPIC, entry)
    }

    override fun tearDown() {
        SpikeUndoAccess.resetHistory(myFixture.project)
        super.tearDown()
    }

    private fun performReformat() {
        myFixture.performEditorAction(IdeActions.ACTION_EDITOR_REFORMAT)
        // The entry defers its Document write to the next EDT cycle; drain queued events so the
        // write has run before assertions read the Document.
        PlatformTestUtil.dispatchAllEventsInIdeEventQueue()
    }

    private fun documentText(): String = myFixture.editor.document.text

    private fun stacks(): Pair<Int, Int> = SpikeUndoAccess.stacks(myFixture.project, myFixture.editor.document)

    private fun commit() {
        PsiDocumentManager.getInstance(myFixture.project).commitDocument(myFixture.editor.document)
    }

    /**
     * Dispatches the production entry against the fixture's current file through a real
     * ReformatCode action, without invoking the action itself. This keeps the platform formatter's
     * own Document changes out of the no-op assertions: the test observes only what this entry
     * did to the Document.
     */
    private fun dispatch(entryUnderTest: ReformatCodeEntryListener = entry) {
        val action = ActionManager.getInstance().getAction(IdeActions.ACTION_EDITOR_REFORMAT)
            ?: error("ReformatCode action not registered")
        val dataContext = DataContext { dataId ->
            when (dataId) {
                CommonDataKeys.PROJECT.name -> myFixture.project
                CommonDataKeys.EDITOR.name -> myFixture.editor
                CommonDataKeys.VIRTUAL_FILE.name -> myFixture.file.virtualFile
                CommonDataKeys.PSI_FILE.name -> myFixture.file
                else -> null
            }
        }
        val event = AnActionEvent.createFromDataContext(PLACE, Presentation(), dataContext)
        entryUnderTest.afterActionPerformed(action, event, AnActionResult.PERFORMED)
    }

    fun testMapperXml_reformat_invokesFormatterOnceAndAppliesResultToWholeDocument() {
        myFixture.configureByText("UserMapper.xml", MAPPER_XML)

        performReformat()

        assertEquals(1, formatter.calls)
        val entryInput = formatter.lastInput
        assertNotNull(entryInput)
        assertEquals("$PREFIX\n$entryInput", documentText())
        assertNotNull(formatter.lastXmlStyle)
        assertNotNull(formatter.lastSqlStyle)
        assertTrue("XML indent snapshot should be resolved", formatter.lastXmlStyle!!.indentSize >= 0)
        assertEquals(SqlCodeStyle.DEFAULT_DIALECT, formatter.lastSqlStyle!!.dialect)
    }

    fun testNonMapperXml_entryIgnoresWithoutCallingFormatterOrTouchingDocument() {
        myFixture.configureByText("beans.xml", SPRING_BEANS_XML)
        val original = documentText()

        dispatch()

        assertEquals(0, formatter.calls)
        assertEquals(original, documentText())
    }

    fun testJavaFile_isIgnored() {
        ignoredByFileType("Sample.java", JAVA_TEXT)
    }

    fun testKotlinFile_isIgnored() {
        ignoredByFileType("Script.kt", KOTLIN_TEXT)
    }

    fun testPlainTextFile_isIgnored() {
        ignoredByFileType("notes.txt", TEXT_TEXT)
    }

    private fun ignoredByFileType(fileName: String, text: String) {
        myFixture.configureByText(fileName, text)
        val original = documentText()

        dispatch()

        assertEquals(0, formatter.calls)
        assertEquals(original, documentText())
    }

    fun testUnrelatedAction_doesNotCallFormatter() {
        myFixture.configureByText("UserMapper.xml", MAPPER_XML)
        val other = object : AnAction() {
            override fun actionPerformed(e: AnActionEvent) = Unit
        }
        val event = AnActionEvent.createFromDataContext(PLACE, Presentation(), DataContext { null })

        entry.afterActionPerformed(other, event, AnActionResult.PERFORMED)

        assertEquals(0, formatter.calls)
    }

    fun testTwoReformatActions_eachInvokesFormatterOnce_noDuplicateWithinOneAction() {
        myFixture.configureByText("UserMapper.xml", MAPPER_XML)

        performReformat()
        assertEquals(1, formatter.calls)
        val afterFirst = "$PREFIX\n${formatter.lastInput}"
        assertEquals(afterFirst, documentText())

        performReformat()
        assertEquals(2, formatter.calls)
        assertNotNull(formatter.lastInput)
        assertEquals("$PREFIX\n${formatter.lastInput}", documentText())
    }

    /** Identity formatting: result equals the original, so no command and no undo point is produced. */
    fun testFormatterReturnsOriginal_documentAndUndoStackUntouched() {
        myFixture.configureByText("UserMapper.xml", MAPPER_XML)
        val original = documentText()
        val baseline = stacks()
        val identity = RecordingFormatter { it }
        val localEntry = ReformatCodeEntryListener(identity, taskRunner = runner)

        dispatch(localEntry)
        PlatformTestUtil.dispatchAllEventsInIdeEventQueue()
        commit()

        assertEquals(1, identity.calls)
        assertEquals(original, documentText())
        assertEquals(baseline, stacks())
    }

    /** Formatter failure: Document bytes and undo stack untouched; nothing escapes the entry. */
    fun testFormatterThrows_documentUntouchedAndEntryDoesNotThrow() {
        myFixture.configureByText("UserMapper.xml", MAPPER_XML)
        val original = documentText()
        val baseline = stacks()
        val broken = object : MapperXmlFormatter() {
            override fun format(
                text: String,
                xmlStyle: XmlCodeStyle,
                sqlStyle: SqlCodeStyle,
                sqlStatementFormatter: PureSqlStatementFormatter?,
                progress: FormatProgress,
                scope: FormattingScope,
            ): String {
                throw RuntimeException("boom from formatter")
            }
        }
        val localEntry = ReformatCodeEntryListener(broken, taskRunner = runner)

        try {
            dispatch(localEntry)
        } catch (t: Throwable) {
            fail("entry must swallow formatter failure, but escaped: $t")
        }
        PlatformTestUtil.dispatchAllEventsInIdeEventQueue()
        commit()

        assertEquals(original, documentText())
        assertEquals(baseline, stacks())
    }

    /** Cancellation before the plan: formatter is never called, Document and undo stack untouched. */
    fun testCanceledBeforePlan_formatterNotCalled_documentAndUndoUntouched() {
        myFixture.configureByText("UserMapper.xml", MAPPER_XML)
        val original = documentText()
        val baseline = stacks()
        runner.indicator.cancel()

        dispatch()
        PlatformTestUtil.dispatchAllEventsInIdeEventQueue()
        commit()

        assertEquals(0, formatter.calls)
        assertEquals(original, documentText())
        assertEquals(baseline, stacks())
    }

    companion object {
        private const val PLACE = "test"
        private const val PREFIX = "<!-- mybatis-sql-formatter -->"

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

        private val SPRING_BEANS_XML = """
            <?xml version="1.0" encoding="UTF-8"?>
            <beans>
                <bean id="dataSource" class="com.example.DataSource"/>
            </beans>
        """.trimIndent()

        private val JAVA_TEXT = """
            class Sample {
                int x = 1;
            }
        """.trimIndent()

        private const val KOTLIN_TEXT = "fun main() { println(\"x\") }\n"

        private const val TEXT_TEXT = "plain notes, not code\n"
    }
}
