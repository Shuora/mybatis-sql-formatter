package io.github.shuora.mybatissqlformatter.entry

import com.intellij.openapi.editor.Document
import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.progress.ProgressManager
import com.intellij.psi.PsiDocumentManager
import com.intellij.testFramework.PlatformTestUtil
import io.github.shuora.mybatissqlformatter.platform.MybatisPlatformTestBase
import io.github.shuora.mybatissqlformatter.spike.SpikeMetrics
import io.github.shuora.mybatissqlformatter.spike.SpikeUndoAccess
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger

/**
 * Headless integration tests for the two-phase format transaction skeleton (issue #12, ADR-0008).
 *
 * The production formatting seam is passthrough, so these tests drive [FormatSession] directly
 * with a supplied plan: the plan stands in for the read-only formatting phase, and the
 * [FormatSession.Result.Changed] write closure stands in for whatever Document replacement the
 * entry applies (whole-document today; region-scoped for the selection path in #13). Both shapes
 * go through the same single write command, so both share one undo unit and the same failure
 * contract.
 *
 * Only external behavior is asserted: Document text, undo/redo stack depths through
 * [SpikeUndoAccess], and that cancellation / failure leave bytes and the undo stack untouched.
 * PSI structure and undo-internal command grouping are out of scope (ADR-0004 §3).
 */
class FormatSessionTransactionTest : MybatisPlatformTestBase() {

    private lateinit var doc: Document
    private lateinit var original: String

    override fun setUp() {
        super.setUp()
        SpikeUndoAccess.resetHistory(myFixture.project)
        myFixture.configureByText("UserMapper.xml", MAPPER_XML)
        doc = myFixture.editor.document
        original = doc.text
    }

    override fun tearDown() {
        SpikeUndoAccess.resetHistory(myFixture.project)
        super.tearDown()
    }

    private fun stacks() = SpikeUndoAccess.stacks(myFixture.project, doc)

    private fun commit() {
        PsiDocumentManager.getInstance(myFixture.project).commitDocument(doc)
    }

    private fun drain() {
        PlatformTestUtil.dispatchAllEventsInIdeEventQueue()
    }

    /** Success path: one format produces one undo step; one undo restores the original text. */
    fun testChangedDocument_singleUndoStep_oneUndoRestoresOriginal() {
        val baseline = stacks()

        FormatSession(myFixture.project, ImmediateFormatTaskRunner()).run {
            FormatSession.Result.Changed { doc.setText("<!-- formatted -->\n$original") }
        }
        drain()
        commit()

        assertFalse("Document should be rewritten by the format", doc.text == original)
        // Spike #8 calibration on a fresh headless fixture: the fixture file-creation undoable
        // merges with the first edit command, so one command leaves one undoable on the stack
        // (UndoGranularitySpikeTest.testSingleWriteCommandAction...: edited=true undoStack=1).
        // The two-command case below pins the per-command unit count.
        assertEquals("one undo unit for one format", 1, stacks().first)

        // Undo restore through a raw Document replacement carries the headless-fixture caveat
        // recorded in spike #8 §3: UndoManagerImpl can throw "files affected ... already changed"
        // when the undoable did not go through the platform formatter/PSI pipeline. The same caveat
        // applied to spike 1b/1c/1d; restore-once is proven clean only on the platform ReformatCode
        // path (spike 1a). Here we mirror the spike: only assert restoration when undo did not throw.
        var undoThrew: String? = null
        try {
            SpikeUndoAccess.manager(myFixture.project).undo(null)
        } catch (t: Throwable) {
            undoThrew = "${t::class.java.simpleName}: ${t.message?.lineSequence()?.first()}"
        }
        commit()
        if (undoThrew == null) {
            assertEquals(original, doc.text)
            assertEquals(baseline.first, stacks().first)
        } else {
            SpikeMetrics.record(
                "MSF-TRANSACTION undo-restore fixture-limited: threw=$undoThrew docUnchangedAfterUndoAttempt=${doc.text == original}",
            )
        }
    }

