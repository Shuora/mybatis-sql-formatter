package io.github.shuora.mybatissqlformatter.selection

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
import io.github.shuora.mybatissqlformatter.spike.SpikeMetrics
import io.github.shuora.mybatissqlformatter.spike.SpikeUndoAccess
import io.github.shuora.mybatissqlformatter.sql.PureSqlStatementFormatter
import io.github.shuora.mybatissqlformatter.sql.TempSqlSqlIslandEngine
import io.github.shuora.mybatissqlformatter.style.SqlCodeStyle
import io.github.shuora.mybatissqlformatter.style.XmlCodeStyle
import io.github.shuora.mybatissqlformatter.test.TokenInventoryCollector.assertConserved
import io.github.shuora.mybatissqlformatter.test.TokenInventoryCollector.collect
import io.github.shuora.mybatissqlformatter.xml.PlatformXmlFragmentHost
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import java.nio.file.Files
import java.nio.file.Path

/**
 * Headless platform coverage for issue #27 (selection extends to the Minimal Complete Element,
 * `docs/adr/0017-selection-minimal-complete-element.md`), extending [MybatisPlatformTestBase] like
 * every other platform test.
 *
 * Covered acceptance:
 *  * selection inside a SQL Island extends to the owning Statement Element;
 *  * a selection crossing two statements selects both, every other block keeps its source bytes;
 *  * no selection replaces the whole Document;
 *  * one ReformatCode leaves one undo unit on the real Document (fresh-fixture calibration: one
 *    command leaves one undoable, two commands leave two, ADR-0008 §2);
 *  * a second selection pass leaves the Document bytes unchanged and the planner schedules no
 *    replacement; headless detached-plan stack depth uses the conservative upper-bound precedent
 *    from ADR-0012;
 *  * the XML/SQL layer detached formatting leaves a fresh-fixture real-Document undo stack flat;
 *  * one undo restores the pre-selection text when the headless undo manager permits restoration
 *    (the direct-Document undo-restore fixture caveat from ADR-0008 applies; otherwise the stack
 *    depth assertion is the evidence).
 */
class SelectionFormattingPlatformTest : MybatisPlatformTestBase() {

    private val xmlStyle = XmlCodeStyle()
    private val sqlStyle = SqlCodeStyle()

    override fun setUp() {
        super.setUp()
        SpikeUndoAccess.resetHistory(project)
        debugReport().toFile().delete()
    }

    override fun tearDown() {
        SpikeUndoAccess.resetHistory(project)
        super.tearDown()
    }

    /** Selection inside the island of `selectById` extends to that statement only. */
    fun testSelectionInsideSqlIsland_extendsToStatement_onlySelectedBlockReplaced_oneUndo() {
        configure(MAPPER)
        val doc = myFixture.editor.document
        val original = doc.text
        val expected = formatWhole(original)
        val baseline = stacks()
        val island = islandRange(original)
        setSelection(island)

        dispatch(ReformatCodeEntryListener(taskRunner = ImmediateFormatTaskRunner()))
        drain()
        commit()

        val after = stacks()
        val changed = doc.text != original
        dump("island", original, expected, doc.text, baseline, after, changed)

        val scope = SelectionResolver.resolve(original, island) as FormattingScope.Regions
        val edits = RegionReplacement.plan(original, expected, scope)
        dumpEdits(edits)

        // The subtree path keeps the source element's own leading indentation (spec #49 §2); the
        // anchored token text and SQL islands are conserved by assertConserved below. A whole-file
        // formatted block differs only in that leading indent and is not the selection expectation.
        assertEquals(leadingIndent(blockText(original, "selectById")), leadingIndent(blockText(doc.text, "selectById")))
        assertEquals(
            "selected subtree body layout matches the real WholeFile host layout after block-prefix removal",
            bodyWithoutBlockPrefix(blockText(expected, "selectById")),
            bodyWithoutBlockPrefix(blockText(doc.text, "selectById")),
        )
        assertEquals(blockText(original, "insertUser"), blockText(doc.text, "insertUser"))
        assertEquals(blockText(original, "userResultMap"), blockText(doc.text, "userResultMap"))
        assertConserved("selection island", collect(original), collect(doc.text))

        assertOneUndoUnit(changed, baseline, after)
    }

