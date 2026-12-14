package io.github.shuora.mybatissqlformatter.entry

import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.AnActionResult
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.actionSystem.DataContext
import com.intellij.openapi.actionSystem.IdeActions
import com.intellij.openapi.actionSystem.Presentation
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.testFramework.PlatformTestUtil
import io.github.shuora.mybatissqlformatter.MapperXmlFormatter
import io.github.shuora.mybatissqlformatter.platform.MybatisPlatformTestBase
import io.github.shuora.mybatissqlformatter.spike.SpikeUndoAccess
import io.github.shuora.mybatissqlformatter.sql.PureSqlStatementFormatter
import io.github.shuora.mybatissqlformatter.style.SqlCodeStyle
import io.github.shuora.mybatissqlformatter.style.XmlCodeStyle

/**
 * Scope-guard platform tests for issue #32 (`docs/adr/0013-scope-guard-mybatisx.md`): every
 * non-target context must reach the entry and be rejected before any formatter call or Document
 * write. The recorder proves the entry was reached but refused; the byte-for-byte Document
 * comparison proves no zero-side-effect normalization slipped through.
 *
 * The entry is dispatched directly (the platform ReformatCode action is not run) so the assertion
 * observes only what this plugin did; the platform formatter's own Document changes are out of scope
 * here, exactly as in [ReformatCodeEntryListenerTest].
 */
class NonMapperScopeGuardPlatformTest : MybatisPlatformTestBase() {

    private class RecordingFormatter : MapperXmlFormatter() {
        var calls: Int = 0
            private set

        override fun format(
            text: String,
            xmlStyle: XmlCodeStyle,
            sqlStyle: SqlCodeStyle,
            sqlStatementFormatter: PureSqlStatementFormatter?,
            progress: io.github.shuora.mybatissqlformatter.progress.FormatProgress,
            scope: io.github.shuora.mybatissqlformatter.selection.FormattingScope,
        ): String {
            calls++
            return text
        }
    }

    private lateinit var formatter: RecordingFormatter
    private lateinit var entry: ReformatCodeEntryListener

    override fun setUp() {
        super.setUp()
        SpikeUndoAccess.resetHistory(myFixture.project)
        formatter = RecordingFormatter()
        entry = ReformatCodeEntryListener(formatter, taskRunner = ImmediateFormatTaskRunner())
    }

    override fun tearDown() {
        SpikeUndoAccess.resetHistory(myFixture.project)
        super.tearDown()
    }

    /** A `<mapper>` root without namespace or mapper DOCTYPE is a pseudo mapper: zero rewrite. */
    fun testMapperWithoutNamespace_isIgnoredAndDocumentUntouched() {
        guard("Mapper.xml", MAPPER_NO_NAMESPACE)
    }

    /** A plain Maven `<project>` XML: zero rewrite. */
    fun testMavenProjectXml_isIgnoredAndDocumentUntouched() {
        guard("pom.xml", MAVEN_PROJECT)
    }

    /** A `.sql` file: rejected by the XML fast pre-filter before any content detection. */
    fun testSqlFile_isIgnoredAndDocumentUntouched() {
        guard("UserMapper.sql", SQL_TEXT)
    }

    /** A non-XML properties file: zero rewrite. */
    fun testPropertiesFile_isIgnoredAndDocumentUntouched() {
        guard("config.properties", PROPERTIES_TEXT)
    }

    /** Editor context present but `VirtualFile == null`: zero rewrite. */
    fun testNullVirtualFile_isIgnoredAndDocumentUntouched() {
        myFixture.configureByText("beans.xml", SPRING_BEANS_XML)
        val doc = myFixture.editor.document
        val original = doc.text

        dispatch(virtualFile = null, editor = myFixture.editor)
        PlatformTestUtil.dispatchAllEventsInIdeEventQueue()

        assertEquals(0, formatter.calls)
        assertEquals(original, doc.text)
    }

    /** Action event without an editor: zero rewrite. */
    fun testMissingEditor_isIgnoredAndDocumentUntouched() {
        myFixture.configureByText("beans.xml", SPRING_BEANS_XML)
        val doc = myFixture.editor.document
        val original = doc.text

        dispatch(virtualFile = myFixture.file.virtualFile, editor = null)
        PlatformTestUtil.dispatchAllEventsInIdeEventQueue()

        assertEquals(0, formatter.calls)
        assertEquals(original, doc.text)
    }

    private fun guard(fileName: String, text: String) {
        myFixture.configureByText(fileName, text)
        val doc = myFixture.editor.document
        val original = doc.text

        dispatch(virtualFile = myFixture.file.virtualFile, editor = myFixture.editor)
        PlatformTestUtil.dispatchAllEventsInIdeEventQueue()

        assertEquals(0, formatter.calls)
        assertEquals("guard case '$fileName' must leave Document bytes untouched", original, doc.text)
    }

    private fun dispatch(virtualFile: VirtualFile?, editor: Editor?) {
        val action = ActionManager.getInstance().getAction(IdeActions.ACTION_EDITOR_REFORMAT)
            ?: error("ReformatCode action not registered")
        val dataContext = DataContext { dataId ->
            when (dataId) {
                CommonDataKeys.PROJECT.name -> myFixture.project
                CommonDataKeys.EDITOR.name -> editor
                CommonDataKeys.VIRTUAL_FILE.name -> virtualFile
                CommonDataKeys.PSI_FILE.name -> myFixture.file
                else -> null
            }
        }
        val event = AnActionEvent.createFromDataContext(PLACE, Presentation(), dataContext)
        entry.afterActionPerformed(action, event, AnActionResult.PERFORMED)
    }

    private companion object {
        private const val PLACE = "test"

        private val MAPPER_NO_NAMESPACE = """
            <mapper>
                <select id="selectAll" resultType="User">SELECT id FROM users</select>
            </mapper>
        """.trimIndent()

        private val MAVEN_PROJECT = """
            <project xmlns="http://maven.apache.org/POM/4.0.0">
                <modelVersion>4.0.0</modelVersion>
                <groupId>com.example</groupId>
                <artifactId>demo</artifactId>
            </project>
        """.trimIndent()

        private const val SQL_TEXT = "SELECT id, name\nFROM users\nWHERE id = #{id}\n"

        private const val PROPERTIES_TEXT = "jdbc.url=jdbc:h2:mem:db\njdbc.user=sa\n"

        private val SPRING_BEANS_XML = """
            <?xml version="1.0" encoding="UTF-8"?>
            <beans>
                <bean id="dataSource" class="com.example.DataSource"/>
            </beans>
        """.trimIndent()
    }
}
