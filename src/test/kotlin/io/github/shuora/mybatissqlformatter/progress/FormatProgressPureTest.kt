package io.github.shuora.mybatissqlformatter.progress

import com.intellij.openapi.progress.ProcessCanceledException
import io.github.shuora.mybatissqlformatter.MapperXmlFormatter
import io.github.shuora.mybatissqlformatter.failure.FailureSink
import io.github.shuora.mybatissqlformatter.sql.BatchedSqlIslandEngine
import io.github.shuora.mybatissqlformatter.sql.PureSqlStatementFormatter
import io.github.shuora.mybatissqlformatter.sql.SqlIslandEngine
import io.github.shuora.mybatissqlformatter.sql.SqlIslandOutcome
import io.github.shuora.mybatissqlformatter.style.SqlCodeStyle
import io.github.shuora.mybatissqlformatter.style.XmlCodeStyle
import io.github.shuora.mybatissqlformatter.xml.XmlFragmentHost
import io.github.shuora.mybatissqlformatter.xml.XmlLayerFormatter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure-JUnit coverage for issue #30 progress seam: phase and fraction reporting, position-aligned
 * batch outcomes, cooperative-cancellation propagation, and the XML Layer checkpoint/phase. No
 * Project, PSI or indicator is involved; the [FormatProgress] recording stands in for the platform
 * [com.intellij.openapi.progress.ProgressIndicator]. Ticket #45 drives the assembly through the
 * [MapperXmlFormatter] seam; dynamic tags no longer skip the engine, their structural segments join
 * the same batch in document order.
 */
class FormatProgressPureTest {

    private val style = SqlCodeStyle()
    private val xmlStyle = XmlCodeStyle()

    @Test
    fun `progress reports sql phase, island fraction and one batch per chunk`() {
        val progress = RecordingProgress()
        val engine = RecordingBatchedEngine()

        MapperXmlFormatter(PureSqlStatementFormatter(engine), RecordingHost(), FailureSink.NONE, progress)
            .format(MAPPER, xmlStyle, style)

        assertEquals(listOf("Formatting XML layout", "Formatting SQL islands"), progress.phases)
        assertEquals("one batch call for the three statements", 1, engine.batches.size)
        // Issue #55: the batch carries one entry per statement; the `dynamic` statement is assembled
        // from its two structural segments, so the island inventory is unchanged.
        val islands = engine.batches.single()
            .flatMap { io.github.shuora.mybatissqlformatter.sql.SqlIslandReformer.splitStatementInput(it) }
            .map { it.trim() }
        assertEquals(
            "batch carries segment bodies in document order",
            listOf(
                "select  id  from  users",
                "insert  into  t (id) values (_MsfPh0000_)",
                "and name = _MsfPh0000_",
                "select 1",
            ),
            islands,
        )
        assertEquals("fraction reaches the segment count", 4, progress.updates.last().first)
        assertEquals(4, progress.updates.last().second)
        assertTrue("tag markup must not reach the engine", engine.batches.single().none { it.contains("<if") })
    }

    @Test
    fun `cancellation checkpoint throws process canceled exception and abandons partial output`() {
        val progress = RecordingProgress(cancelAfter = 1)
        val engine = RecordingBatchedEngine()

        var thrown: ProcessCanceledException? = null
        try {
            MapperXmlFormatter(PureSqlStatementFormatter(engine), RecordingHost(), FailureSink.NONE, progress)
                .format(MAPPER, xmlStyle, style)
        } catch (e: ProcessCanceledException) {
            thrown = e
        }

        assertTrue("the checkpoint must surface cooperative cancellation", thrown != null)
        assertTrue("batch call stopped at the cancelled chunk", engine.batches.size <= 1)
    }

    @Test
    fun `xml layer reports its phase and checks the checkpoint before the detached reformat`() {
        val progress = RecordingProgress()
        val host = RecordingHost()
        XmlLayerFormatter(host, progress = progress).format(MAPPER)

        assertEquals(listOf("Formatting XML layout"), progress.phases)
        assertTrue("checkpoint runs before the platform host is called", progress.checkpoints >= 1)
        assertEquals(1, host.seen.size)
    }

    private class RecordingProgress(
        var cancelAfter: Int = Int.MAX_VALUE,
    ) : FormatProgress {
        val phases = mutableListOf<String>()
        val updates = mutableListOf<Pair<Int, Int>>()
        var checkpoints = 0

        override fun checkCancelled() {
            checkpoints++
            if (checkpoints >= cancelAfter) throw ProcessCanceledException()
        }

        override fun setPhase(name: String) {
            phases += name
        }

        override fun update(done: Int, total: Int) {
            updates += done to total
        }
    }

    private class RecordingBatchedEngine : BatchedSqlIslandEngine {
        val batches = mutableListOf<List<String>>()

        override fun formatIsland(sql: String): SqlIslandOutcome =
            SqlIslandOutcome.Available(sql, "Generic")

        override fun formatBatch(sqls: List<String>): List<SqlIslandOutcome> {
            batches += sqls
            return sqls.map { SqlIslandOutcome.Available(it, "Generic") }
        }
    }

    private class RecordingHost : XmlFragmentHost {
        val seen = mutableListOf<String>()

        override fun formatFragment(fragment: String): String? {
            seen += fragment
            return fragment
        }
    }

    private companion object {
        val MAPPER = """
            <mapper namespace="com.example.UserMapper">
                <select id="selectAll">select  id  from  users</select>
                <insert id="insertUser">insert  into  t (id) values (#{id})</insert>
                <select id="dynamic"><if test="name != null">and name = #{name}</if>select 1</select>
            </mapper>
        """.trimIndent()
    }
}