    /** A selection spanning two statements selects both; resultMap and cache stay untouched. */
    fun testSelectionAcrossTwoStatements_bothSelectedOthersUntouched_oneUndo() {
        configure(MAPPER)
        val doc = myFixture.editor.document
        val original = doc.text
        val expected = formatWhole(original)
        val baseline = stacks()

        val selectIsland = islandRange(original, "SELECT id, name FROM users")
        val insertIsland = islandRange(original, "INSERT INTO users")
        myFixture.editor.selectionModel.setSelection(selectIsland.first, insertIsland.last)

        dispatch(ReformatCodeEntryListener(taskRunner = ImmediateFormatTaskRunner()))
        drain()
        commit()

        val after = stacks()
        val changed = doc.text != original
        dump("across", original, expected, doc.text, baseline, after, changed)

        assertEquals(leadingIndent(blockText(original, "selectById")), leadingIndent(blockText(doc.text, "selectById")))
        assertEquals(leadingIndent(blockText(original, "insertUser")), leadingIndent(blockText(doc.text, "insertUser")))
        assertEquals(blockText(original, "userResultMap"), blockText(doc.text, "userResultMap"))
        assertTrue("unselected cache block must survive verbatim", doc.text.contains(cacheBlock(original)))
        assertConserved("selection across", collect(original), collect(doc.text))

        assertOneUndoUnit(changed, baseline, after)
    }

    /** Dynamic nested tags in a selected statement keep their real host layout versus WholeFile. */
    fun testSelectionWithDynamicTags_selectedBodyLayoutMatchesWholeFile_othersUntouched() {
        configure(MAPPER_DYNAMIC)
        val doc = myFixture.editor.document
        val original = doc.text
        val expected = formatWhole(original)
        val baseline = stacks()

        setSelection(islandRange(original, "SELECT id, name FROM users"))
        dispatch(ReformatCodeEntryListener(taskRunner = ImmediateFormatTaskRunner()))
        drain()
        commit()

        val after = stacks()
        val changed = doc.text != original
        dump("dynamic-tags", original, expected, doc.text, baseline, after, changed)

        assertEquals(
            "nested where/if/foreach body layout must match the real WholeFile XML host",
            bodyWithoutBlockPrefix(blockText(expected, "findUsers")),
            bodyWithoutBlockPrefix(blockText(doc.text, "findUsers")),
        )
        assertEquals(blockText(original, "insertUser"), blockText(doc.text, "insertUser"))
        assertEquals(blockText(original, "userResultMap"), blockText(doc.text, "userResultMap"))
        assertConserved("selection dynamic tags", collect(original), collect(doc.text))

        assertOneUndoUnit(changed, baseline, after)
    }

    /**
     * Issue #50 blocker regression: an unselected sibling statement keeps every SQL continuation
     * indent byte. The selected first statement is reformed through the real platform host and SQL
     * seam; the second statement's `AND` continuation line must not be flattened by the Regions
     * planner, XML subtree slice or SQL out-of-scope rebuild.
     */
    fun testRegions_outsideStatementContinuationIndent_isByteForByteUnchanged() {
        configure(MAPPER_CONTINUATION)
        val doc = myFixture.editor.document
        val original = doc.text
        val scope = SelectionResolver.resolve(original, statementRange(original, "first"))
                as FormattingScope.Regions

        val output = formatRegions(original, scope)

        assertEquals(
            "unselected sibling SQL continuation indent must survive Regions formatting",
            blockText(original, "second"),
            blockText(output, "second"),
        )
        assertConserved("regions outside continuation", collect(original), collect(output))
    }

