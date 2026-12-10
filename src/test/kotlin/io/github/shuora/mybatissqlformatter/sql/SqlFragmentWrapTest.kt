package io.github.shuora.mybatissqlformatter.sql

import io.github.shuora.mybatissqlformatter.failure.FailureCategory
import io.github.shuora.mybatissqlformatter.failure.FailureSink
import io.github.shuora.mybatissqlformatter.style.SqlCodeStyle
import io.github.shuora.mybatissqlformatter.test.PlaceholderConservation
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure JUnit4 orchestration tests for issue #25 ("`<sql>` 片段包裹格式化", ADR-0016 §12). The
 * platform SQL formatter stays hidden behind [SqlIslandEngine]; these cover the IDE-free wrap /
 * extract / fallback rules without a Project, PSI or `CodeStyleSettings` (ADR-0004 §1):
 *
 *  * a plain column-list fragment reaches the engine only inside a synthetic
 *    `SELECT <fragment> FROM dual` document, and the wrapper prefix / suffix are stripped by edge
 *    anchors, never by a global replace;
 *  * the fragment's own `dual` token survives verbatim alongside the stripped wrapper;
 *  * placeholders are masked before the wrap and restored verbatim after extraction;
 *  * a non-column-list fragment (WHERE slice, full statement) fails safe: the original body is
 *    kept byte-for-byte, no half-reformatted slice is applied, and the degradation reaches the
 *    [FailureSink] under the mapped category;
 *  * a fragment carrying a supported dynamic tag goes through the dynamic statement island path and
 *    is never wrapped;
 *  * a second format pass is byte-for-byte stable.
 *
 * Real platform formatting fidelity and checked-in golden output live in
 * [SqlFragmentWrapPlatformTest].
 */
class SqlFragmentWrapTest {

    private val style = SqlCodeStyle()

    private class RecordingSink {
        val events = mutableListOf<Event>()

        fun sink(): FailureSink = FailureSink { category, detail ->
            synchronized(events) { events += Event(category, detail) }
        }

        fun single(): Event = events.single()

        data class Event(val category: FailureCategory, val detail: String?)
    }

    private class RecordingEngine(
        private val override: SqlIslandOutcome? = null,
    ) : SqlIslandEngine {
        val calls = mutableListOf<String>()

        override fun formatIsland(sql: String): SqlIslandOutcome {
            calls += sql
            return override ?: SqlIslandOutcome.Available(canonical(sql), "Generic")
        }

        private fun canonical(sql: String): String =
            Regex("\\s+").replace(sql.trim(), " ")
    }

    @Test
    fun `column-list fragment is wrapped and the select-list is extracted without wrapper residue`() {
        val input = mapper("id,  user_name,   email")
        val engine = RecordingEngine()
        val formatter = PureSqlStatementFormatter(engine)

        val output = formatter.formatMapper(input, style)

        assertEquals("one wrapped synthetic document per plain <sql> fragment", 1, engine.calls.size)
        assertEquals("SELECT id,  user_name,   email FROM dual", engine.calls.single())
        assertEquals("id, user_name, email", bodyOf(output, "cols"))
        assertFalse("wrapper suffix FROM dual must be stripped", output.contains("FROM dual", ignoreCase = true))
        assertFalse("wrapper prefix SELECT must be stripped", WRAPPED_SELECT_WORD.containsMatchIn(output))
    }

    @Test
    fun `fragment's own dual token survives while the wrapper dual is stripped`() {
        val input = mapper("id, dual", id = "dual-column")
        val engine = RecordingEngine()
        val formatter = PureSqlStatementFormatter(engine)

        val output = formatter.formatMapper(input, style)

        assertEquals("id, dual", bodyOf(output, "dual-column"))
        assertTrue("the fragment's own dual token must stay anchored", output.contains("dual"))
        assertFalse("only the wrapper suffix may mention FROM dual", output.contains("FROM dual", ignoreCase = true))
    }

    @Test
    fun `placeholder in a fragment is masked for the engine and restored verbatim`() {
        val body = "id, #{name}, email"
        val input = mapper(body)
        val engine = RecordingEngine()
        val formatter = PureSqlStatementFormatter(engine)

        val output = formatter.formatMapper(input, style)

        assertEquals("SELECT id, _MsfPh0000_, email FROM dual", engine.calls.single())
        assertEquals("id, #{name}, email", bodyOf(output, "cols"))
        PlaceholderConservation.assertConserved("wrapped <sql> fragment", input, output)
    }

    @Test
    fun `where fragment is kept verbatim and reported as SQL_PARSE_FAILED once`() {
        val sink = RecordingSink()
        val engine = RecordingEngine(
            SqlIslandOutcome.Available("SELECT where a = 1 FROM dual", "Generic"),
        )
        val formatter = PureSqlStatementFormatter(engine, sink.sink())
        val input = mapper("where a = #{a}", id = "where-clause")

        val output = formatter.formatMapper(input, style)

        assertEquals("non-column-list fragment must keep its original bytes", input, output)
        assertTrue("placeholder inside the fallback fragment survives untouched", output.contains("#{a}"))
        val event = sink.single()
        assertEquals(FailureCategory.SQL_PARSE_FAILED, event.category)
        assertTrue("detail explains the fragment was kept verbatim", event.detail!!.contains("select list", ignoreCase = true))
    }

