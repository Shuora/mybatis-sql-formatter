package io.github.shuora.mybatissqlformatter.progress

import com.intellij.openapi.progress.ProcessCanceledException
import io.github.shuora.mybatissqlformatter.sql.PureSqlStatementFormatter
import io.github.shuora.mybatissqlformatter.sql.SqlIslandEngine
import io.github.shuora.mybatissqlformatter.sql.SqlIslandOutcome
import io.github.shuora.mybatissqlformatter.sql.BatchedSqlIslandEngine
import io.github.shuora.mybatissqlformatter.style.SqlCodeStyle
import io.github.shuora.mybatissqlformatter.xml.XmlFragmentHost
import io.github.shuora.mybatissqlformatter.xml.XmlLayerFormatter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure-JUnit coverage for issue #30 progress seam: phase and fraction reporting, position-aligned
 * batch outcomes, cooperative-cancellation propagation, and the XML Layer checkpoint/phase. No
 * Project, PSI or indicator is involved; the [FormatProgress] recording stands in for the platform
 * [com.intellij.openapi.progress.ProgressIndicator].
 */
class FormatProgressPureTest {

    private val style = SqlCodeStyle()

    @Test
    fun `progress reports sql phase, island fraction and one batch per chunk`() {
        val progress = RecordingProgress()
        val engine = RecordingBatchedEngine()
        val formatter = PureSqlStatementFormatter(engine)

        formatter.formatMapper(MAPPER, style, progress)

        assertEquals(listOf("Formatting SQL islands"), progress.phases)
        assertEquals("one batch call for the two eligible islands", 1, engine.batches.size)
        assertEquals(
            "batch carries eligible island bodies in document order",
            listOf(
                "select  id  from  users",
                "insert  into  t (id) values (_MsfPh0000_)",
            ),
            engine.batches.single(),
        )
        assertEquals("fraction reaches the eligible island count", 2, progress.updates.last().first)
        assertEquals(2, progress.updates.last().second)
        assertTrue("deferred statement body must not reach the engine", engine.batches.single().none { it.contains("<if") })
    }

    @Test
    fun `cancellation checkpoint throws process canceled exception and abandons partial output`() {
        val progress = RecordingProgress(cancelAfter = 2)
        val engine = RecordingBatchedEngine()
        val formatter = PureSqlStatementFormatter(engine)

        var thrown: ProcessCanceledException? = null
        try {
            formatter.formatMapper(MAPPER, style, progress)
        } catch (e: ProcessCanceledException) {
            thrown = e
        }

        assertTrue("second checkpoint must surface cooperative cancellation", thrown != null)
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

        // Dynamic islands go through the single-island seam even on a batch-capable fake; only
        // pure-island chunks are recorded as batch calls by this test.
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