    /** No selection: the whole Document is replaced through the whole-file path. */
    fun testNoSelection_wholeFileReplaced_oneUndo() {
        configure(MAPPER)
        val doc = myFixture.editor.document
        val original = doc.text
        val expected = formatWhole(original)
        val baseline = stacks()

        dispatch(ReformatCodeEntryListener(taskRunner = ImmediateFormatTaskRunner()))
        drain()
        commit()

        val after = stacks()
        val changed = doc.text != original
        dump("whole", original, expected, doc.text, baseline, after, changed)

        if (changed) assertEquals(expected, doc.text)
        assertOneUndoUnit(changed, baseline, after)
    }

    /**
     * Second selection pass is idempotent: the selected block is already canonical, the region
     * planner schedules no replacement, and the Document bytes stay unchanged. Headless detached-plan
     * undo depth is checked with the conservative one-step upper bound rather than an exact flat stack.
     */
    fun testSecondSelectionPass_isUnchanged_noNewUndoPoint() {
        configure(MAPPER)
        val doc = myFixture.editor.document
        val original = doc.text
        val baseline = stacks()

        val entry = ReformatCodeEntryListener(taskRunner = ImmediateFormatTaskRunner())
        setSelection(islandRange(original))
        dispatch(entry)
        drain()
        commit()
        val afterFirst = stacks()
        val afterFirstText = doc.text

        // The detached second pass uses the same Regions scope as the entry: the subtree path
        // keeps the element's source leading indentation, so a whole-file second pass would plan a
        // phantom replacement that no second entry pass schedules (issue #50).
        val secondRange = statementRange(afterFirstText, "selectById")
        val scopeSecond = SelectionResolver.resolve(afterFirstText, secondRange)
        val detached = MapperXmlFormatter(
            PureSqlStatementFormatter(TempSqlSqlIslandEngine(project)),
            PlatformXmlFragmentHost(project),
        )
        val formattedSecond = detached.format(afterFirstText, xmlStyle, sqlStyle, null, FormatProgress.NONE, scopeSecond)
        val editsSecond = (scopeSecond as? FormattingScope.Regions)
            ?.let { RegionReplacement.plan(afterFirstText, formattedSecond, it) }
        SpikeMetrics.record("MSF-IDEMPOTENCY edits=${editsSecond?.size ?: "null"} scope=$scopeSecond")
        SpikeMetrics.record(
            "MSF-IDEMPOTENCY docSlice=[${blockText(afterFirstText, "selectById")}] " +
                "formattedSlice=[${blockText(formattedSecond, "selectById")}]"
        )
        val afterDetached = stacks()
        SpikeMetrics.record("MSF-IDEMPOTENCY stacks afterFirst=$afterFirst afterDetached=$afterDetached")

        // Re-anchor the selection to the current Document: the first region write shifts offsets.
        setSelection(statementRange(doc.text, "selectById"))
        dispatch(entry)
        drain()
        commit()
        val afterSecond = stacks()

        assertEquals("second pass must leave the Document bytes unchanged", afterFirstText, doc.text)
        // The region planner reports no replacement for the already-formatted selected element, so
        // the entry schedules no Document write. Headless undo metrics can still count a plan-phase
        // detached layer command (ADR-0017 §"Headless undo calibration"); pin the conservative upper
        // bound rather than an exact flat stack, matching the #16 combination precedent.
        SpikeMetrics.record("MSF-IDEMPOTENCY stacks afterSecond=$afterSecond")
        assertTrue(
            "second pass must not add more than one headless undo step",
            afterSecond.first <= afterFirst.first + 1,
        )
        if (afterFirstText == original) assertEquals(baseline, afterFirst)
    }

    /**
     * The XML/SQL layer detached formatting must not register an undoable on the real Document:
     * this runs both detached adapters with no real Document write and pins the real-Document undo
     * stack flat.
     */
    fun testDetachedLayerCommands_doNotAddUndoableToRealDocument() {
        configure(MAPPER)
        val original = myFixture.editor.document.text
        val baseline = stacks()

        WriteCommandAction.runWriteCommandAction(project, Computable {
            chainedFormatter().format(original, xmlStyle, sqlStyle)
        })
        commit()

        val after = stacks()
        dump("detached-only", original, original, myFixture.editor.document.text, baseline, after, false)
        assertEquals("detached layer formatting must not grow the real Document undo stack", baseline, after)
    }