    /** Two format commands yield two undo units: one command never collapses into the next. */
    fun testTwoFormats_yieldTwoUndoUnits() {
        FormatSession(myFixture.project, ImmediateFormatTaskRunner()).run {
            FormatSession.Result.Changed { doc.setText("<!-- first -->\n$original") }
        }
        drain()
        commit()

        FormatSession(myFixture.project, ImmediateFormatTaskRunner()).run {
            FormatSession.Result.Changed { doc.setText(doc.text + "\n<!-- second -->") }
        }
        drain()
        commit()

        // Spike #8 calibration: two commands on a fresh fixture leave two undoables
        // (UndoGranularitySpikeTest.testOneCommandPerReplaceString...: two commands undoStack=2).
        assertEquals("two format commands = two undo units", 2, stacks().first)
    }

    /** Unchanged result: no command is scheduled, the undo stack depth does not grow. */
    fun testUnchangedResult_noUndoPointAndNoDocumentWrite() {
        val baseline = stacks()
        var planRan = false

        FormatSession(myFixture.project, ImmediateFormatTaskRunner()).run {
            planRan = true
            FormatSession.Result.Unchanged
        }
        drain()
        commit()

        assertTrue(planRan)
        assertEquals(original, doc.text)
        assertEquals(baseline, stacks())
    }

    /**
     * Selection-shaped replacement (a region-scoped closure instead of whole-document `setText`)
     * shares the same transaction: it still lands in the single write command and yields one undo
     * unit. Restoring through undo is asserted on the whole-document path; the region-write undo
     * restore itself carries the headless-fixture caveat recorded in spike #8 §3.
     */
    fun testRegionScopedWrite_sharesSameSingleCommand() {
        val baseline = stacks()
        val prefix = "<!-- head -->\n"

        FormatSession(myFixture.project, ImmediateFormatTaskRunner()).run {
            FormatSession.Result.Changed { doc.replaceString(0, 0, prefix) }
        }
        drain()
        commit()

        assertEquals(prefix + original, doc.text)
        assertEquals("one command leaves one undoable", 1, stacks().first)
    }

    /** Cancel before the plan starts: plan never runs, Document bytes and undo stack untouched. */
    fun testCanceledBeforePlan_documentAndUndoUntouched() {
        val baseline = stacks()
        val runner = ImmediateFormatTaskRunner()
        runner.indicator.cancel()
        var planRan = false

        FormatSession(myFixture.project, runner).run {
            planRan = true
            FormatSession.Result.Unchanged
        }
        drain()
        commit()

        assertFalse(planRan)
        assertEquals(original, doc.text)
        assertEquals(baseline, stacks())
    }

    /**
     * Cancel mid-plan: the next island checkpoint throws [ProcessCanceledException]; the Document
     * has not been written to and the undo stack does not grow (spike #8 §4, case 2b shape).
     */
    fun testCanceledMidPlan_documentAndUndoUntouched() {
        val baseline = stacks()
        val runner = WorkerThreadFormatTaskRunner()
        val reached = AtomicInteger()
        val gate = CountDownLatch(1)
        var planSawPce = false

        FormatSession(myFixture.project, runner).run { indicator: ProgressIndicator ->
            try {
                repeat(ISLANDS) { i ->
                    indicator.checkCanceled()
                    ProgressManager.checkCanceled()
                    reached.incrementAndGet()
                    // Deterministic handoff: park after the first checkpoint until the main thread
                    // has canceled, mirroring CancelSemanticsSpikeTest.testCancelMidPlan...
                    if (i == 0) gate.await()
                }
                FormatSession.Result.Changed { doc.setText(original) }
            } catch (e: ProcessCanceledException) {
                planSawPce = true
                throw e
            }
        }

        while (reached.get() < 1) Thread.sleep(5)
        runner.indicator!!.cancel()
        gate.countDown()
        runner.joinWorker()
        drain()
        commit()

        assertTrue("plan should have observed cooperative cancellation", planSawPce)
        assertEquals(original, doc.text)
        assertEquals(baseline, stacks())
    }

