package io.github.shuora.mybatissqlformatter.dynamic

import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.util.Computable
import io.github.shuora.mybatissqlformatter.MapperXmlFormatter
import io.github.shuora.mybatissqlformatter.failure.FailureCategory
import io.github.shuora.mybatissqlformatter.failure.FailureSink
import io.github.shuora.mybatissqlformatter.platform.MybatisPlatformTestBase
import io.github.shuora.mybatissqlformatter.sql.PureSqlStatementFormatter
import io.github.shuora.mybatissqlformatter.sql.SqlIslandEngine
import io.github.shuora.mybatissqlformatter.sql.SqlIslandOutcome
import io.github.shuora.mybatissqlformatter.sql.TempSqlDocumentFormatter
import io.github.shuora.mybatissqlformatter.sql.TempSqlSqlIslandEngine
import io.github.shuora.mybatissqlformatter.sql.WholeStatementSqlEngine
import io.github.shuora.mybatissqlformatter.style.SqlCodeStyle
import io.github.shuora.mybatissqlformatter.style.XmlCodeStyle
import io.github.shuora.mybatissqlformatter.xml.PlatformXmlFragmentHost
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue

/**
 * Platform tests for tickets #65 / #66 / #67 (spec #64): whole-statement platform layout for every
 * Statement Element, ghost fragments and derived-table columns, and statement-level fallback /
 * restore failure paths. Expected fallback output is compared against the engine path that does
 * not implement [WholeStatementSqlEngine] (the 0.4.x own rules), never hand-written.
 */
class WholeStatementPlatformTest : MybatisPlatformTestBase() {

    private val xmlStyle = XmlCodeStyle()
    private val sqlStyle = SqlCodeStyle()

    private val markerPattern = Regex("""/\*__MSFTAG\d*_\d+__\*/""")

    private class CorruptingWholeEngine(
        private val delegate: TempSqlSqlIslandEngine,
        private val corrupt: (String) -> String?,
    ) : WholeStatementSqlEngine {
        var calls = 0

        override fun formatIsland(sql: String): SqlIslandOutcome {
            calls++
            val result = delegate.formatIsland(sql)
            if (result !is SqlIslandOutcome.Available) return result
            val corrupted = corrupt(result.formattedText) ?: return result
            return result.copy(formattedText = corrupted)
        }
    }

    private class UnavailableWholeEngine : WholeStatementSqlEngine {
        var calls = 0

        override fun formatIsland(sql: String): SqlIslandOutcome {
            calls++
            return SqlIslandOutcome.Unavailable("SQL_LANGUAGE_MISSING", "simulated unavailable formatter")
        }
    }

    private class LegacyEngine(
        private val transform: (String) -> String = { it },
    ) : SqlIslandEngine {
        override fun formatIsland(sql: String): SqlIslandOutcome =
            SqlIslandOutcome.Available(transform(sql), "Generic")
    }

    private fun format(
        engine: SqlIslandEngine,
        mapper: String,
        converge: Boolean = true,
        failureSink: FailureSink = FailureSink.NONE,
        outcomes: MutableList<PureSqlStatementFormatter.StatementLayoutOutcome>? = null,
    ): String {
        val sink = outcomes ?: mutableListOf()
        val sqlFormatter = PureSqlStatementFormatter(engine, failureSink, statementOutcomeSink = { sink += it })
        val formatter = MapperXmlFormatter(
            sqlFormatter,
            PlatformXmlFragmentHost(project),
            failureSink = failureSink,
            convergeToFixedPoint = converge,
        )
        return WriteCommandAction.runWriteCommandAction(project, Computable {
            formatter.format(mapper, xmlStyle, sqlStyle)
        })
    }

    private fun xmlOnly(mapper: String): String {
        val formatter = MapperXmlFormatter(xmlHost = PlatformXmlFragmentHost(project))
        return WriteCommandAction.runWriteCommandAction(project, Computable {
            formatter.format(mapper, xmlStyle, sqlStyle)
        })
    }