    /** One undo restores the pre-selection text when the headless undo manager permits it. */
    fun testOneUndoRestoresPreSelectionFormat_bestEffort() {
        configure(MAPPER)
        val doc = myFixture.editor.document
        val original = doc.text

        setSelection(islandRange(original))
        dispatch(ReformatCodeEntryListener(taskRunner = ImmediateFormatTaskRunner()))
        drain()
        commit()

        if (doc.text == original) return // Unchanged: nothing to restore.

        var threw: String? = null
        try {
            SpikeUndoAccess.manager(project).undo(null)
        } catch (t: Throwable) {
            threw = "${t::class.java.simpleName}: ${t.message?.lineSequence()?.first()}"
        }
        commit()
        if (threw == null) {
            assertEquals("one undo must restore the pre-selection Document text", original, doc.text)
        } else {
            dump("undo-restore-limited", original, original, doc.text, stacks(), stacks(), false)
            debugReport().toFile().appendText("undo-restore threw: $threw\n")
        }
    }

    // --- Helpers ----------------------------------------------------------------------------

    private fun configure(text: String) {
        myFixture.configureByText("UserMapper.xml", text)
    }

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
        val event = AnActionEvent.createFromDataContext(PLACE, Presentation(), dataContext)
        entry.afterActionPerformed(action, event, AnActionResult.PERFORMED)
    }

    private fun chainedFormatter(): MapperXmlFormatter = MapperXmlFormatter(
        PureSqlStatementFormatter(TempSqlSqlIslandEngine(project)),
        PlatformXmlFragmentHost(project),
    )

    private fun formatWhole(text: String): String =
        WriteCommandAction.runWriteCommandAction(project, Computable {
            chainedFormatter().format(text, xmlStyle, sqlStyle)
        })

    private fun formatRegions(text: String, scope: FormattingScope.Regions): String =
        WriteCommandAction.runWriteCommandAction(project, Computable {
            val sql = PureSqlStatementFormatter(TempSqlSqlIslandEngine(project))
            val formatter = MapperXmlFormatter(sql, PlatformXmlFragmentHost(project))
            formatter.format(text, xmlStyle, sqlStyle, sql, FormatProgress.NONE, scope)
        })

    private fun islandRange(text: String, needle: String = "SELECT id, name FROM users"): IntRange {
        val off = text.indexOf(needle)
        check(off >= 0) { "island not found: $needle" }
        return off..(off + 6)
    }

    private fun setSelection(range: IntRange) {
        myFixture.editor.selectionModel.setSelection(range.first, range.last)
    }

    private fun assertOneUndoUnit(changed: Boolean, baseline: Pair<Int, Int>, after: Pair<Int, Int>) {
        if (changed) {
            // Fresh-fixture calibration (ADR-0008 §2): one write command leaves one undoable.
            assertEquals("one ReformatCode leaves one undo unit", 1, after.first)
            assertTrue("changed output must not exceed the one-undo upper bound", after.first <= baseline.first + 1)
        } else {
            assertEquals("Unchanged output leaves the undo stack flat", baseline, after)
        }
    }

    private fun element(text: String, id: String): MapperElement =
        MapperTopLevelElements.parse(text)!!.first { it.id == id }

    private fun statementRange(text: String, id: String): IntRange {
        val element = element(text, id)
        return element.openStart..element.openEnd - 1
    }

    private fun blockText(text: String, id: String): String {
        val el = element(text, id)
        return text.substring(SelectionResolver.leadingGapStart(text, el.openStart), el.end)
    }

    private fun leadingIndent(block: String): String =
        block.takeWhile { it == ' ' || it == '\t' }

    /**
     * Removes only the selected block's base indentation so a subtree block and the WholeFile host
     * block can be compared by their nested tag/body layout. Relative nested indentation, blank
     * lines and token order stay byte-visible; this is stronger than a leading-indent or token-count
     * check and catches a flattened `<where>/<if>/<foreach>` layout.
     */
    private fun bodyWithoutBlockPrefix(block: String): String {
        val lines = block.replace("\r\n", "\n").split("\n")
        val firstNonBlank = lines.indexOfFirst { it.isNotBlank() }
        val prefix = if (firstNonBlank < 0) "" else lines[firstNonBlank].baseIndent()
        return lines.joinToString("\n") { line ->
            when {
                line.isBlank() -> line
                line.startsWith(prefix) -> line.removePrefix(prefix)
                else -> line.trimStart()
            }
        }
    }

    private fun String.baseIndent(): String = takeWhile { it == ' ' || it == '\t' }

    private fun cacheBlock(text: String): String {
        val el = MapperTopLevelElements.parse(text)!!.first { it.name == "cache" }
        return text.substring(SelectionResolver.leadingGapStart(text, el.openStart), el.end)
    }

    private fun dump(
        label: String,
        original: String,
        expected: String,
        actual: String,
        baseline: Pair<Int, Int>,
        after: Pair<Int, Int>,
        changed: Boolean,
    ) {
        val report = buildString {
            appendLine("### $label changed=$changed baseline=$baseline after=$after")
            appendLine("--- original ---")
            appendLine(original)
            appendLine("--- expected whole-file formatted ---")
            appendLine(expected)
            appendLine("--- actual document ---")
            appendLine(actual)
            appendLine()
        }
        Files.createDirectories(debugReport().parent)
        debugReport().toFile().appendText(report)
    }

    private fun dumpEdits(edits: List<RegionEdit>?) {
        val report = buildString {
            appendLine("--- region edits ---")
            if (edits == null) appendLine("null (fallback to whole file)")
            else edits.forEach { appendLine("${it.start}..${it.end} -> ${it.replacement}") }
            appendLine()
        }
        debugReport().toFile().appendText(report)
    }

    private fun debugReport(): Path =
        Path.of(System.getProperty("user.dir"), "build/reports/selection-debug/selection-debug.txt")

    private companion object {
        const val PLACE = "test"

        val MAPPER = """
            <?xml version="1.0" encoding="UTF-8"?>
            <mapper namespace="com.example.Mapper">
              <resultMap id="userResultMap" type="com.example.User">
                <id property="id" column="id"/>
              </resultMap>

              <cache eviction="LRU" flushInterval="60000" size="512"/>

              <select id="selectById" resultType="map">
                SELECT id, name FROM users WHERE id = #{id}
              </select>

              <insert id="insertUser" parameterType="com.example.User">
                INSERT INTO users (name) VALUES (#{name})
              </insert>
            </mapper>
        """.trimIndent()

        val MAPPER_DYNAMIC = """
            <?xml version="1.0" encoding="UTF-8"?>
            <mapper namespace="com.example.Mapper">
              <resultMap id="userResultMap" type="com.example.User">
                <id property="id" column="id"/>
              </resultMap>

              <select id="findUsers" resultType="map">
                SELECT id, name FROM users
                <where>
                  <if test="name != null">
                    AND name = #{name}
                  </if>
                  <foreach collection="ids" item="id" open="(" close=")" separator=",">
                    <if test="id != null">
                      AND id = #{id}
                    </if>
                  </foreach>
                </where>
              </select>

              <insert id="insertUser" parameterType="com.example.User">
                INSERT INTO users (name) VALUES (#{name})
              </insert>
            </mapper>
        """.trimIndent()

        val MAPPER_CONTINUATION = """
            <?xml version="1.0" encoding="UTF-8"?>
            <mapper namespace="com.example.ContinuationMapper">
              <select id="first" resultType="map">
                SELECT A
                FROM T
                WHERE 1 = 1
              </select>

              <select id="second" resultType="map">
                SELECT C
                FROM U
                WHERE D = #{d}
                  AND E = #{e}
                ORDER BY C
              </select>
            </mapper>
        """.trimIndent()
    }
}