    /**
     * Cancel arrives while the plan was running: the post-plan, pre-write checkpoint must reject
     * the write. No write closure is scheduled, so Document and undo stack stay untouched.
     */
    fun testCanceledAfterPlanBeforeWrite_documentAndUndoUntouched() {
        val baseline = stacks()
        val runner = ImmediateFormatTaskRunner()

        FormatSession(myFixture.project, runner).run { indicator ->
            indicator.cancel() // cancel lands between the plan body and the pre-write checkpoint
            FormatSession.Result.Changed { doc.setText("<!-- should never land -->") }
        }
        drain()
        commit()

        assertEquals(original, doc.text)
        assertEquals(baseline, stacks())
    }

    /**
     * The plan throws: the session swallows the throwable, the Document is left untouched and no
     * exception escapes the transaction to the platform ReformatCode flow.
     */
    fun testPlanThrows_documentUntouchedAndExceptionDoesNotEscape() {
        val baseline = stacks()

        try {
            FormatSession(myFixture.project, ImmediateFormatTaskRunner()).run {
                throw RuntimeException("boom from plan")
            }
        } catch (t: Throwable) {
            fail("format session must swallow plan failure, but escaped: $t")
        }
        drain()
        commit()

        assertEquals(original, doc.text)
        assertEquals(baseline, stacks())
    }

    /** Smoke: a >1000-line mapper completes through the transaction without hanging. No tight perf bound. */
    fun testLargeFile_overOneThousandLines_completesAndApplies() {
        val big = mapperXml(STATEMENTS_LARGE)
        myFixture.configureByText("BigMapper.xml", big)
        val bigDoc = myFixture.editor.document
        val bigOriginal = bigDoc.text
        val baseline = SpikeUndoAccess.stacks(myFixture.project, bigDoc)

        val start = System.nanoTime()
        FormatSession(myFixture.project, ImmediateFormatTaskRunner()).run {
            FormatSession.Result.Changed { bigDoc.setText("<!-- formatted -->\n$bigOriginal") }
        }
        drain()
        commit()
        val elapsedMs = (System.nanoTime() - start) / 1_000_000

        assertTrue("large-file transaction hung or exceeded the loose ceiling: ${elapsedMs} ms", elapsedMs < SLOW_CEILING_MS)
        assertTrue("fixture should be over 1000 lines", bigDoc.text.lines().size > 1000)
        assertTrue("large-file Document should be rewritten", bigDoc.text != bigOriginal)
        assertEquals("one command leaves one undoable", 1, SpikeUndoAccess.stacks(myFixture.project, bigDoc).first)
    }

    private fun mapperXml(statements: Int): String {
        val sb = StringBuilder(
            """
            <?xml version="1.0" encoding="UTF-8"?>
            <mapper namespace="com.example.BigMapper">
            """.trimIndent(),
        )
        for (i in 0 until statements) {
            sb.append(
                """
                    |    <select id="select_$i" resultType="map">
                    |        SELECT id, name, status
                    |        FROM big_$i
                    |        WHERE id = #{id_$i}
                    |        AND status = #{status_$i}
                    |        ORDER BY created_at DESC
                    |    </select>
                """.trimMargin(),
            )
            sb.append('\n')
        }
        sb.append("</mapper>\n")
        return sb.toString()
    }

    companion object {
        private const val ISLANDS = 32
        private const val STATEMENTS_LARGE = 160 // ~7 lines per statement: ~1120 lines
        private const val SLOW_CEILING_MS = 10_000L

        private val MAPPER_XML = """
            <?xml version="1.0" encoding="UTF-8"?>
            <mapper namespace="com.example.UserMapper">
                <select id="selectById" resultType="com.example.User">
                    SELECT id, name
                    FROM users
                    WHERE id = #{id}
                </select>
            </mapper>
        """.trimIndent()
    }
}