    @Test
    fun `backfill anchor mismatch on the extracted list keeps the original and reports BACKFILL_MISMATCH`() {
        val sink = RecordingSink()
        // The engine reformats the wrapped fragment with one fewer column: token count mismatch at
        // the anchor -> the whole fragment stays untouched.
        val engine = RecordingEngine(SqlIslandOutcome.Available("SELECT id FROM dual", "Generic"))
        val formatter = PureSqlStatementFormatter(engine, sink.sink())
        val input = mapper("id, name")

        val output = formatter.formatMapper(input, style)

        assertEquals(input, output)
        val event = sink.single()
        assertEquals(FailureCategory.BACKFILL_MISMATCH, event.category)
        assertTrue("backfill reason message travels on the detail", event.detail!!.startsWith("Backfill anchor failed:"))
    }

    @Test
    fun `fragment placeholder restore failure keeps the original and reports BACKFILL_MISMATCH once`() {
        val sink = RecordingSink()
        val engine = RecordingEngine()
        val raw = "id, #{name}, email"

        val reformed = SqlFragmentReformer.reform(
            engine = engine,
            raw = raw,
            sink = sink.sink(),
            restore = { _, _ -> null },
        )

        assertEquals("restore failure fails safe to the original fragment", null, reformed)
        val event = sink.single()
        assertEquals(FailureCategory.BACKFILL_MISMATCH, event.category)
        assertTrue("detail locates the placeholder restore stage", event.detail!!.contains("placeholder", ignoreCase = true))
    }

    @Test
    fun `unavailable engine on a fragment degrades to SQL_UNAVAILABLE and keeps the body`() {
        val sink = RecordingSink()
        val engine = RecordingEngine(
            SqlIslandOutcome.Unavailable("SQL_LANGUAGE_MISSING", "Database Tools and SQL plugin is absent."),
        )
        val formatter = PureSqlStatementFormatter(engine, sink.sink())
        val input = mapper("id, name")

        val output = formatter.formatMapper(input, style)

        assertEquals(input, output)
        val event = sink.single()
        assertEquals(FailureCategory.SQL_UNAVAILABLE, event.category)
    }

    @Test
    fun `fragment carrying a dynamic tag follows the dynamic island path and is not wrapped`() {
        val sink = RecordingSink()
        val engine = RecordingEngine()
        val formatter = PureSqlStatementFormatter(engine, sink.sink())
        val input = """
            <mapper namespace="com.example.UserMapper">
                <sql id="cols"><if test="x != null">id, name</if></sql>
            </mapper>
        """.trimIndent()

        val output = formatter.formatMapper(input, style)

        assertEquals("the carved island reaches the engine bare, without the SELECT wrapper", listOf("id, name"), engine.calls)
        assertTrue("dynamic open tag and its test attribute survive byte-for-byte", output.contains("""<if test="x != null">"""))
        assertTrue(output.contains("</if>"))
        assertTrue("dynamic-route fragment records no wrap failure", sink.events.isEmpty())

        val second = formatter.formatMapper(output, style)
        assertEquals("second pass is byte-for-byte stable", output, second)
    }

    @Test
    fun `full-statement fragment is kept verbatim rather than half-reformatted`() {
        val sink = RecordingSink()
        val engine = RecordingEngine(
            SqlIslandOutcome.Available("SELECT select id from users FROM dual", "Generic"),
        )
        val formatter = PureSqlStatementFormatter(engine, sink.sink())
        val input = mapper("select id from users", id = "full-statement")

        val output = formatter.formatMapper(input, style)

        assertEquals(input, output)
        assertEquals(FailureCategory.SQL_PARSE_FAILED, sink.single().category)
    }

    @Test
    fun `second format pass on a wrapped column list is byte-for-byte stable`() {
        val input = mapper("id,  user_name,   email")
        val engine = RecordingEngine()
        val formatter = PureSqlStatementFormatter(engine)

        val first = formatter.formatMapper(input, style)
        val second = formatter.formatMapper(first, style)

        assertEquals(first, second)
    }

    private fun mapper(body: String, id: String = "cols"): String = """
        <mapper namespace="com.example.UserMapper">
            <sql id="$id">$body</sql>
        </mapper>
    """.trimIndent()

    private fun bodyOf(mapperText: String, id: String): String {
        val open = Regex("""<sql\b[^>]*\bid\s*=\s*"$id"[^>]*>""").find(mapperText)
            ?: error("open <sql> tag with id '$id' not found")
        val close = mapperText.indexOf("</sql>", open.range.last + 1)
        return mapperText.substring(open.range.last + 1, close)
    }

    private companion object {
        val WRAPPED_SELECT_WORD = Regex("""\bSELECT\b""", RegexOption.IGNORE_CASE)
    }
}