    private fun mapper(body: String): String = """
        |<?xml version="1.0" encoding="UTF-8"?>
        |<!DOCTYPE mapper PUBLIC "-//mybatis.org//DTD Mapper 3.0//EN" "http://mybatis.org/dtd/mybatis-3-mapper.dtd">
        |<mapper namespace="test.q">
        |$body
        |</mapper>
    """.trimMargin()

    private fun assertAllMainPath(outcomes: List<PureSqlStatementFormatter.StatementLayoutOutcome>) {
        assertTrue("expected at least one statement outcome", outcomes.isNotEmpty())
        assertTrue(
            "every statement must take the platform whole-statement path, got $outcomes",
            outcomes.all {
                it.path == PureSqlStatementFormatter.StatementLayoutPath.PLATFORM_WHOLE_STATEMENT &&
                    it.fallbackReason == null
            },
        )
    }

    private fun column(line: String): Int = line.takeWhile { it == ' ' || it == '\t' }.length

    private fun indexOfLine(lines: List<String>, from: Int = 0, block: (String) -> Boolean): Int =
        lines.withIndex().drop(from).firstOrNull { block(it.value) }?.index
            ?: error("line not found from index $from in:\n${lines.joinToString("\n")}")

    fun testIfOnlySelectWithoutJoinTakesMainPathAndIsStable() {
        val input = mapper(
            """
            |    <select id="q">
            |        select id, name from users
            |        <where>
            |            <if test="name != null">
            |                and name = #{name}
            |            </if>
            |        </where>
            |    </select>
            """.trimMargin(),
        )
        val outcomes = mutableListOf<PureSqlStatementFormatter.StatementLayoutOutcome>()
        val out = format(TempSqlSqlIslandEngine(project), input, outcomes = outcomes)

        if (!TempSqlDocumentFormatter.isSqlSupportPresent()) {
            assertEquals(xmlOnly(input), out)
            return
        }
        assertAllMainPath(outcomes)
        assertTrue("platform layout must differ from the messy input", out != input)
        assertFalse("markers must not leak into the mapper", out.contains("__MSFTAG"))
        assertTrue(out.contains("name = #{name}"))
        assertTrue("main path output differs from XML-only composition", xmlOnly(input) != out)

        val second = format(TempSqlSqlIslandEngine(project), out)
        assertEquals("second format pass must be byte-for-byte stable", out, second)
    }

