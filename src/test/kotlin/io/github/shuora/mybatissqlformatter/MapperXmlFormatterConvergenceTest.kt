package io.github.shuora.mybatissqlformatter

import io.github.shuora.mybatissqlformatter.sql.PureSqlStatementFormatter
import io.github.shuora.mybatissqlformatter.sql.SqlIslandOutcome
import io.github.shuora.mybatissqlformatter.sql.WholeStatementSqlEngine
import io.github.shuora.mybatissqlformatter.style.SqlCodeStyle
import io.github.shuora.mybatissqlformatter.style.XmlCodeStyle
import io.github.shuora.mybatissqlformatter.xml.XmlFragmentHost
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

/**
 * Issue #76 (spec #73): fixed-point convergence pass count. A first pass whose output equals its
 * input short-circuits; text that still moves converges in at most three passes.
 */
class MapperXmlFormatterConvergenceTest {

    private val xmlStyle = XmlCodeStyle()
    private val sqlStyle = SqlCodeStyle()

    private class CountingHost : XmlFragmentHost {
        var calls = 0
        override fun formatFragment(fragment: String): String? {
            calls++
            return fragment
        }
    }

    private class ScriptedEngine(private val transform: (String) -> String) : WholeStatementSqlEngine {
        var calls = 0
        override fun formatIsland(sql: String): SqlIslandOutcome {
            calls++
            return SqlIslandOutcome.Available(transform(sql), "Generic")
        }
    }

    private fun formatter(
        engine: WholeStatementSqlEngine,
        host: XmlFragmentHost,
        converge: Boolean,
    ): MapperXmlFormatter = MapperXmlFormatter(
        PureSqlStatementFormatter(engine),
        host,
        convergeToFixedPoint = converge,
    )

    @Test
    fun alreadyFormattedMapperCostsOnePassWhenConvergenceEnabled() {
        val host = CountingHost()
        val engine = ScriptedEngine { it }
        val formatter = formatter(engine, host, converge = true)

        val output = formatter.format(MAPPER, xmlStyle, sqlStyle)

        assertEquals(MAPPER, output)
        assertEquals("clean input must be formatted in exactly one pass", 1, host.calls)
    }

    @Test
    fun movingInputConvergesOnSecondPassAndStaysNoopAfterwards() {
        val host = CountingHost()
        val engine = ScriptedEngine { sql ->
            if (sql.contains('\n')) sql else "SELECT\n    1"
        }
        val formatter = formatter(engine, host, converge = true)

        val first = formatter.format(MAPPER, xmlStyle, sqlStyle)

        assertNotEquals(MAPPER, first)
        assertEquals("one moving pass plus one confirming pass", 2, host.calls)

        host.calls = 0
        engine.calls = 0
        val second = formatter.format(first, xmlStyle, sqlStyle)
        assertEquals("converged output must short-circuit to one pass", 1, host.calls)
        assertEquals(first, second)
    }

    @Test
    fun alwaysMovingInputStopsAtThreePasses() {
        val host = CountingHost()
        val engine = ScriptedEngine { sql -> "$sql -- move" }
        val formatter = formatter(engine, host, converge = true)

        formatter.format(MAPPER, xmlStyle, sqlStyle)

        assertEquals("convergence cap stays at three passes", 3, host.calls)
        assertEquals(3, engine.calls)
    }

    @Test
    fun disabledConvergenceAlwaysRunsOnePass() {
        val host = CountingHost()
        val engine = ScriptedEngine { sql -> "$sql -- move" }
        val formatter = formatter(engine, host, converge = false)

        formatter.format(MAPPER, xmlStyle, sqlStyle)

        assertEquals(1, host.calls)
        assertEquals(1, engine.calls)
    }

    private companion object {
        val MAPPER = """
            <mapper namespace="com.example.Mapper">
                <select id="selectOne">SELECT 1</select>
            </mapper>
        """.trimIndent()
    }
}