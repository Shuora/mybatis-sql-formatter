package io.github.shuora.mybatissqlformatter.spike

import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.editor.Document
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.openapi.progress.util.ProgressIndicatorBase
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Headless spike for issue #8, question 2 (cancel semantics).
 *
 * The simulated production pipeline has two phases:
 *
 *  1. Read-only plan building over SQL islands, with a cancellation checkpoint per island. No
 *     document write happens in this phase.
 *  2. Once the plan is complete and uncancelled, every replacement is applied inside one
 *     [WriteCommandAction].
 *
 * Evidence recorded to test system-out (`SPIKE-CANCEL` lines):
 *
 *  - cancel before the plan starts: [ProcessCanceledException], document bytes unchanged, undo
 *    stack unchanged from the fresh-fixture baseline.
 *  - cancel after the first checkpoint: PCE at the next checkpoint, document unchanged, undo
 *    stack unchanged.
 *  - no checkpoint in the loop: `ProgressIndicator.cancel()` is cooperative; the task completes
 *    and the plan would still be applied unless the producer re-checks before writing.
 *  - unsafe interleaving (a replacement written inside the cancelable progress section): after
 *    cancellation the document is partially rewritten and carries one undo step; this is the
 *    failure mode the production design must avoid.
 *
 * Checkpoint note: under a platform `Task` / `runProcessWithProgressSynchronously` the task
 * indicator is the current progress indicator, so `ProgressManager.checkCanceled()` checks it.
 * This spike drives `ProgressManager.runProcess` directly with an explicit [ProgressIndicator],
 * so the checkpoint is `indicator.checkCanceled()`; the production recommendation is to check at
 * every island boundary and once more before applying the write command.
 *
 * Test-only: nothing in `src/main` references this probe.
 */
class CancelSemanticsSpikeTest : BasePlatformTestCase() {

    private data class Edit(val start: Int, val end: Int, val text: String)

    override fun setUp() {
        super.setUp()
        SpikeMetrics.reset()
        SpikeUndoAccess.resetHistory(myFixture.project)
    }

    override fun tearDown() {
        SpikeUndoAccess.resetHistory(myFixture.project)
        SpikeMetrics.reset()
        super.tearDown()
    }

    fun testCancelBeforeStart_documentUntouchedAndUndoStackEmpty() {
        val original = fixture(ISLANDS)
        myFixture.configureByText("CancelMapper.xml", original)
        val doc = myFixture.editor.document
        val edits = editsFor(original)
        val baseline = SpikeUndoAccess.stacks(myFixture.project, doc)

        val indicator = ProgressIndicatorBase()
        indicator.cancel()
        var pce = false
        var plan: List<Edit>? = null
        try {
            ProgressManager.getInstance().runProcess(
                { plan = buildPlan(edits, indicator, checkpoints = true, reached = null, gate = null) },
                indicator,
            )
        } catch (e: ProcessCanceledException) {
            pce = true
        }

        val after = SpikeUndoAccess.stacks(myFixture.project, doc)
        SpikeMetrics.record(
            "SPIKE-CANCEL scenario=cancelBeforeStart pce=$pce planBuilt=${plan != null} " +
                "docUnchanged=${doc.text == original} undoStackBefore=${baseline.first} " +
                "undoStackAfter=${after.first} redoStackAfter=${after.second}",
        )
        assertTrue(pce)
        assertEquals(original, doc.text)
        assertEquals(baseline.first, after.first)
    }

    fun testCancelMidPlan_documentUntouchedAndUndoStackEmpty() {
        val original = fixture(ISLANDS)
        myFixture.configureByText("CancelMapper.xml", original)
        val doc = myFixture.editor.document
        val edits = editsFor(original)
        val baseline = SpikeUndoAccess.stacks(myFixture.project, doc)

        val indicator = ProgressIndicatorBase()
        val reached = AtomicInteger(0)
        val canceled = AtomicBoolean(false)
        val gate = CountDownLatch(1)
        var plan: List<Edit>? = null
        val worker = Thread {
            try {
                ProgressManager.getInstance().runProcess(
                    { plan = buildPlan(edits, indicator, checkpoints = true, reached = reached, gate = gate) },
                    indicator,
                )
            } catch (e: ProcessCanceledException) {
                canceled.set(true)
            }
        }
        worker.start()
        while (reached.get() < 2) Thread.sleep(5)
        indicator.cancel()
        gate.countDown()
        worker.join(10_000)
        assertFalse("worker did not finish", worker.isAlive)

        val after = SpikeUndoAccess.stacks(myFixture.project, doc)
        SpikeMetrics.record(
            "SPIKE-CANCEL scenario=cancelMidPlan pce=${canceled.get()} reached=${reached.get()} " +
                "docUnchanged=${doc.text == original} undoStackBefore=${baseline.first} " +
                "undoStackAfter=${after.first} redoStackAfter=${after.second}",
        )
        assertTrue(canceled.get())
        assertEquals(original, doc.text)
        assertEquals(baseline.first, after.first)
    }