    fun testDerivedTableWhereIfForeachFollowPlatformColumns() {
        val input = mapper(
            """
            |    <select id="q">
            |        select a.id
            |        from a
            |        inner join (
            |            select b.id
            |            from b
            |            <where>
            |                <if test="x != null">
            |                    and b.x = #{x}
            |                </if>
            |                <if test="ids != null">
            |                    and b.id in
            |                    <foreach item="id" collection="ids" open="(" separator="," close=")">
            |                        #{id}
            |                    </foreach>
            |                </if>
            |            </where>
            |        ) d on d.id = a.id
            |        <where>
            |            <if test="y != null">
            |                and a.y = #{y}
            |            </if>
            |        </where>
            |    </select>
            """.trimMargin(),
        )
        val outcomes = mutableListOf<PureSqlStatementFormatter.StatementLayoutOutcome>()
        val out = format(TempSqlSqlIslandEngine(project), input, outcomes = outcomes)

        if (!TempSqlDocumentFormatter.isSqlSupportPresent()) {
            assertEquals(xmlOnly(input), out)
            return
        }
        assertAllMainPath(outcomes)
        val lines = out.lines()
        val joinIndex = indexOfLine(lines) { it.trimStart().startsWith("inner join") }
        val derivedFromIndex = indexOfLine(lines, joinIndex) { it.trimStart().startsWith("from ") }
        val derivedWhereIndex = indexOfLine(lines, derivedFromIndex) { it.trimStart() == "<where>" }
        val firstWhereClose = indexOfLine(lines, derivedWhereIndex) { it.trimStart() == "</where>" }
        val topFromIndex = indexOfLine(lines) { it.trimStart().startsWith("from ") }
        val topWhereIndex = indexOfLine(lines, firstWhereClose + 1) { it.trimStart() == "<where>" }

        assertEquals(
            "derived <where> aligns with the derived from clause",
            column(lines[derivedFromIndex]),
            column(lines[derivedWhereIndex]),
        )
        assertEquals(
            "derived </where> aligns with its open tag",
            column(lines[derivedWhereIndex]),
            column(lines[firstWhereClose]),
        )
        assertEquals(
            "top-level <where> aligns with the statement from clause",
            column(lines[topFromIndex]),
            column(lines[topWhereIndex]),
        )
        for (i in derivedWhereIndex until firstWhereClose) {
            val trimmed = lines[i].trimStart()
            if (trimmed.startsWith("<if ") || trimmed.startsWith("</if>") || trimmed.startsWith("<foreach ") || trimmed.startsWith("</foreach>")) {
                assertTrue("nested dynamic tag stays right of derived <where>", column(lines[i]) > column(lines[derivedWhereIndex]))
            }
        }
        val joinLine = lines[joinIndex]
        assertTrue("platform keeps '(' + subquery on the join line: $joinLine", joinLine.contains("(select "))
        val selectColumn = column(joinLine) + joinLine.indexOf("select ")
        assertTrue("derived select sits right of inner join", selectColumn > column(joinLine))
        assertEquals("second format pass must be byte-for-byte stable", out, format(TempSqlSqlIslandEngine(project), out))
    }

    fun testGhostClausesSetTrimForeachRetainTagsAndOverridesWithoutMarkers() {
        val input = mapper(
            """
            |    <update id="u">
            |        update t
            |        <set>
            |            <if test="a != null">a = #{a},</if>
            |            <if test="b != null">b = #{b},</if>
            |        </set>
            |        where id = #{id}
            |    </update>
            |    <select id="g">
            |        select id from t
            |        <where>
            |            <trim prefix="(" suffix=")" prefixOverrides="or | and ">
            |                <if test="x != null">or x = #{x}</if>
            |                <if test="y != null">and y = #{y}</if>
            |            </trim>
            |            <if test="ids != null">
            |                and id in
            |                <foreach item="id" collection="ids" open="(" separator="," close=")">
            |                    #{id}
            |                </foreach>
            |            </if>
            |        </where>
            |    </select>
            """.trimMargin(),
        )
        val outcomes = mutableListOf<PureSqlStatementFormatter.StatementLayoutOutcome>()
        val out = format(TempSqlSqlIslandEngine(project), input, outcomes = outcomes)

        if (!TempSqlDocumentFormatter.isSqlSupportPresent()) {
            assertEquals(xmlOnly(input), out)
            return
        }
        assertAllMainPath(outcomes)
        assertFalse("ghost marker comments must not leak", out.contains("__MSFTAG"))
        for (tag in listOf("<set>", "</set>", "<trim prefix=\"(\" suffix=\")\" prefixOverrides=\"or | and \">", "<foreach ")) {
            assertTrue("ghost-bearing tag kept: $tag", out.contains(tag))
        }
        assertTrue("where leading override token is reinserted", Regex("""\bor x = #\{x\}""").containsMatchIn(out))
        assertTrue("trim leading override token is reinserted", Regex("""\band y = #\{y\}""").containsMatchIn(out))
        assertFalse("no duplicated where clause token", out.contains("where where"))
        assertFalse("no duplicated set clause token", out.contains("set set"))
        assertEquals("second format pass must be byte-for-byte stable", out, format(TempSqlSqlIslandEngine(project), out))
    }

