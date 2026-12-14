package io.github.shuora.mybatissqlformatter.idempotency

import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.AnActionResult
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.actionSystem.DataContext
import com.intellij.openapi.actionSystem.IdeActions
import com.intellij.openapi.actionSystem.Presentation
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.util.Computable
import com.intellij.psi.PsiDocumentManager
import com.intellij.testFramework.PlatformTestUtil
import io.github.shuora.mybatissqlformatter.MapperXmlFormatter
import io.github.shuora.mybatissqlformatter.entry.ImmediateFormatTaskRunner
import io.github.shuora.mybatissqlformatter.entry.ReformatCodeEntryListener
import io.github.shuora.mybatissqlformatter.platform.MybatisPlatformTestBase
import io.github.shuora.mybatissqlformatter.progress.FormatProgress
import io.github.shuora.mybatissqlformatter.selection.MapperTopLevelElements
import io.github.shuora.mybatissqlformatter.selection.RegionReplacement
import io.github.shuora.mybatissqlformatter.selection.SelectionResolver
import io.github.shuora.mybatissqlformatter.selection.FormattingScope
import io.github.shuora.mybatissqlformatter.spike.SpikeMetrics
import io.github.shuora.mybatissqlformatter.spike.SpikeUndoAccess
import io.github.shuora.mybatissqlformatter.sql.PureSqlStatementFormatter
import io.github.shuora.mybatissqlformatter.sql.TempSqlSqlIslandEngine
import io.github.shuora.mybatissqlformatter.style.SqlCodeStyle
import io.github.shuora.mybatissqlformatter.style.XmlCodeStyle
import io.github.shuora.mybatissqlformatter.test.TestDataPaths
import io.github.shuora.mybatissqlformatter.xml.PlatformXmlFragmentHost
import org.junit.Assert
import org.junit.Assert.assertTrue
import java.nio.file.Files
import java.nio.file.Path

/**
 * Headless platform second-pass lock for issue #28, extending [MybatisPlatformTestBase] like every
 * other platform test (ADR-0004 §2, ADR-0017).
 *
 * Three locks, on the real SQL + XML platform chain:
 *
 *  1. **Whole chain byte stability.** Every discovered golden case and integration fixture is
 *     formatted twice through the production SQL adapter and production XML fragment host; the
 *     second output must equal the first byte-for-byte. Failures are collected per case so one run
 *     surfaces every unstable point, each with the first mismatch and a unified diff. This runs on
 *     both legs: IC degrades the SQL Layer to pass-through, IU runs Database Tools.
 *
 *  2. **Second whole-file ReformatCode makes no Document modification.** After the first entry pass,
 *     a second ReformatCode leaves the Document text unchanged and does not bump
 *     `Document.getModificationStamp()`. The modification stamp is the observable equivalent of
 *     "no write command scheduled / `FormatSession.Result.Unchanged`": `FormatSession` does not
 *     expose its `Result`, and ADR-0017 §5 records that detached layer commands can pollute the
 *     headless undo stack, so undo depth is only checked against the conservative one-step upper
 *     bound, not an exact flat stack.
 *
 *  3. **Second selection ReformatCode plans no replacement.** The region planner reports no
 *     non-empty edits for the already-formatted selected element; the second entry pass again leaves
 *     the Document text and modification stamp unchanged.
 *
 * The matrix (case, source, platform-only, categories) is written to `build/reports/idempotency/matrix.txt`.
 */
class IdempotencyPlatformTest : MybatisPlatformTestBase() {

    private val xmlStyle = XmlCodeStyle()
    private val sqlStyle = SqlCodeStyle()

    private val cases: List<IdempotencyCase> = IdempotencyCases.discover(
        TestDataPaths.resolve("golden"),
        TestDataPaths.resolve("fixtures"),
    )

