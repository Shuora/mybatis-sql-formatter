package io.github.shuora.mybatissqlformatter.entry

import com.intellij.ide.highlighter.XmlFileType
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.util.Computable
import com.intellij.psi.codeStyle.CodeStyleSettingsManager
import io.github.shuora.mybatissqlformatter.MapperXmlFormatter
import io.github.shuora.mybatissqlformatter.platform.MybatisPlatformTestBase
import io.github.shuora.mybatissqlformatter.sql.PureSqlStatementFormatter
import io.github.shuora.mybatissqlformatter.sql.TempSqlDocumentFormatter
import io.github.shuora.mybatissqlformatter.sql.TempSqlSqlIslandEngine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue

/**
 * Platform follow-through for the XML code-style snapshot (#44, ADR-0023 §3): the Code Style | XML
 * values — Use tab character, Tab size and Indent — are read live on every formatting run, so a
 * flip is picked up by the next ReformatCode immediately (nothing is cached across runs).
 *
 * On the SQL-support leg, enabling Use tab character makes the SQL Layer's Base Column unit a real
 * tab byte in the reformatted SQL segment; the tag layout stays the XML Layer's own responsibility.
 */
class XmlCodeStyleSnapshotPlatformTest : MybatisPlatformTestBase() {

    fun testXmlStyleSnapshotCarriesUseTabTabSizeAndIndentOnTheNextRun() {
        myFixture.configureByText("UserMapper.xml", MAPPER)
        val mapperFile = myFixture.file.virtualFile

        val settings = CodeStyleSettingsManager.getInstance(project).currentSettings
        val options = settings.getIndentOptions(XmlFileType.INSTANCE)
        val savedUseTab = options.USE_TAB_CHARACTER
        val savedTabSize = options.TAB_SIZE
        val savedIndent = options.INDENT_SIZE

        try {
            val before = DefaultCodeStyleSnapshotProvider.snapshots(project, mapperFile).xml
            assertFalse("default snapshot must not use tabs", before.useTab)

            options.USE_TAB_CHARACTER = true
            options.TAB_SIZE = 2
            options.INDENT_SIZE = 2

            // A fresh snapshot on the next run sees the flipped settings; the snapshot is not cached.
            val flipped = DefaultCodeStyleSnapshotProvider.snapshots(project, mapperFile).xml
            assertTrue("Use tab character must reach the next snapshot", flipped.useTab)
            assertEquals("Tab size must reach the next snapshot", 2, flipped.tabSize)
            assertEquals("Indent size must reach the next snapshot", 2, flipped.indentSize)
        } finally {
            options.USE_TAB_CHARACTER = savedUseTab
            options.TAB_SIZE = savedTabSize
            options.INDENT_SIZE = savedIndent
        }

        val restored = DefaultCodeStyleSnapshotProvider.snapshots(project, mapperFile).xml
        assertFalse("restored settings must reach the next snapshot", restored.useTab)
        assertEquals(savedTabSize, restored.tabSize)
        assertEquals(savedIndent, restored.indentSize)
    }

    fun testTabIndentUnitReachesTheReformattedSqlSegment() {
        if (!TempSqlDocumentFormatter.isSqlSupportPresent()) return

        myFixture.configureByText("UserMapper.xml", MAPPER)
        val mapperFile = myFixture.file.virtualFile
        val settings = CodeStyleSettingsManager.getInstance(project).currentSettings
        val options = settings.getIndentOptions(XmlFileType.INSTANCE)
        val savedUseTab = options.USE_TAB_CHARACTER
        val savedTabSize = options.TAB_SIZE
        val savedIndent = options.INDENT_SIZE

        try {
            options.USE_TAB_CHARACTER = true
            options.TAB_SIZE = 2
            options.INDENT_SIZE = 2
            val snapshot = DefaultCodeStyleSnapshotProvider.snapshots(project, mapperFile)

            val output = WriteCommandAction.runWriteCommandAction(project, Computable {
                MapperXmlFormatter(PureSqlStatementFormatter(TempSqlSqlIslandEngine(project)))
                    .format(MAPPER, snapshot.xml, snapshot.sql)
            })

            val sqlLine = output.lines().first { it.trimStart().startsWith("SELECT") }
            val leading = sqlLine.takeWhile { it.isWhitespace() }
            assertTrue(
                "SQL segment Base Column must carry the snapshot tab unit; leading='$leading'",
                leading.contains('\t'),
            )
            assertTrue("placeholder must survive verbatim", output.contains("#{id}"))
        } finally {
            options.USE_TAB_CHARACTER = savedUseTab
            options.TAB_SIZE = savedTabSize
            options.INDENT_SIZE = savedIndent
        }
    }

    private companion object {
        val MAPPER = """
            <mapper namespace="com.example.Mapper">
                <select id="selectById" resultType="map">
                    SELECT id, name FROM users WHERE id = #{id}
                </select>
            </mapper>
        """.trimIndent()
    }
}
