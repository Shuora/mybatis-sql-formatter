package io.github.shuora.mybatissqlformatter.xml

import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.util.Computable
import com.intellij.psi.PsiFile
import com.intellij.psi.codeStyle.CodeStyleManager
import io.github.shuora.mybatissqlformatter.platform.MybatisPlatformTestBase
import java.nio.file.Files
import java.nio.file.Path

/**
 * Spike evidence for issue #5: formats the same raw fragment (a) inside a real Mapper
 * XML and (b) inside a synthetic `<root>` XML document, then compares the formatted
 * inner regions character-for-character. Reports are written to
 * `build/reports/spike-temp-xml/` for the research document.
 *
 * Both sides run inside a `WriteCommandAction`: `CodeStyleManager.reformat` opens a PSI
 * transaction that the platform rejects outside a command, even inside a plain write
 * action (verified by the stack trace recorded during this spike).
 */
class TempXmlFragmentFormatTest : MybatisPlatformTestBase() {

    private data class Fixture(val id: String, val fragment: String)

    private companion object {
        val FIXTURES: List<Fixture> = listOf(
            Fixture(
                "result-map",
                """
                <resultMap id="userResultMap" type="User">
                <id property="id" column="user_id"/>
                <result property="username" column="username"/>
                <result property="email" column="email"/>
                </resultMap>

                <!-- second resultMap -->
                <resultMap id="orderResultMap" type="Order"><id property="id" column="order_id"/><result property="status" column="status"/></resultMap>
                """.trimIndent(),
            ),
            Fixture(
                "cache",
                """
                <cache eviction="LRU" flushInterval="60000" size="1024" readOnly="true"><property name="blocking" value="false"/></cache>
                <!-- shared cache reference -->
                <cache-ref namespace="com.example.OtherMapper"/>
                """.trimIndent(),
            ),
            Fixture(
                "nested-dynamic-tags",
                """
                <select id="findUsers" resultMap="userResultMap">
                SELECT id, username
                FROM users
                <where><if test="name != null">AND username LIKE #{name}</if><foreach collection="ids" item="id" open="AND id IN (" close=")" separator=", "><if test="id != null">#{id}</if></foreach></where>
                </select>
                """.trimIndent(),
            ),
        )
    }

    // --- Fixture comparisons -------------------------------------------------

    fun testResultMapMatchesRealMapperWithDoctype() = compareFixture(FIXTURES[0], withDoctype = true)

    fun testCacheMatchesRealMapperWithDoctype() = compareFixture(FIXTURES[1], withDoctype = true)

    fun testNestedDynamicTagsMatchRealMapperWithDoctype() = compareFixture(FIXTURES[2], withDoctype = true)

    fun testResultMapMatchesWhenNoDoctypeOnEitherSide() = compareFixture(FIXTURES[0], withDoctype = false)

    // --- Recognition observation ---------------------------------------------

    fun testTempDocumentIsNotAMapperXml() {
        val result = WriteCommandAction.runWriteCommandAction(
            project,
            Computable { TempXmlFragmentFormatter.format(project, FIXTURES[0].fragment) },
        )
        assertEquals("root", result.rootTagName)
        assertFalse("synthetic root must not carry a namespace", result.rootHasNamespace)
        assertEquals("XML", result.languageId)
    }

    // --- Helpers --------------------------------------------------------------

    private fun compareFixture(fixture: Fixture, withDoctype: Boolean) {
        val realFile = myFixture.configureByText(
            "Mapper.xml",
            mapperDocument(fixture.fragment, withDoctype),
        ) as PsiFile
        WriteCommandAction.runWriteCommandAction(project) {
            CodeStyleManager.getInstance(project).reformat(realFile)
        }
        val realInner = innerSlice(realFile.text, "mapper")

        val result = WriteCommandAction.runWriteCommandAction(
            project,
            Computable { TempXmlFragmentFormatter.format(project, fixture.fragment) },
        )
        val tempInner = result.innerText

        writeReport(fixture.id, withDoctype, realFile.text, realInner, result.documentText, tempInner)

        assertEquals(
            "temp <root> fragment differs from real Mapper fragment (fixture=${fixture.id}, doctype=$withDoctype)",
            realInner,
            tempInner,
        )
    }

    private fun mapperDocument(fragment: String, withDoctype: Boolean): String {
        val doctype = if (withDoctype) {
            """
            <!DOCTYPE mapper PUBLIC "-//mybatis.org//DTD Mapper 3.0//EN" "http://mybatis.org/dtd/mybatis-3-mapper.dtd">
            """.trimIndent() + "\n"
        } else {
            ""
        }
        return doctype + """
            <mapper namespace="com.example.Mapper">
            $fragment
            </mapper>
        """.trimIndent()
    }

    private fun innerSlice(text: String, rootTag: String): String {
        val openStart = Regex("<" + Regex.escape(rootTag) + "(?=[\\s>])").find(text)!!.range.first
        val openEnd = text.indexOf('>', openStart) + 1
        val closeStart = text.lastIndexOf("</$rootTag")
        return text.substring(openEnd, closeStart)
    }

    private fun writeReport(
        id: String,
        withDoctype: Boolean,
        realDoc: String,
        realInner: String,
        tempDoc: String,
        tempInner: String,
    ) {
        val dir = Path.of("build", "reports", "spike-temp-xml").toAbsolutePath()
        Files.createDirectories(dir)
        val suffix = if (withDoctype) "doctype" else "no-doctype"
        val report = buildString {
            appendLine("# Spike temp-XML report: $id ($suffix)")
            appendLine()
            appendLine("## Real mapper document after reformat")
            appendLine(realDoc)
            appendLine("## Temp <root> document after reformat")
            appendLine(tempDoc)
            appendLine("## Real mapper inner region")
            appendLine(realInner)
            appendLine("## Temp <root> inner region")
            appendLine(tempInner)
            appendLine("## Line-level diff (real inner vs temp inner)")
            appendLine(diffLines(realInner, tempInner))
        }
        Files.writeString(dir.resolve("$id-$suffix.txt"), report)
    }

    private fun diffLines(before: String, after: String): String {
        val beforeLines = before.split("\n")
        val afterLines = after.split("\n")
        val max = maxOf(beforeLines.size, afterLines.size)
        return buildString {
            for (i in 0 until max) {
                val b = beforeLines.getOrNull(i)
                val a = afterLines.getOrNull(i)
                when {
                    b == a -> appendLine("= $b")
                    b == null -> appendLine("+ $a")
                    a == null -> appendLine("- $b")
                    else -> appendLine("- $b\n+ $a")
                }
            }
        }
    }
}