    fun testNoCheckpoint_cancelIsCooperative_taskCompletesAnyway() {
        val original = fixture(ISLANDS)
        myFixture.configureByText("CancelMapper.xml", original)
        val doc = myFixture.editor.document
        val edits = editsFor(original)

        val indicator = ProgressIndicatorBase()
        val reached = AtomicInteger(0)
        var completed = false
        var plan: List<Edit>? = null
        val worker = Thread {
            ProgressManager.getInstance().runProcess(
                { plan = buildPlan(edits, indicator, checkpoints = false, reached = reached, gate = null) },
                indicator,
            )
            completed = true
        }
        worker.start()
        while (reached.get() < 2) Thread.sleep(5)
        indicator.cancel()
        worker.join(10_000)
        assertFalse("worker did not finish", worker.isAlive)

        SpikeMetrics.record(
            "SPIKE-CANCEL scenario=noCheckpoint indicatorCanceled=${indicator.isCanceled} " +
                "completed=$completed planSize=${plan?.size} docUnchanged=${doc.text == original}",
        )
        assertTrue(completed)
        assertTrue(indicator.isCanceled)
        // Risk evidence: with no checkpoint the cancellation is ignored; a producer that applies
        // the plan after runProcess returns would write despite cancel.
    }

    fun testInterleavedWrite_afterCancel_leavesPartialDocument() {
        val original = fixture(ISLANDS)
        myFixture.configureByText("CancelMapper.xml", original)
        val doc = myFixture.editor.document
        val edits = editsFor(original)

        val indicator = ProgressIndicatorBase()
        var pce = false
        try {
            ProgressManager.getInstance().runProcess(
                {
                    edits.indices.forEach { i ->
                        if (i == 1) applyEdits(doc, listOf(edits[0]))
                        ProgressManager.checkCanceled()
                        indicator.checkCanceled()
                        if (i == 2) indicator.cancel()
                    }
                },
                indicator,
            )
        } catch (e: ProcessCanceledException) {
            pce = true
        }

        val expectedPartial = applyEditsToText(original, listOf(edits[0]))
        val after = SpikeUndoAccess.stacks(myFixture.project, doc)
        SpikeMetrics.record(
            "SPIKE-CANCEL scenario=interleavedWrite pce=$pce partialWrite=${doc.text == expectedPartial} " +
                "docUnchanged=${doc.text == original} undoStack=${after.first} redoStack=${after.second}",
        )
        assertTrue(pce)
        assertEquals(expectedPartial, doc.text)
        assertFalse("document should not be untouched after partial write", doc.text == original)
        assertEquals(1, after.first)
    }

    private fun buildPlan(
        edits: List<Edit>,
        indicator: ProgressIndicator,
        checkpoints: Boolean,
        reached: AtomicInteger?,
        gate: CountDownLatch?,
    ): List<Edit> {
        val plan = mutableListOf<Edit>()
        edits.indices.forEach { i ->
            if (checkpoints) {
                ProgressManager.checkCanceled()
                indicator.checkCanceled()
            }
            reached?.incrementAndGet()
            // Deterministic handoff: park after the second checkpoint until the main thread has
            // canceled, so the cancellation is observed at the next checkpoint rather than racing
            // the (very short) plan loop.
            if (i == 1 && gate != null) {
                try {
                    gate.await()
                } catch (e: InterruptedException) {
                    throw ProcessCanceledException()
                }
            }
            plan += edits[i]
        }
        return plan
    }

    private fun applyEdits(doc: Document, edits: List<Edit>) {
        WriteCommandAction.runWriteCommandAction(myFixture.project) {
            edits.sortedByDescending { it.start }.forEach { doc.replaceString(it.start, it.end, it.text) }
        }
    }

    private fun applyEditsToText(original: String, edits: List<Edit>): String {
        val sb = StringBuilder(original)
        edits.sortedByDescending { it.start }.forEach { sb.replace(it.start, it.end, it.text) }
        return sb.toString()
    }

    private fun fixture(islands: Int): String {
        val sb = StringBuilder(
            """
            <?xml version="1.0" encoding="UTF-8"?>
            <mapper namespace="com.example.CancelMapper">
            """.trimIndent(),
        )
        for (i in 0 until islands) {
            sb.append(
                """
                    |    <select id="select_$i" resultType="map">
                    |        SELECT * FROM t_$i WHERE id = #{id_$i}
                    |    </select>
                """.trimMargin(),
            )
            sb.append('\n')
        }
        sb.append("</mapper>\n")
        return sb.toString()
    }

    private fun editsFor(original: String): List<Edit> {
        val edits = mutableListOf<Edit>()
        for (i in 0 until ISLANDS) {
            val old = "SELECT * FROM t_$i WHERE id = #{id_$i}"
            val new = "SELECT *\nFROM t_$i\nWHERE id = #{id_$i}"
            val start = original.indexOf(old)
            check(start >= 0) { "island SQL $i not found in fixture" }
            edits += Edit(start, start + old.length, new)
        }
        return edits
    }

    companion object {
        private const val ISLANDS = 32
    }
}
