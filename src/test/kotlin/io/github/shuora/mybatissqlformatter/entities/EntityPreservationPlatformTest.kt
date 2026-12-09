package io.github.shuora.mybatissqlformatter.entities

import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.util.Computable
import io.github.shuora.mybatissqlformatter.MapperXmlFormatter
import io.github.shuora.mybatissqlformatter.platform.MybatisPlatformTestBase
import io.github.shuora.mybatissqlformatter.sql.PureSqlStatementFormatter
import io.github.shuora.mybatissqlformatter.sql.TempSqlSqlIslandEngine
import io.github.shuora.mybatissqlformatter.style.SqlCodeStyle
import io.github.shuora.mybatissqlformatter.style.XmlCodeStyle
import io.github.shuora.mybatissqlformatter.test.EntityConservationAssert.assertEntityLiteralsConserved
import io.github.shuora.mybatissqlformatter.test.EntityConservationAssert.assertNoDoubleEscapeIntroduced
import io.github.shuora.mybatissqlformatter.test.EntityConservationAssert.assertWellFormed
import io.github.shuora.mybatissqlformatter.test.MapperFixtureSupport
import io.github.shuora.mybatissqlformatter.test.TokenInventoryCollector.assertConserved
import io.github.shuora.mybatissqlformatter.test.TokenInventoryCollector.collect
import io.github.shuora.mybatissqlformatter.test.TestDataPaths
import io.github.shuora.mybatissqlformatter.xml.PlatformXmlFragmentHost
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path

/**
 * Headless platform coverage for issue #26 ("XML 实体引用保留"), extending [MybatisPlatformTestBase]
 * like every other platform test. Drives the production SQL adapter and production XML fragment host
 * through one [MapperXmlFormatter.format] call on the entity fixture, then asserts:
 *
 *  * the output parses as well-formed XML with root `mapper`;
 *  * the #16 token inventory (including the entity class) and the whole entity-literal list are
 *    conserved;
 *  * no double escape is introduced or collapsed;
 *  * the CDATA section carrying entity-shaped text survives verbatim;
 *  * the prolog stays byte-identical and a second pass is byte-for-byte stable.
 *
 * On IC (no Database Tools) the SQL step degrades to pass-through; the XML host and the
 * conservation / legality assertions still run, which is the degradation branch this ticket
 * locks. On IU the eligible islands additionally pass through the detached `.sql` document.
 */
class EntityPreservationPlatformTest : MybatisPlatformTestBase() {

    private val xmlStyle = XmlCodeStyle()
    private val sqlStyle = SqlCodeStyle()

    private val input: String =
        TestDataPaths.resolve("fixtures/entities-mapper.xml")
            .toFile().readText(StandardCharsets.UTF_8)

    fun testEntitiesSurviveProductionChain_outputParses_noDoubleEscape_secondPassStable() {
        val output = runInWriteCommand { chainedFormatter().format(input, xmlStyle, sqlStyle) }

        runCatching {
            val dir = Path.of("build/reports/entities-preservation").toAbsolutePath()
            Files.createDirectories(dir)
            Files.writeString(dir.resolve("entities-mapper.txt"), "## Input\n\n$input\n## Output\n\n$output\n")
        }

        val root = assertWellFormed("entities mapper", output)
        assertEquals("mapper", root?.localName)
        assertConserved("whole file", collect(input), collect(output))
        assertEntityLiteralsConserved("whole file", input, output)
        assertNoDoubleEscapeIntroduced("whole file", input, output)

        for (cdata in collect(input).cdata) {
            assertTrue("CDATA section with entity-shaped text must survive verbatim", output.contains(cdata))
        }
        assertEquals(
            "prolog (XML declaration + leading comment) must stay byte-identical",
            MapperFixtureSupport.prolog(input),
            MapperFixtureSupport.prolog(output),
        )

        val second = runInWriteCommand { chainedFormatter().format(output, xmlStyle, sqlStyle) }
        assertEquals("second combination pass must be byte-for-byte stable", output, second)
    }

    private fun chainedFormatter(): MapperXmlFormatter {
        val sqlFormatter = PureSqlStatementFormatter(TempSqlSqlIslandEngine(project))
        return MapperXmlFormatter(sqlFormatter, PlatformXmlFragmentHost(project))
    }

    private fun <T> runInWriteCommand(block: () -> T): T =
        WriteCommandAction.runWriteCommandAction(project, Computable(block))
}
