package io.github.shuora.mybatissqlformatter.recording

import io.github.shuora.mybatissqlformatter.platform.MybatisPlatformTestBase
import io.github.shuora.mybatissqlformatter.sql.TempSqlDocumentFormatter
import io.github.shuora.mybatissqlformatter.style.SqlCodeStyle
import io.github.shuora.mybatissqlformatter.style.XmlCodeStyle
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue

/**
 * Platform mechanics of the recording pipeline: passthrough gate, prolog preservation, placeholder
 * conservation, CRLF and tab recording. The Pure SQL char-for-char identity check against the
 * production chain lives in [RecordingBaselinePlatformTest], where the plugin output and the recorded
 * truth are compared side by side for every golden case.
 */
class RecordingPipelinePlatformTest : MybatisPlatformTestBase() {

    private val xmlStyle = XmlCodeStyle()
    private val sqlStyle = SqlCodeStyle()

    fun testNonMapperInputReturnedByteForByte() {
        val input = "<project>\n  <modelVersion>4.0.0</modelVersion>\n</project>"
        val output = RecordingPipeline.record(project, input, xmlStyle, sqlStyle)
        assertEquals(input, output)
    }

    fun testPrologRootCloseTagAndTrailingTailPreservedVerbatim() {
        val input = """
            <?xml version="1.0" encoding="UTF-8"?>
            <!DOCTYPE mapper PUBLIC "-//mybatis.org//DTD Mapper 3.0//EN" "http://mybatis.org/dtd/mybatis-3-mapper.dtd">
            <mapper namespace="com.example.Mapper">
            <select id="a" resultType="map">select 1</select>
            </mapper>
            <!-- trailing comment -->
        """.trimIndent()

        val output = RecordingPipeline.record(project, input, xmlStyle, sqlStyle)

        assertTrue(
            output.startsWith(
                """<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE mapper PUBLIC "-//mybatis.org//DTD Mapper 3.0//EN" "http://mybatis.org/dtd/mybatis-3-mapper.dtd">""",
            ),
        )
        assertTrue(output.endsWith("</mapper>\n<!-- trailing comment -->"))
    }

    fun testPlaceholderSlicesSurviveRecordingByteForByte() {
        val input = """
            <mapper namespace="com.example.Mapper">
            <select id="a">SELECT id FROM users WHERE id = #{id} AND name = #{ user.name } AND tenant = #{tenant,jdbcType=BIGINT,mode=IN} ORDER BY ${'$'}{orderByColumn}</select>
            </mapper>
        """.trimIndent()

        val output = RecordingPipeline.record(project, input, xmlStyle, sqlStyle)

        assertEquals(
            listOf(
                "#{id}",
                "#{ user.name }",
                "#{tenant,jdbcType=BIGINT,mode=IN}",
                "\${orderByColumn}",
            ),
            RecordingPlaceholderMask.extract(output),
        )
    }

    fun testCrlfRecordingEmitsCrlfOnEveryLineAndNoLoneLf() {
        val input = """
            <?xml version="1.0" encoding="UTF-8"?>
            <mapper namespace="com.example.Mapper">
                <select id="selectById" resultType="com.example.User">
                    select id, name from users where id = #{id} and status = 'ACTIVE'
                </select>
            </mapper>
        """.trimIndent().replace("\n", "\r\n")

        val output = RecordingPipeline.record(
            project,
            input,
            xmlStyle,
            sqlStyle,
            RecordingStyle(eol = RecordingEol.CRLF),
        )

        assertTrue("CRLF recording must keep a CRLF line ending", output.contains("\r\n"))
        assertFalse("CRLF recording must not mix in a lone LF", output.replace("\r\n", "").contains("\n"))
    }

    fun testTabRecordingUsesTabAsExtraBaseColumnUnit() {
        if (!TempSqlDocumentFormatter.isSqlSupportPresent()) return
        val input = """
            <mapper namespace="com.example.Mapper">
                <select id="a" resultType="map">
                    select 1 from users where id = 1
                </select>
            </mapper>
        """.trimIndent()

        val spaceRecording = RecordingPipeline.record(
            project, input, xmlStyle, sqlStyle, RecordingStyle(useTab = false),
        )
        val tabRecording = RecordingPipeline.record(
            project, input, xmlStyle, sqlStyle, RecordingStyle(useTab = true),
        )

        assertFalse("space recording must not introduce tabs", spaceRecording.contains('\t'))
        assertTrue("tab recording must place the SQL segment one tab deeper than its parent", tabRecording.contains('\t'))

        val tabSqlLine = tabRecording.lines().firstOrNull { it.trimStart().startsWith("select 1") }
        requireNotNull(tabSqlLine) { "recorded mapper must carry the SQL segment line" }
        val lead = tabSqlLine.takeWhile { it == ' ' || it == '\t' }
        assertTrue("the SQL segment indent unit must be a tab, leading indent was '$lead'", lead.endsWith('\t'))
    }

    fun testRecordingWithoutSqlSupportKeepsSqlSegmentSourceBytes() {
        if (TempSqlDocumentFormatter.isSqlSupportPresent()) return

        val input = """
            <mapper namespace="com.example.Mapper">
            <select id="a" resultType="map">select id, name from users where id = #{id}</select>
            </mapper>
        """.trimIndent()

        val output = RecordingPipeline.record(project, input, xmlStyle, sqlStyle)
        assertTrue(output.contains("select id, name from users where id = #{id}"))
    }
}
