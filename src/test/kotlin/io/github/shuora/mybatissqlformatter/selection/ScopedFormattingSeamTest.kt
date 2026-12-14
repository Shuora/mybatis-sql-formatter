package io.github.shuora.mybatissqlformatter.selection

import io.github.shuora.mybatissqlformatter.MapperXmlFormatter
import io.github.shuora.mybatissqlformatter.failure.FailureCategory
import io.github.shuora.mybatissqlformatter.failure.FailureSink
import io.github.shuora.mybatissqlformatter.progress.FormatProgress
import io.github.shuora.mybatissqlformatter.sql.PureSqlStatementFormatter
import io.github.shuora.mybatissqlformatter.sql.SqlIslandEngine
import io.github.shuora.mybatissqlformatter.sql.SqlIslandOutcome
import io.github.shuora.mybatissqlformatter.style.SqlCodeStyle
import io.github.shuora.mybatissqlformatter.style.XmlCodeStyle
import io.github.shuora.mybatissqlformatter.xml.XmlFragmentHost
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure-JUnit seam coverage for issue #50 (spec #49 §A, "选区范围先行"): the [FormattingScope] is
 * resolved before any formatter runs, the XML Layer formats only the selected Minimal Complete
 * Element subtrees, and the SQL Layer reforms only islands owned by an in-scope top-level element.
 * Every byte outside a selected region stays identical to the source Document.
 *
 * Only external behavior is asserted: output bytes, which island reached the engine, which block
 * reached the XML host, and the failure category on an anchor mismatch. No private helper is
 * touched and no pure function is mocked (ADR-0004 §3).
 */
private fun canonicalizeSql(sql: String): String = Regex("\\s+").replace(sql.trim(), " ")

class ScopedFormattingSeamTest {

    private class RecordingEngine : SqlIslandEngine {
        val calls = mutableListOf<String>()

        override fun formatIsland(sql: String): SqlIslandOutcome {
            calls += sql
            return SqlIslandOutcome.Available(canonicalizeSql(sql), "Generic")
        }
    }

    private class RecordingHost : XmlFragmentHost {
        val fragments = mutableListOf<String>()

        override fun formatFragment(fragment: String): String? {
            fragments += fragment
            return fragment
        }
    }

    private class RecordingSink : FailureSink {
        val reports = mutableListOf<FailureCategory>()

        override fun onFailure(category: FailureCategory, detail: String?) {
            reports += category
        }
    }

    @Test
    fun `selected statement is reformed while unselected statement and resultMap stay byte-for-byte`() {
        val engine = RecordingEngine()
        val host = RecordingHost()
        val sink = RecordingSink()
        val scope = SelectionResolver.resolve(MAPPER, islandRange(MAPPER, SELECT_ISLAND_NEEDLE))

        val output = formatWithScope(MAPPER, scope, engine, host, sink)

        assertEquals("only the selected island reaches the SQL engine", 1, engine.calls.size)
        assertTrue("the offered island belongs to the selected statement", engine.calls[0].contains(SELECT_ISLAND_NEEDLE))
        assertTrue("unselected insertUser block survives verbatim", output.contains(blockById(MAPPER, "insertUser")))
        assertTrue("unselected resultMap block survives verbatim", output.contains(blockById(MAPPER, "userResultMap")))
        assertTrue("selected SQL island is reformed", output.contains("SELECT id, name FROM users WHERE id = #{id}"))
        assertTrue("unselected island spacing is untouched", output.contains("INSERT  INTO  users  (name)  VALUES (#{name})"))
        assertEquals("only the selected block reaches the XML host", 1, host.fragments.size)
        assertTrue(host.fragments[0].contains("selectById"))
        assertFalse(host.fragments.any { it.contains("insertUser") })
        assertTrue("prolog and root tag stay outside every region", output.startsWith(MAPPER.substringBefore("<mapper")))
    }