    fun testEveryStatementElementTakesTheWholeStatementPath() {
        val input = mapper(
            """
            |    <sql id="cols">id, name</sql>
            |    <select id="s">
            |        select <include refid="cols"/> from t where id = #{id}
            |    </select>
            |    <insert id="i">
            |        insert into t (id, name) values (#{id}, #{name})
            |        <selectKey keyProperty="id" resultType="long" order="AFTER">select last_insert_id()</selectKey>
            |    </insert>
            |    <update id="u">
            |        update t set name = #{name} where id = #{id}
            |    </update>
            |    <delete id="d">
            |        delete from t where id = #{id}
            |    </delete>
            """.trimMargin(),
        )
        val outcomes = mutableListOf<PureSqlStatementFormatter.StatementLayoutOutcome>()
        val out = format(TempSqlSqlIslandEngine(project), input, outcomes = outcomes)

        if (!TempSqlDocumentFormatter.isSqlSupportPresent()) {
            assertEquals(xmlOnly(input), out)
            return
        }
        assertAllMainPath(outcomes)
        assertTrue("select, sql, insert+selectKey, update, delete all reported outcomes: ${outcomes.size}", outcomes.size >= 5)
        for (id in listOf("cols", "s", "i", "u", "d")) {
            assertTrue("statement '$id' kept", out.contains("id=\"$id\""))
        }
        assertTrue(out.contains("<selectKey"))
        assertFalse("markers must not leak", out.contains("__MSFTAG"))
        assertEquals("second format pass must be byte-for-byte stable", out, format(TempSqlSqlIslandEngine(project), out))
    }

    fun testUnavailableWholeFormatterFallsBackToLegacyRulesWithItsReason() {
        val input = mapper(
            """
            |    <select id="q">
            |        select a.id
            |        from a
            |        <where>
            |            <if test="x != null">and a.x = #{x}</if>
            |        </where>
            |    </select>
            """.trimMargin(),
        )
        val outcomes = mutableListOf<PureSqlStatementFormatter.StatementLayoutOutcome>()
        val whole = UnavailableWholeEngine()
        val wholeOut = format(whole, input, converge = false, outcomes = outcomes)
        val legacyOut = format(LegacyEngine(), input, converge = false)

        assertEquals("fallback output equals the legacy own-rule output", legacyOut, wholeOut)
        assertEquals(
            listOf(PureSqlStatementFormatter.StatementLayoutOutcome(
                PureSqlStatementFormatter.StatementLayoutPath.OWN_RULE_FALLBACK,
                "SQL_LANGUAGE_MISSING",
            )),
            outcomes,
        )
        assertTrue("whole-statement engine was called", whole.calls >= 1)
    }

    fun testBrokenMarkersFallBackToLegacyRulesAndOnlyAffectThatStatement() {
        val first = """
            |    <select id="bad">
            |        select a.id
            |        from a
            |        <where>
            |            <if test="x != null">and a.x = #{x}</if>
            |        </where>
            |    </select>
        """.trimMargin()
        val second = """
            |    <select id="good">
            |        select id
            |        from good_table
            |    </select>
        """.trimMargin()
        val corrupt: (String) -> String? = { text ->
            markerPattern.replaceFirst(text, "").takeIf { it != text }
        }

        if (!TempSqlDocumentFormatter.isSqlSupportPresent()) {
            assertEquals(xmlOnly(mapper(first)), format(CorruptingWholeEngine(TempSqlSqlIslandEngine(project), corrupt), mapper(first), converge = false))
            return
        }

        val singleOutcomes = mutableListOf<PureSqlStatementFormatter.StatementLayoutOutcome>()
        val wholeSingle = format(
            CorruptingWholeEngine(TempSqlSqlIslandEngine(project), corrupt),
            mapper(first),
            converge = false,
            outcomes = singleOutcomes,
        )
        val legacySingle = format(LegacyEngine(), mapper(first), converge = false)
        assertEquals("marker-broken statement equals legacy own-rule output", legacySingle, wholeSingle)
        assertEquals(
            listOf(PureSqlStatementFormatter.StatementLayoutOutcome(
                PureSqlStatementFormatter.StatementLayoutPath.OWN_RULE_FALLBACK,
                "MARKER_INVENTORY",
            )),
            singleOutcomes,
        )

        val mixedOutcomes = mutableListOf<PureSqlStatementFormatter.StatementLayoutOutcome>()
        val mixedEngine = CorruptingWholeEngine(TempSqlSqlIslandEngine(project), corrupt)
        val mixed = format(mixedEngine, mapper(first + "\n" + second), converge = false, outcomes = mixedOutcomes)
        if (TempSqlDocumentFormatter.isSqlSupportPresent()) {
            assertEquals(2, mixedOutcomes.size)
            assertEquals(PureSqlStatementFormatter.StatementLayoutPath.OWN_RULE_FALLBACK, mixedOutcomes[0].path)
            assertEquals("MARKER_INVENTORY", mixedOutcomes[0].fallbackReason)
            assertEquals(PureSqlStatementFormatter.StatementLayoutPath.PLATFORM_WHOLE_STATEMENT, mixedOutcomes[1].path)
            assertEquals(null, mixedOutcomes[1].fallbackReason)
            assertTrue("good sibling statement kept", mixed.contains("from good_table"))
        }
    }

