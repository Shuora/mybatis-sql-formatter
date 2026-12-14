package io.github.shuora.mybatissqlformatter.combination

import io.github.shuora.mybatissqlformatter.MapperXmlFormatter
import io.github.shuora.mybatissqlformatter.sql.PlaceholderGuard
import io.github.shuora.mybatissqlformatter.sql.PureSqlStatementFormatter
import io.github.shuora.mybatissqlformatter.sql.SqlIslandEngine
import io.github.shuora.mybatissqlformatter.sql.SqlIslandOutcome
import io.github.shuora.mybatissqlformatter.style.SqlCodeStyle
import io.github.shuora.mybatissqlformatter.style.XmlCodeStyle
import io.github.shuora.mybatissqlformatter.test.MapperFixtureSupport
import io.github.shuora.mybatissqlformatter.test.MapperFixtureSupport.FixtureStatement
import io.github.shuora.mybatissqlformatter.test.TokenInventoryCollector.assertConserved
import io.github.shuora.mybatissqlformatter.test.TokenInventoryCollector.collect
import io.github.shuora.mybatissqlformatter.test.TestDataPaths
import io.github.shuora.mybatissqlformatter.xml.XmlFragmentHost
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.charset.StandardCharsets

/**
 * Pure-JUnit composition coverage for issue #16 (XML + SQL whole-file combination,
 * `docs/adr/0012-whole-file-combination.md`). The platform SQL and XML formatters are replaced by
 * recording fakes, so the orchestration contract is exercised without the IDE lifecycle:
 *
 *  * the XML step runs first and owns the tag layout on the source fragment; the SQL step then
 *    replaces only the opaque SQL text segment on that XML-layer result (ADR-0023 §2);
 *  * statements do not pollute each other: every statement keeps its own tag, and no placeholder,
 *    literal, attribute value, tag name, CDATA section, comment or entity migrates or disappears;
 *  * deferred statements (deferred dynamic tags and the inline XML comment) and non-SQL regions
 *    (resultMap, cache, top-level comment, prolog) keep their source body; the CDATA section is carved
 *    as an opaque part and keeps its whole source slice verbatim;
 *  * a second pass on this fixture is byte-for-byte stable;
 *  * with the SQL engine unavailable, the chained output is identical to the XML-only composition.
 *
 * Real formatter fidelity — each SQL island matching a standalone `.sql` reformat character for
 * character, and the IC degradation through the production adapter — lives in
 * [io.github.shuora.mybatissqlformatter.combination.WholeFileCombinationPlatformTest].
 */
class WholeFileCombinationTest {

    private val xmlStyle = XmlCodeStyle()
    private val sqlStyle = SqlCodeStyle()

    private val input: String =
        TestDataPaths.resolve("fixtures/full-mapper.xml")
            .toFile().readText(StandardCharsets.UTF_8)

    private val statements: List<FixtureStatement> = MapperFixtureSupport.statements(input)
    private val eligible: List<FixtureStatement> = statements.filter { it.id in ELIGIBLE_IDS }
    private val dynamic: List<FixtureStatement> = statements.filter { it.id in DYNAMIC_IDS }
    private val deferred: List<FixtureStatement> = statements.filter { it.id in DEFERRED_IDS }

    @Test
    fun `xml step runs first and eligible pure islands reach the engine on their source body`() {
        val engine = RecordingEngine { SqlIslandOutcome.Available(canonicalize(it), "Generic") }
        val host = RecordingHost()
        // This pre-#53 contract asserts the XML host receives the raw source fragment before the
        // SQL reform; issue #53 masking is exercised by SqlTextMaskerTest, the mask layout-neutrality
        // platform test and the WholeFileSqlMaskPerfProbeTest chain.
        val formatter = MapperXmlFormatter(
            sqlStatementFormatter = PureSqlStatementFormatter(engine),
            xmlHost = host,
            maskSqlText = false,
        )

        val output = formatter.format(input, xmlStyle, sqlStyle)

        // Eligible Pure SQL statements reach the engine as one masked island each, in source order;
        // placeholders are masked to opaque sentinels (#20). Every other statement contributes its
        // own structural text-node segments behind the eligible ones.
        eligible.forEachIndexed { index, statement ->
            assertEquals(
                "engine island ${index + 1}",
                PlaceholderGuard.mask(statement.body).masked.trim(),
                engine.islands[index].trim(),
            )
        }
        assertTrue(engine.islands.all { !it.contains("<") })

        // The XML host is called once, on the raw source fragment: the XML Layer owns tag layout
        // before the SQL Layer touches any SQL text segment.
        assertEquals(1, host.fragments.size)
        val ragged = eligible.first { it.id == "selectById" }.body
        assertTrue(
            "XML host must receive the raw source fragment before SQL reform",
            host.fragments[0].contains("SELECT   id"),
        )

        val outSelect = MapperFixtureSupport.statements(output).first { it.id == "selectById" }
        assertEquals(canonicalize(ragged), outSelect.body.trim())
    }