    @Test
    fun `subtree host receives a column-zero root child and preserves only the original block prefix`() {
        val engine = RecordingEngine()
        val sink = RecordingSink()
        val captured = mutableListOf<String>()
        val hostFormatted = """
            <select id="selectById" resultType="map">
              <if test="x != null">
                SELECT id, name FROM users WHERE id = #{id}
              </if>
            </select>
        """.trimIndent()
        val host = XmlFragmentHost { fragment ->
            captured += fragment
            hostFormatted
        }
        val scope = SelectionResolver.resolve(INDENT_MAPPER, islandRange(INDENT_MAPPER, SELECT_NEEDLE))
        val output = formatWithScope(INDENT_MAPPER, scope, engine, host, sink)

        assertNotEquals("an indentation-only selected correction must change the Document", INDENT_MAPPER, output)
        val bareSource = """
            <select id="selectById" resultType="map">
            <if test="x != null">
            SELECT id, name FROM users WHERE id = #{id}
            </if>
            </select>
        """.trimIndent()
        assertEquals(1, captured.size)
        assertEquals("the host must see the selected element as a column-zero synthetic-root child", bareSource, captured[0])

        val expectedSelectBlock = hostFormatted.lines().joinToString("\n") { "  $it" }
        val selectedElement = MapperTopLevelElements.parse(output)!!.first { it.id == "selectById" }
        val actualSelectBlock = output.substring(
            SelectionResolver.leadingGapStart(output, selectedElement.openStart),
            selectedElement.end,
        )
        assertEquals("internal relative indent comes from the host; the original two-space block prefix is restored", expectedSelectBlock, actualSelectBlock)
        assertTrue("the unselected insert block stays byte-for-byte", output.contains(blockById(INDENT_MAPPER, "insertUser")))
    }

    @Test
    fun `CRLF and CDATA content remain byte-for-byte through subtree de-indent and restore`() {
        val engine = RecordingEngine()
        val host = RecordingHost()
        val sink = RecordingSink()
        val scope = SelectionResolver.resolve(CDATA_MAPPER, islandRange(CDATA_MAPPER, "SELECT id, name"))

        val output = formatWithScope(CDATA_MAPPER, scope, engine, host, sink)

        assertEquals("the selected CRLF/CDATA block is restored verbatim", blockById(CDATA_MAPPER, "selectById"), blockById(output, "selectById"))
        assertTrue("Document CRLF line endings survive outside the XML host", output.contains("\r\n"))
        assertTrue("CDATA wrapper and content are conserved", output.contains(CDATA_CONTENT))
        assertTrue("unselected insert block survives verbatim", output.contains(blockById(CDATA_MAPPER, "insertUser")))
        assertEquals(1, host.fragments.size)
        assertFalse("the host receives the internal LF working copy, not a CRLF block", host.fragments[0].contains("\r\n"))
        assertTrue("the host still sees the CDATA content verbatim", host.fragments[0].contains(CDATA_CONTENT))
    }

    @Test
    fun `selection spanning two statements reforms both while resultMap and cache stay verbatim`() {
        val engine = RecordingEngine()
        val host = RecordingHost()
        val sink = RecordingSink()
        val selectIsland = MAPPER.indexOf(SELECT_ISLAND_NEEDLE)
        val insertClose = MAPPER.indexOf("</insert>") + "</insert>".length
        val scope = SelectionResolver.resolve(MAPPER, selectIsland..insertClose)

        val output = formatWithScope(MAPPER, scope, engine, host, sink)

        assertEquals(2, engine.calls.size)
        assertTrue(output.contains(blockById(MAPPER, "userResultMap")))
        assertTrue(output.contains(cacheBlock(MAPPER)))
        assertEquals(2, host.fragments.size)
    }

    @Test
    fun `selection inside a resultMap formats no SQL island and leaves statements untouched`() {
        val engine = RecordingEngine()
        val host = RecordingHost()
        val sink = RecordingSink()
        val property = MAPPER.indexOf("property=\"id\"")
        val scope = SelectionResolver.resolve(MAPPER, property..(property + 4))

        val output = formatWithScope(MAPPER, scope, engine, host, sink)

        assertEquals(0, engine.calls.size)
        assertEquals("a non-statement region changes no SQL or tag byte", MAPPER, output)
        assertTrue(output.contains(blockById(MAPPER, "selectById")))
        assertTrue(output.contains(blockById(MAPPER, "insertUser")))
    }

    @Test
    fun `WholeFile scope overload produces the same bytes as the legacy whole-file seam`() {
        val legacyEngine = RecordingEngine()
        val legacyHost = RecordingHost()
        val legacySink = RecordingSink()
        val legacyFormatter = MapperXmlFormatter(
            PureSqlStatementFormatter(legacyEngine, legacySink),
            legacyHost,
            failureSink = legacySink,
        )
        val legacy = legacyFormatter.format(MAPPER, XmlCodeStyle(), SqlCodeStyle())

        val scopedEngine = RecordingEngine()
        val scoped = formatWithScope(MAPPER, FormattingScope.WholeFile, scopedEngine, RecordingHost(), RecordingSink())

        assertEquals("explicit WholeFile scope must match the delegating legacy overload", legacy, scoped)
    }

