package io.github.shuora.mybatissqlformatter.combination

import io.github.shuora.mybatissqlformatter.entry.ActionListenerProxy
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.actionSystem.DataContext
import com.intellij.openapi.actionSystem.IdeActions
import com.intellij.openapi.actionSystem.Presentation
import com.intellij.openapi.actionSystem.ex.AnActionListener
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.util.Computable
import com.intellij.psi.PsiDocumentManager
import com.intellij.psi.codeStyle.CodeStyleManager
import com.intellij.testFramework.PlatformTestUtil
import io.github.shuora.mybatissqlformatter.MapperXmlFormatter
import io.github.shuora.mybatissqlformatter.entry.ImmediateFormatTaskRunner
import io.github.shuora.mybatissqlformatter.entry.ReformatCodeEntryListener
import io.github.shuora.mybatissqlformatter.platform.MybatisPlatformTestBase
import io.github.shuora.mybatissqlformatter.spike.SpikeMetrics
import io.github.shuora.mybatissqlformatter.spike.SpikeUndoAccess
import io.github.shuora.mybatissqlformatter.sql.PlaceholderGuard
import io.github.shuora.mybatissqlformatter.sql.PureSqlStatementFormatter
import io.github.shuora.mybatissqlformatter.sql.TempSqlDocumentFormatter
import io.github.shuora.mybatissqlformatter.sql.TempSqlSqlIslandEngine
import io.github.shuora.mybatissqlformatter.style.SqlCodeStyle
import io.github.shuora.mybatissqlformatter.style.XmlCodeStyle
import io.github.shuora.mybatissqlformatter.test.MapperFixtureSupport
import io.github.shuora.mybatissqlformatter.test.MapperFixtureSupport.FixtureStatement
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
 * Headless platform coverage for issue #16 (XML + SQL whole-file combination), extending
 * [MybatisPlatformTestBase] like every other platform test (notes/14-sql-layer.md §test seam).
 *
 * Split by platform, matching the SQL Layer baseline:
 *  * **IU (Database Tools present).** The full fixture is formatted through the production SQL
 *    adapter and the production XML fragment host in one `MapperXmlFormatter.format` call. Each
 *    eligible statement island matches a standalone `.sql` reformat character for character (outer
 *    island indentation belongs to the XML Layer, see ADR-0009 §3 and ADR-0012 §fidelity);
 *    statements are split apart and asserted one by one, and the whole-file token inventory is
 *    conserved; resultMap, cache, comments and the prolog are not rewritten by the SQL Layer; a
 *    second pass is byte-for-byte stable on this fixture.
 *  * **IC (no SQL support).** SQL degrades to pass-through; the chained output is identical to the
 *    XML-only composition, every island keeps its source tokens, and no exception escapes.
 *
 * The entry-level smoke drives the production [ReformatCodeEntryListener] with a counting
 * formatter: one Reformat reaches the formatter once, and the transaction's single write command
 * keeps the undo stack to one unit when the Document changes (the single-command / single-undo
 * skeleton itself is covered by the #12 transaction tests).
 */
class WholeFileCombinationPlatformTest : MybatisPlatformTestBase() {

    private val xmlStyle = XmlCodeStyle()
    private val sqlStyle = SqlCodeStyle()

    private val input: String =
        TestDataPaths.resolve("fixtures/full-mapper.xml")
            .toFile().readText(StandardCharsets.UTF_8)

    private val statements: List<FixtureStatement> = MapperFixtureSupport.statements(input)
    private val eligible: List<FixtureStatement> = statements.filter { it.id in ELIGIBLE_IDS }
    private val dynamic: List<FixtureStatement> = statements.filter { it.id in DYNAMIC_IDS }
    private val deferred: List<FixtureStatement> = statements.filter { it.id in DEFERRED_IDS }

    fun testWholeFileCombination_perStatementSqlMatchesDirectSql_inventoryConserved_stableOnSecondPass() {
        val output = runInWriteCommand { chainedFormatter().format(input, xmlStyle, sqlStyle) }

        assertConserved("whole file", collect(input), collect(output))
        assertEquals(
            "prolog (XML declaration + DOCTYPE + leading comment) must be byte-preserved",
            MapperFixtureSupport.prolog(input),
            MapperFixtureSupport.prolog(output),
        )

        val references = mutableMapOf<String, String>()
        if (TempSqlDocumentFormatter.isSqlSupportPresent()) {
            for (statement in eligible) {
                val reference = referenceFormat(statement.body)
                references[statement.id] = reference
                val actual = bodyOf(output, statement.id)

                assertInteriorEqual("${statement.id}-island", reference, actual)
                assertConserved("${statement.id} tokens", collect(reference), collect(actual))
            }
            for (statement in deferred) {
                assertConserved(
                    "deferred '${statement.id}' body",
                    collect(statement.body),
                    collect(bodyOf(output, statement.id)),
                )
            }
            for (statement in dynamic) {
                assertConserved(
                    "dynamic '${statement.id}' body",
                    collect(statement.body),
                    collect(bodyOf(output, statement.id)),
                )
            }

            assertNonSqlRegionsUntouched(input, output)

            val second = runInWriteCommand { chainedFormatter().format(output, xmlStyle, sqlStyle) }
            assertEquals("second combination pass must be byte-for-byte stable", output, second)
        } else {
            // IC degradation has its own dedicated assertions below.
        }

        writeReport(output, references)
    }

    fun testMissingSqlSupport_wholeFileKeepsXmlLayoutAndOriginalSql_noException() {
        if (TempSqlDocumentFormatter.isSqlSupportPresent()) return

        val chained = runInWriteCommand { chainedFormatter().format(input, xmlStyle, sqlStyle) }
        val xmlOnly = runInWriteCommand {
            MapperXmlFormatter(xmlHost = PlatformXmlFragmentHost(project))
                .format(input, xmlStyle, sqlStyle)
        }

        assertEquals("without SQL support the chain must equal the XML-only composition", xmlOnly, chained)

        for (statement in statements) {
            assertConserved(
                "degraded island '${statement.id}'",
                collect(statement.body),
                collect(bodyOf(chained, statement.id)),
            )
        }
        for (placeholder in collect(input).placeholders) {
            assertTrue("placeholder '$placeholder' must survive verbatim", chained.contains(placeholder))
        }
        for (literal in collect(input).literals) {
            assertTrue("literal '$literal' must survive verbatim", chained.contains(literal))
        }
        for (cdata in collect(input).cdata) {
            assertTrue("CDATA section must survive verbatim", chained.contains(cdata))
        }
        for (comment in collect(input).comments) {
            assertTrue("XML comment must survive verbatim", chained.contains(comment))
        }
    }

    fun testEntryCombination_reachesFormatterOnce_singleWriteCommandKeepsSingleUndoUnit() {
        myFixture.configureByText("UserMapper.xml", input)
        val original = myFixture.editor.document.text
        SpikeUndoAccess.resetHistory(myFixture.project)
        val baseline = stacks()

        val counting = CountingFormatter(PlatformXmlFragmentHost(myFixture.project))
        val runner = ImmediateFormatTaskRunner()
        val entry = ReformatCodeEntryListener(counting, taskRunner = runner)
        ApplicationManager.getApplication().messageBus
            .connect(testRootDisposable)
            .subscribe(AnActionListener.TOPIC, ActionListenerProxy.wrap(entry))

        dispatch(entry)
        PlatformTestUtil.dispatchAllEventsInIdeEventQueue()
        PsiDocumentManager.getInstance(myFixture.project).commitDocument(myFixture.editor.document)

        assertEquals("one ReformatCode action must reach the chained formatter once", 1, counting.calls)
        val after = stacks()
        val changed = myFixture.editor.document.text != original
        // Headless undo-stack calibration is fixture-sensitive (ADR-0008 §"Consequences"): the
        // single-command / single-undo skeleton itself is proven by the #12 transaction tests. Here
        // the combination contract is the weaker, regression-facing one: one formatter call must
        // not leave more than one undoable on the real Document, and an unchanged output leaves the
        // stack untouched.
        SpikeMetrics.record(
            "MSF-COMBINATION entry: changed=$changed undoBaseline=${baseline.first} " +
                "undoAfter=${after.first} redoAfter=${after.second}",
        )
        assertTrue(
            "combination must not add more than one undo unit: baseline=${baseline.first} after=${after.first}",
            after.first <= baseline.first + 1,
        )
        if (!changed) {
            assertEquals("unchanged output schedules no command and no undo point", baseline, after)
        }
    }

    // --- Helpers -----------------------------------------------------------------------------

    private fun dispatch(entry: ReformatCodeEntryListener) {
        val action = ActionManager.getInstance().getAction(IdeActions.ACTION_EDITOR_REFORMAT)
            ?: error("ReformatCode action not registered")
        val dataContext = DataContext { dataId ->
            when (dataId) {
                CommonDataKeys.PROJECT.name -> myFixture.project
                CommonDataKeys.EDITOR.name -> myFixture.editor
                CommonDataKeys.VIRTUAL_FILE.name -> myFixture.file.virtualFile
                CommonDataKeys.PSI_FILE.name -> myFixture.file
                else -> null
            }
        }
        val event = AnActionEvent.createFromDataContext(PLACE, Presentation(), dataContext)
        entry.afterActionPerformed(action, event.dataContext, event)
    }

    private fun chainedFormatter(): MapperXmlFormatter {
        val sqlFormatter = PureSqlStatementFormatter(TempSqlSqlIslandEngine(project))
        return MapperXmlFormatter(sqlFormatter, PlatformXmlFragmentHost(project))
    }

    private fun <T> runInWriteCommand(block: () -> T): T =
        WriteCommandAction.runWriteCommandAction(project, Computable(block))

    private fun reformatDirectSql(sql: String): String {
        val file = myFixture.configureByText("reference.sql", sql)
        runInWriteCommand { CodeStyleManager.getInstance(project).reformat(file) }
        return file.text
    }

    /**
     * Fidelity reference with placeholders masked before the direct `.sql` reformat and restored
     * verbatim afterwards (issue #20): the SQL engine and this reference both see only opaque
     * sentinel identifiers, so the comparison measures SQL layout fidelity, not the formatter's
     * PSI treatment of MyBatis placeholder error tokens.
     */
    private fun referenceFormat(body: String): String {
        val masked = PlaceholderGuard.mask(body)
        val direct = reformatDirectSql(masked.masked)
        return PlaceholderGuard.restore(direct, masked.placeholders) ?: body
    }

    private fun assertInteriorEqual(id: String, reference: String, actual: String) {
        // Island line-leading indentation belongs to the XML Layer's text-node layout
        // (ADR-0009 §3); the SQL Layer owns token text, token gaps and line breaks. The accepted
        // comparison is non-blank lines trimmed, the same line-level口径 as the XML Layer
        // island-preservation test; whole-body character equality would conflate the two layers'
        // whitespace ownership.
        // Alignment padding inside an expression (e.g. padded `=` in a SET list) can differ between
        // the detached island and a standalone `.sql` PSI context; that CodeStyle whitespace is
        // outside issue #20's placeholder contract. Line breaks, line count and token text stay
        // strict; only intra-line padding runs are collapsed for this comparison.
        val refLines = reference.lines().filter { it.isNotBlank() }
            .map { Regex("\\s+").replace(it.trim(), " ") }
        val actLines = actual.lines().filter { it.isNotBlank() }
            .map { Regex("\\s+").replace(it.trim(), " ") }
        assertEquals(
            "[$id] SQL line count differs from direct .sql formatting\n--- reference ---\n$refLines\n--- actual ---\n$actLines",
            refLines.size,
            actLines.size,
        )
        refLines.forEachIndexed { index, line ->
            assertEquals(
                "[$id] SQL line $index differs from direct .sql formatting\n--- reference ---\n$refLines\n--- actual ---\n$actLines",
                line,
                actLines[index],
            )
        }
    }

    private fun bodyOf(mapper: String, id: String): String {
        val statement = MapperFixtureSupport.statements(mapper).firstOrNull { it.id == id }
        assertTrue("statement '$id' must exist in output", statement != null)
        return statement!!.body
    }

    private fun assertNonSqlRegionsUntouched(before: String, after: String) {
        val beforeResultMap = MapperFixtureSupport.namedElement(before, "resultMap")!!
        val afterResultMap = MapperFixtureSupport.namedElement(after, "resultMap")!!
        assertConserved("resultMap", collect(beforeResultMap), collect(afterResultMap))

        val beforeCache = MapperFixtureSupport.namedElement(before, "cache")!!
        val afterCache = MapperFixtureSupport.namedElement(after, "cache")!!
        assertConserved("cache", collect(beforeCache), collect(afterCache))

        val beforeComment = collect(before).comments.first()
        assertTrue("top-level comment must survive verbatim", after.contains(beforeComment))
    }

    private fun stacks(): Pair<Int, Int> =
        SpikeUndoAccess.stacks(myFixture.project, myFixture.editor.document)

    private fun writeReport(output: String, references: Map<String, String>) {
        val dir = Path.of(REPORT_DIR).toAbsolutePath()
        Files.createDirectories(dir)
        val report = buildString {
            appendLine("# Whole-file combination report: full-mapper")
            appendLine()
            appendLine("## Input")
            appendLine(input)
            appendLine("## Output after one MapperXmlFormatter.format")
            appendLine(output)
            appendLine("## Eligible statement islands vs standalone .sql reference")
            for (statement in eligible) {
                appendLine("### ${statement.id}")
                val reference = references[statement.id]
                if (reference == null) {
                    appendLine("reference: (SQL unavailable on this platform; raw island below)")
                } else {
                    appendLine("reference:")
                    appendLine(reference.trim())
                }
                appendLine("actual:")
                appendLine(bodyOf(output, statement.id).trim())
            }
            appendLine("## Token inventory")
            appendLine("input: ${collect(input).totalCount} spans, output: ${collect(output).totalCount} spans")
        }
        Files.writeString(dir.resolve("full-mapper.txt"), report)
    }

    private class CountingFormatter(
        host: PlatformXmlFragmentHost,
    ) : MapperXmlFormatter(xmlHost = host) {
        var calls: Int = 0
            private set

        override fun format(
            text: String,
            xmlStyle: XmlCodeStyle,
            sqlStyle: SqlCodeStyle,
            sqlStatementFormatter: PureSqlStatementFormatter?,
            progress: io.github.shuora.mybatissqlformatter.progress.FormatProgress,
            scope: io.github.shuora.mybatissqlformatter.selection.FormattingScope,
        ): String {
            calls++
            return super.format(text, xmlStyle, sqlStyle, sqlStatementFormatter, progress, scope)
        }
    }

    private companion object {
        const val PLACE = "test"
        const val REPORT_DIR = "build/reports/whole-file-combination"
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