    @Test
    fun `statements do not pollute each other per statement bodies and inventory are conserved`() {
        val engine = RecordingEngine { SqlIslandOutcome.Available(canonicalize(it), "Generic") }
        val formatter = MapperXmlFormatter(PureSqlStatementFormatter(engine), RecordingHost())

        val output = formatter.format(input, xmlStyle, sqlStyle)

        assertConserved("whole file", collect(input), collect(output))

        val byInput = statements.associateBy { it.id }
        val byOutput = MapperFixtureSupport.statements(output).associateBy { it.id }
        assertEquals("statement ids must be preserved", byInput.keys, byOutput.keys)

        for ((id, inputStatement) in byInput) {
            val outputStatement = byOutput.getValue(id)
            assertEquals("statement $id tag", inputStatement.tag, outputStatement.tag)
            assertConserved("statement '$id' body", collect(inputStatement.body), collect(outputStatement.body))
        }
    }

    @Test
    fun `deferred statements conserve their inventory and non-sql regions keep their source bytes`() {
        val engine = RecordingEngine { SqlIslandOutcome.Available(canonicalize(it), "Generic") }
        val formatter = MapperXmlFormatter(PureSqlStatementFormatter(engine), RecordingHost())

        val output = formatter.format(input, xmlStyle, sqlStyle)

        // Comments, `<bind>` and `<selectKey>` no longer abort the whole statement: their sibling
        // SQL text nodes are carved as structural segments, while the per-statement token inventory
        // stays conserved (previous test already covers per-statement conservation). The CDATA
        // section carved as an opaque part (#23) keeps its whole source slice verbatim as well.
        for (statement in deferred) {
            assertConserved(
                "deferred statement '${statement.id}' inventory",
                collect(statement.body),
                collect(bodyOf(output, statement.id)),
            )
        }
        for (cdata in collect(input).cdata) {
            assertTrue("CDATA section must survive verbatim", output.contains(cdata))
        }

        val inputResultMap = MapperFixtureSupport.namedElement(input, "resultMap")!!
        val outputResultMap = MapperFixtureSupport.namedElement(output, "resultMap")!!
        assertConserved("resultMap", collect(inputResultMap), collect(outputResultMap))

        val inputCache = MapperFixtureSupport.namedElement(input, "cache")!!
        val outputCache = MapperFixtureSupport.namedElement(output, "cache")!!
        assertConserved("cache", collect(inputCache), collect(outputCache))

        val inputComment = collect(input).comments.first()
        assertTrue("top-level XML comment must survive verbatim", output.contains(inputComment))
        assertEquals("prolog (XML declaration + DOCTYPE) must be byte-preserved",
            MapperFixtureSupport.prolog(input), MapperFixtureSupport.prolog(output))
    }

    @Test
    fun `second format pass is byte-for-byte stable on this fixture`() {
        val engine = RecordingEngine { SqlIslandOutcome.Available(canonicalize(it), "Generic") }
        val formatter = MapperXmlFormatter(PureSqlStatementFormatter(engine), RecordingHost())

        val first = formatter.format(input, xmlStyle, sqlStyle)
        val second = formatter.format(first, xmlStyle, sqlStyle)

        assertEquals("second combination pass must leave the fixture output unchanged", first, second)
    }

    @Test
    fun `sql unavailable chained output equals the xml-only composition`() {
        val unavailable = RecordingEngine { SqlIslandOutcome.Unavailable("SQL_LANGUAGE_MISSING", "test degradation") }
        val xmlOnlyHost = RecordingHost()

        val chained = MapperXmlFormatter(PureSqlStatementFormatter(unavailable), xmlOnlyHost)
            .format(input, xmlStyle, sqlStyle)
        val xmlOnly = MapperXmlFormatter(xmlHost = xmlOnlyHost)
            .format(input, xmlStyle, sqlStyle)

        assertEquals("without SQL support the chain must equal the XML-only composition", xmlOnly, chained)
        assertTrue(
            "eligible islands keep their source whitespace when SQL is unavailable",
            chained.contains("SELECT   id"),
        )
        assertConserved("degraded whole file", collect(input), collect(chained))
    }

    private fun bodyOf(mapper: String, id: String): String =
        MapperFixtureSupport.statements(mapper).first { it.id == id }.body

    private fun canonicalize(sql: String): String =
        Regex("\\s+").replace(sql.trim(), " ")

    private class RecordingEngine(
        private val outcome: (String) -> SqlIslandOutcome,
    ) : SqlIslandEngine {
        val islands: MutableList<String> = mutableListOf()

        override fun formatIsland(sql: String): SqlIslandOutcome {
            islands += sql
            return outcome(sql)
        }
    }

    private class RecordingHost : XmlFragmentHost {
        val fragments: MutableList<String> = mutableListOf()

        override fun formatFragment(fragment: String): String? {
            fragments += fragment
            return fragment
        }
    }

    private companion object {
        val ELIGIBLE_IDS = setOf("selectById", "insertUser", "updateStatus", "deleteUser")
        val DYNAMIC_IDS = setOf(
            "selectByCondition",
            "updateWithSet",
            "selectWithTrim",
            "selectWithInclude",
            "selectArchivedInCdata",
            "selectWithChoose",
            "insertWithSelectKeyBefore",
            "updateWithSelectKeyAfter",
        )
        val DEFERRED_IDS = setOf(
            "selectOrdersWithInlineComment",
            "insertWithSelectKeyDeferred",
        )
    }
}