    fun testUnchangedOutputFallsBackToLegacyRules() {
        val input = mapper(
            """
            |    <select id="q">
            |        select id
            |        from t
            |        <where>
            |            <if test="x != null">and x = #{x}</if>
            |        </where>
            |    </select>
            """.trimMargin(),
        )
        val outcomes = mutableListOf<PureSqlStatementFormatter.StatementLayoutOutcome>()
        // A whole-statement engine that echoes its input unchanged.
        val unchangedEngine = object : WholeStatementSqlEngine {
            override fun formatIsland(sql: String): SqlIslandOutcome = SqlIslandOutcome.Available(sql, "Generic")
        }
        val legacyEcho = object : SqlIslandEngine {
            override fun formatIsland(sql: String): SqlIslandOutcome = SqlIslandOutcome.Available(sql, "Generic")
        }
        val wholeOut = format(unchangedEngine, input, converge = false, outcomes = outcomes)
        val legacyOut = format(legacyEcho, input, converge = false)

        assertEquals(legacyOut, wholeOut)
        assertEquals(
            listOf(PureSqlStatementFormatter.StatementLayoutOutcome(
                PureSqlStatementFormatter.StatementLayoutPath.OWN_RULE_FALLBACK,
                "OUTPUT_UNCHANGED",
            )),
            outcomes,
        )
    }

    fun testPlaceholderRestoreFailurePreservesXmlSliceAndDoesNotFallBack() {
        val input = mapper(
            """
            |    <select id="q">
            |        select id
            |        from t
            |        where id = #{id}
            |    </select>
            """.trimMargin(),
        )
        val failures = mutableListOf<Pair<FailureCategory, String?>>()
        val sink = FailureSink { category, detail -> failures += category to detail }
        val outcomes = mutableListOf<PureSqlStatementFormatter.StatementLayoutOutcome>()
        val engine = CorruptingWholeEngine(TempSqlSqlIslandEngine(project)) { text ->
            Regex("_MsfPh\\d+_", RegexOption.IGNORE_CASE).replace(text, "0")
        }
        if (!TempSqlDocumentFormatter.isSqlSupportPresent()) {
            assertEquals(xmlOnly(input), format(engine, input, converge = false, failureSink = sink))
            return
        }
        val out = format(engine, input, converge = false, failureSink = sink, outcomes = outcomes)

        assertEquals("preserved XML slice equals XML-only composition", xmlOnly(input), out)
        assertEquals(1, engine.calls)
        assertEquals(
            listOf(PureSqlStatementFormatter.StatementLayoutOutcome(
                PureSqlStatementFormatter.StatementLayoutPath.ISLAND_PRESERVED,
                "PLACEHOLDER_ROUNDTRIP",
            )),
            outcomes,
        )
        assertTrue("failure sink records the backfill mismatch", failures.any { it.first == FailureCategory.BACKFILL_MISMATCH })
    }
}