    @Test
    fun `subtree backfill mismatch keeps the selected XML block and reports BACKFILL_MISMATCH`() {
        val engine = RecordingEngine()
        val sink = RecordingSink()
        // The fake host rewrites an anchored attribute value; token-anchored backfill must refuse
        // the formatted fragment and keep the original block instead of splicing a wrong slice.
        val tamperingHost = XmlFragmentHost { fragment ->
            fragment.replace("resultType=\"map\"", "resultType=\"renamed\"")
        }
        val scope = SelectionResolver.resolve(MAPPER, islandRange(MAPPER, SELECT_ISLAND_NEEDLE))
        val sqlFormatter = PureSqlStatementFormatter(engine, sink)
        val formatter = MapperXmlFormatter(sqlFormatter, tamperingHost, failureSink = sink)

        val output = formatter.format(MAPPER, XmlCodeStyle(), SqlCodeStyle(), sqlFormatter, FormatProgress.NONE, scope)

        assertTrue("the mismatched XML block keeps its original open tag", output.contains("<select id=\"selectById\" resultType=\"map\">"))
        assertTrue("the anchor mismatch is reported on the failure sink", sink.reports.contains(FailureCategory.BACKFILL_MISMATCH))
        assertTrue(output.contains(blockById(MAPPER, "insertUser")))
        assertTrue("the unselected island never reaches the engine", engine.calls.none { it.contains("INSERT") })
    }

    private fun formatWithScope(
        text: String,
        scope: FormattingScope,
        engine: RecordingEngine,
        host: XmlFragmentHost,
        sink: RecordingSink,
    ): String {
        val sqlFormatter = PureSqlStatementFormatter(engine, sink)
        val formatter = MapperXmlFormatter(sqlFormatter, host, failureSink = sink)
        return formatter.format(text, XmlCodeStyle(), SqlCodeStyle(), sqlFormatter, FormatProgress.NONE, scope)
    }

    private fun islandRange(text: String, needle: String): IntRange {
        val off = text.indexOf(needle)
        check(off >= 0) { "island not found: $needle" }
        return off..(off + 6)
    }

    private fun blockById(text: String, id: String): String {
        val el = MapperTopLevelElements.parse(text)!!.first { it.id == id }
        return text.substring(SelectionResolver.leadingGapStart(text, el.openStart), el.end)
    }

    private fun cacheBlock(text: String): String {
        val el = MapperTopLevelElements.parse(text)!!.first { it.name == "cache" }
        return text.substring(SelectionResolver.leadingGapStart(text, el.openStart), el.end)
    }

    private companion object {
        const val SELECT_ISLAND_NEEDLE = "SELECT  id,  name"
        const val SELECT_NEEDLE = "SELECT id, name"
        const val CDATA_CONTENT = "<![CDATA[SELECT id, name FROM users WHERE id = #{id}]]>"

        val CDATA_MAPPER = listOf(
            "<?xml version=\"1.0\" encoding=\"UTF-8\"?>",
            "<mapper namespace=\"com.example.Mapper\">",
            "  <select id=\"selectById\" resultType=\"map\">",
            "    $CDATA_CONTENT",
            "  </select>",
            "",
            "  <insert id=\"insertUser\" parameterType=\"com.example.User\">",
            "    INSERT INTO users (name) VALUES (#{name})",
            "  </insert>",
            "</mapper>",
        ).joinToString("\r\n")

        val INDENT_MAPPER = """
            <?xml version="1.0" encoding="UTF-8"?>
            <mapper namespace="com.example.Mapper">
              <select id="selectById" resultType="map">
              <if test="x != null">
              SELECT id, name FROM users WHERE id = #{id}
              </if>
              </select>

              <insert id="insertUser" parameterType="com.example.User">
              INSERT INTO users (name) VALUES (#{name})
              </insert>
            </mapper>
        """.trimIndent()

        val MAPPER = """
            <?xml version="1.0" encoding="UTF-8"?>
            <mapper namespace="com.example.Mapper">
                <resultMap id="userResultMap" type="com.example.User">
                    <id property="id" column="id"/>
                </resultMap>

                <cache eviction="LRU" flushInterval="60000" size="512"/>

                <select id="selectById" resultType="map">
                    SELECT  id,  name FROM  users WHERE id = #{id}
                </select>

                <insert id="insertUser" parameterType="com.example.User">
                    INSERT  INTO  users  (name)  VALUES (#{name})
                </insert>
            </mapper>
        """.trimIndent()
    }
}
