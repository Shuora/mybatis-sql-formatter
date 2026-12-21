package io.github.shuora.mybatissqlformatter.entry

import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.AnActionResult
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.actionSystem.DataContext
import com.intellij.openapi.actionSystem.IdeActions
import com.intellij.openapi.actionSystem.Presentation
import com.intellij.openapi.actionSystem.ex.AnActionListener
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.project.Project
import com.intellij.psi.PsiDocumentManager
import com.intellij.testFramework.PlatformTestUtil
import io.github.shuora.mybatissqlformatter.MapperXmlFormatter
import io.github.shuora.mybatissqlformatter.platform.MybatisPlatformTestBase
import io.github.shuora.mybatissqlformatter.spike.SpikeUndoAccess
import io.github.shuora.mybatissqlformatter.sql.PureSqlStatementFormatter
import io.github.shuora.mybatissqlformatter.style.SqlCodeStyle
import io.github.shuora.mybatissqlformatter.style.XmlCodeStyle
import io.github.shuora.mybatissqlformatter.xml.PlatformXmlFragmentHost

/**
 * MybatisX coexistence platform tests for issue #32 (`docs/adr/0013-scope-guard-mybatisx.md`).
 *
 * MybatisX itself is not installed in this headless Community fixture; the coexistence guarantee is
 * established through the equivalent evidence listed in `docs/research/scope-guard-evidence.md`:
 *
 *  - the plugin intervenes on a single action-layer entry (one `AnActionListener`, one ReformatCode
 *    action id; see [PluginDescriptorScopeAuditTest]);
 *  - it registers no formatter builder, restriction or post-format processor, so it never joins the
 *    platform formatting pipeline that MybatisX's `lang.formatter` and `postFormatProcessor` live in;
 *  - the production formatter is idempotent: a second ReformatCode on the same Mapper Document
 *    returns the already-formatted text, the entry reports `Unchanged`, and its own write command
 *    and undo point are absent.
 *
 * Only external behavior is asserted: formatter call count, Document text and undo-stack depth
 * (ADR-0004 §3). PSI structure and undo internals are out of scope.
 *
 * Undo boundary: the entry's own `Unchanged` path opens no write command (pinned separately by
 * `FormatSessionTransactionTest.testUnchangedResult_noUndoPointAndNoDocumentWrite`). The real XML
 * layer (#13) opens its own detached `WriteCommandAction` on a synthetic in-memory PSI file; that
 * command has no reference to the Mapper Document, but the headless `UndoManagerImpl` still records
 * it as a project-level command. The real-host test therefore asserts Document stability and
 * idempotence only, and does not attribute that layer-internal command to the entry write.
 */
class MapperCoexistencePlatformTest : MybatisPlatformTestBase() {

    override fun setUp() {
        super.setUp()
        SpikeUndoAccess.resetHistory(myFixture.project)
    }

    override fun tearDown() {
        SpikeUndoAccess.resetHistory(myFixture.project)
        super.tearDown()
    }

    /** One ReformatCode action reaches the entry formatter exactly once: no in-action duplicate. */
    fun testOneReformatAction_invokesEntryFormatterExactlyOnce() {
        val recorder = RecordingFormatter { it }
        val entry = ReformatCodeEntryListener(recorder, taskRunner = ImmediateFormatTaskRunner())
        ApplicationManager.getApplication().messageBus
            .connect(testRootDisposable)
            .subscribe(AnActionListener.TOPIC, entry)

        myFixture.configureByText("UserMapper.xml", MAPPER_XML)
        myFixture.performEditorAction(IdeActions.ACTION_EDITOR_REFORMAT)
        PlatformTestUtil.dispatchAllEventsInIdeEventQueue()
        PsiDocumentManager.getInstance(project).commitDocument(myFixture.editor.document)

        assertEquals(1, recorder.calls)
    }

    /**
     * Second pass through the entry/session path without the real XML/SQL layer: the Document is
     * stable, the second formatter call returns its own input (the entry's `Unchanged` precondition),
     * and the undo stack does not grow. This pins the entry write command / undo point that an
     * `Unchanged` second pass must skip; the layer-internal detached command is excluded here on
     * purpose.
     */
    fun testSecondPass_entryUnchanged_addsNoEntryUndoPoint() {
        val spy = IdempotenceSpy(project, includeLayerHost = false)
        val entry = ReformatCodeEntryListener(spy, taskRunner = ImmediateFormatTaskRunner())

        myFixture.configureByText("UserMapper.xml", MAPPER_XML)
        val document = myFixture.editor.document

        dispatch(entry)
        drainAndCommit()
        val afterFirst = document.text
        val stacksAfterFirst = SpikeUndoAccess.stacks(project, document)

        dispatch(entry)
        drainAndCommit()

        assertEquals("second pass must not move the Document", afterFirst, document.text)
        assertEquals("entry Unchanged pass must add no undo point", stacksAfterFirst, SpikeUndoAccess.stacks(project, document))
        assertEquals(2, spy.calls)
        assertEquals(true, spy.secondReturnedItsInput)
    }