    fun testAllCases_secondPassByteStable_throughRealPlatformChain() {
        val failures = mutableListOf<String>()
        for (case in cases) {
            try {
                val first = runInWriteCommand { chainedFormatter().format(case.input, xmlStyle, sqlStyle) }
                val second = runInWriteCommand { chainedFormatter().format(first, xmlStyle, sqlStyle) }
                IdempotencyAssert.assertSecondPassStable(case.name, first, second)
            } catch (t: Throwable) {
                failures += buildString {
                    appendLine(
                        "Case '${case.name}' [${case.categoryLabels.joinToString(", ")}]" +
                            (if (case.platformOnly) " (platform-only)" else ""),
                    )
                    appendLine(t.message ?: t.stackTraceToString().lineSequence().first())
                }
            }
        }

        writeMatrixReport()
        if (failures.isNotEmpty()) {
            Assert.fail(
                "${failures.size} idempotency case(s) unstable on the second pass:\n" +
                    failures.joinToString("\n---\n"),
            )
        }
    }

    fun testSecondWholeFileReformat_makesNoDocumentModification() {
        val sample = cases.first { it.name == "fixture/sample-mapper.xml" }
        myFixture.configureByText("IdempotencySampleMapper.xml", sample.input)
        val doc = myFixture.editor.document
        SpikeUndoAccess.resetHistory(project)
        val entry = ReformatCodeEntryListener(taskRunner = ImmediateFormatTaskRunner())

        dispatch(entry)
        drain()
        commit()
        val afterFirst = doc.text
        val stampAfterFirst = doc.modificationStamp
        val undoAfterFirst = stacks()

        dispatch(entry)
        drain()
        commit()

        IdempotencyAssert.assertSecondPassStable("entry whole-file second reformat", afterFirst, doc.text)
        Assert.assertEquals(
            "second ReformatCode must not modify the Document (modificationStamp unchanged)",
            stampAfterFirst,
            doc.modificationStamp,
        )
        val undoAfterSecond = stacks()
        SpikeMetrics.record(
            "MSF-IDEMPOTENCY whole-file: undo afterFirst=$undoAfterFirst afterSecond=$undoAfterSecond " +
                "stamp $stampAfterFirst->${doc.modificationStamp}",
        )
        // Conservative headless upper bound only (ADR-0017 §5): detached layer commands can leave an
        // extra headless undoable; the release gate is the Document text + modification stamp above.
        assertTrue(
            "second pass must not exceed the headless one-step undo upper bound",
            undoAfterSecond.first <= undoAfterFirst.first + 1,
        )
    }

    fun testSecondSelectionReformat_plansNoReplacement_makesNoDocumentModification() {
        val selectionCase = cases.first { IdempotencyCategory.SELECTION in it.categories }
        myFixture.configureByText("IdempotencySelectionMapper.xml", selectionCase.input)
        val doc = myFixture.editor.document
        SpikeUndoAccess.resetHistory(project)
        val entry = ReformatCodeEntryListener(taskRunner = ImmediateFormatTaskRunner())

        setSelection(islandRange(doc.text))
        dispatch(entry)
        drain()
        commit()

        val afterFirst = doc.text
        val stampAfterFirst = doc.modificationStamp
        val undoAfterFirst = stacks()

        // Planner signal: resolving the already-formatted selected element and planning replacements
        // produces no non-empty edits, so the entry's region branch reports Unchanged and schedules
        // no write command. A `null` plan (match failure, whole-file fallback) is equivalent here:
        // the whole-file comparison also resolves Unchanged because the text did not move.
        // The second detached pass uses the same Regions scope as the entry, not the legacy
        // whole-file delegation: under issue #50 the subtree path keeps the element's source
        // leading indentation, so comparing a subtree block against a whole-file pass would report
        // a phantom replacement that no second entry pass would schedule.
        val range = statementRange(afterFirst, "selectById")
        val secondScope = SelectionResolver.resolve(afterFirst, range)
        val formattedSecond = runInWriteCommand {
            MapperXmlFormatter(PureSqlStatementFormatter(TempSqlSqlIslandEngine(project)), PlatformXmlFragmentHost(project))
                .format(afterFirst, xmlStyle, sqlStyle, null, FormatProgress.NONE, secondScope)
        }
        val edits = (secondScope as? FormattingScope.Regions)?.let { RegionReplacement.plan(afterFirst, formattedSecond, it) }
        SpikeMetrics.record("MSF-IDEMPOTENCY selection: second-pass edits=${edits?.size ?: "null"} scope=$secondScope")
        assertTrue(
            "second selection pass must plan no replacement edits",
            edits == null || edits.isEmpty(),
        )

        setSelection(statementRange(doc.text, "selectById"))
        dispatch(entry)
        drain()
        commit()

        IdempotencyAssert.assertSecondPassStable("entry selection second reformat", afterFirst, doc.text)
        Assert.assertEquals(
            "second selection ReformatCode must not modify the Document (modificationStamp unchanged)",
            stampAfterFirst,
            doc.modificationStamp,
        )
        assertTrue(
            "second selection pass must not exceed the headless one-step undo upper bound",
            stacks().first <= undoAfterFirst.first + 1,
        )
    }