    /**
     * Second pass against the production XML host: Document text is stable and the second formatter
     * call returns its own input, so the entry classifies the pass `Unchanged` and schedules no write.
     * The headless UndoManager also records the XML layer's detached per-pass command; that command
     * belongs to #13, references no Mapper Document, and is not counted against the entry write here.
     */
    fun testSecondPassWithRealLayer_documentStableAndIdempotent() {
        val spy = IdempotenceSpy(project, includeLayerHost = true)
        val entry = ReformatCodeEntryListener(spy, taskRunner = ImmediateFormatTaskRunner())

        myFixture.configureByText("UserMapper.xml", MAPPER_XML)
        val document = myFixture.editor.document

        dispatch(entry)
        drainAndCommit()
        val afterFirst = document.text

        dispatch(entry)
        drainAndCommit()

        assertEquals("second pass must not move the Document", afterFirst, document.text)
        assertEquals(2, spy.calls)
        assertEquals(true, spy.secondReturnedItsInput)
    }

    private fun drainAndCommit() {
        PlatformTestUtil.dispatchAllEventsInIdeEventQueue()
        PsiDocumentManager.getInstance(project).commitDocument(myFixture.editor.document)
    }

    private fun dispatch(entry: ReformatCodeEntryListener) {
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
        entry.afterActionPerformed(action, event, AnActionResult.PERFORMED)
    }

    private class RecordingFormatter(
        private val transform: (String) -> String,
    ) : MapperXmlFormatter() {
        var calls: Int = 0
            private set

        override fun format(
            text: String,
            xmlStyle: XmlCodeStyle,
            sqlStyle: SqlCodeStyle,
            sqlStatementFormatter: PureSqlStatementFormatter?,
            progress: io.github.shuora.mybatissqlformatter.progress.FormatProgress,
            scope: io.github.shuora.mybatissqlformatter.selection.FormattingScope,
        ): String = format(text, xmlStyle, sqlStyle, sqlStatementFormatter)

        override fun format(
            text: String,
            xmlStyle: XmlCodeStyle,
            sqlStyle: SqlCodeStyle,
            sqlStatementFormatter: PureSqlStatementFormatter?,
        ): String {
            calls++
            return transform(text)
        }
    }

    /**
     * Delegates to the production formatter bound to the headless project, and records whether each
     * pass returned its own input (the entry's `Unchanged` precondition: `formatted == original`).
     * [includeLayerHost] wires the real [PlatformXmlFragmentHost]; `false` leaves the XML/SQL
     * collaborators out so the entry/session undo behavior can be observed without layer-internal
     * detached commands.
     */
    private class IdempotenceSpy(
        project: Project,
        private val includeLayerHost: Boolean,
    ) : MapperXmlFormatter(
        xmlHost = if (includeLayerHost) PlatformXmlFragmentHost(project) else null,
    ) {
        var calls: Int = 0
            private set
        var firstReturnedItsInput: Boolean? = null
            private set
        var secondReturnedItsInput: Boolean? = null
            private set

        override fun format(
            text: String,
            xmlStyle: XmlCodeStyle,
            sqlStyle: SqlCodeStyle,
            sqlStatementFormatter: PureSqlStatementFormatter?,
            progress: io.github.shuora.mybatissqlformatter.progress.FormatProgress,
            scope: io.github.shuora.mybatissqlformatter.selection.FormattingScope,
        ): String {
            // `includeLayerHost = false` leaves the XML/SQL collaborators out: passing the SQL
            // formatter too would drive the whole-statement detached SQL command inside this pass.
            val sqlCollaborator = if (includeLayerHost) sqlStatementFormatter else null
            val output = super.format(text, xmlStyle, sqlStyle, sqlCollaborator, progress, scope)
            calls++
            when (calls) {
                1 -> firstReturnedItsInput = output == text
                2 -> secondReturnedItsInput = output == text
            }
            return output
        }
    }

    private companion object {
        private const val PLACE = "test"

        private val MAPPER_XML = """
            <?xml version="1.0" encoding="UTF-8"?>
            <mapper namespace="com.example.UserMapper"><select id="selectById" resultType="com.example.User">SELECT id, name
            FROM users
            WHERE id = #{id}</select></mapper>
        """.trimIndent()
    }
}