    // --- Helpers ----------------------------------------------------------------------------

    private fun chainedFormatter(): MapperXmlFormatter {
        val sqlFormatter = PureSqlStatementFormatter(TempSqlSqlIslandEngine(project))
        // Production parity (ADR-0025 §6.3): the delivered entry converges to a fixed point because
        // the platform formatter's own layout is not always one (a margin-clamped `as` column moves
        // once more on the second run, issue #57). This lock asserts the property a user observes —
        // a second Reformat Code changes nothing — not the platform's per-pass behaviour.
        return MapperXmlFormatter(sqlFormatter, PlatformXmlFragmentHost(project), convergeToFixedPoint = true)
    }

    private fun <T> runInWriteCommand(block: () -> T): T =
        WriteCommandAction.runWriteCommandAction(project, Computable(block))

    private fun stacks() = SpikeUndoAccess.stacks(project, myFixture.editor.document)

    private fun commit() {
        PsiDocumentManager.getInstance(project).commitDocument(myFixture.editor.document)
    }

    private fun drain() = PlatformTestUtil.dispatchAllEventsInIdeEventQueue()

    private fun dispatch(entry: ReformatCodeEntryListener) {
        val action: AnAction = ActionManager.getInstance().getAction(IdeActions.ACTION_EDITOR_REFORMAT)
            ?: error("ReformatCode action not registered")
        val dataContext = DataContext { dataId ->
            when (dataId) {
                CommonDataKeys.PROJECT.name -> project
                CommonDataKeys.EDITOR.name -> myFixture.editor
                CommonDataKeys.VIRTUAL_FILE.name -> myFixture.file.virtualFile
                CommonDataKeys.PSI_FILE.name -> myFixture.file
                else -> null
            }
        }
        val event = AnActionEvent.createFromDataContext("test", Presentation(), dataContext)
        entry.afterActionPerformed(action, event, AnActionResult.PERFORMED)
    }

    private fun element(text: String, id: String) =
        MapperTopLevelElements.parse(text)!!.first { it.id == id }

    private fun statementRange(text: String, id: String): IntRange {
        val element = element(text, id)
        return element.openStart..element.openEnd - 1
    }

    private fun islandRange(text: String): IntRange {
        val off = text.indexOf("SELECT id, name FROM users")
        check(off >= 0) { "selection island not found in the selection fixture" }
        return off..(off + 6)
    }

    private fun setSelection(range: IntRange) {
        myFixture.editor.selectionModel.setSelection(range.first, range.last)
    }

    private fun writeMatrixReport() {
        val dir = Path.of("build/reports/idempotency").toAbsolutePath()
        Files.createDirectories(dir)
        val pureCount = IdempotencyCases.pureSeamCases(
            TestDataPaths.resolve("golden"),
            TestDataPaths.resolve("fixtures"),
        ).size
        val report = buildString {
            appendLine("# Issue #28 idempotency coverage matrix")
            appendLine()
            appendLine(
                "cases: ${cases.size} (golden ${cases.count { it.source == IdempotencySource.GOLDEN }}, " +
                    "fixture ${cases.count { it.source == IdempotencySource.FIXTURE }}, " +
                    "synthetic ${cases.count { it.source == IdempotencySource.SYNTHETIC }}); " +
                    "pure-seam cases: $pureCount; selection case is platform-only.",
            )
            appendLine()
            appendLine("| case | source | platform-only | categories |")
            appendLine("| --- | --- | --- | --- |")
            cases.forEach { case ->
                appendLine(
                    "| ${case.name} | ${case.source} | ${case.platformOnly} | " +
                        "${case.categoryLabels.joinToString(", ")} |",
                )
            }
        }
        Files.writeString(dir.resolve("matrix.txt"), report)
    }
}
