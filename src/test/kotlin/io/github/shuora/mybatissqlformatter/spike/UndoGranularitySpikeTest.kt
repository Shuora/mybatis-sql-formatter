package io.github.shuora.mybatissqlformatter.spike

import com.intellij.openapi.actionSystem.IdeActions
import com.intellij.openapi.application.WriteAction
import com.intellij.openapi.command.CommandProcessor
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.editor.Document
import com.intellij.psi.PsiDocumentManager
import com.intellij.testFramework.fixtures.BasePlatformTestCase

/**
 * Headless spike for issue #8, question 1 (undo granularity).
 *
 * Evidence recorded to test system-out (`SPIKE-UNDO` lines):
 *
 *  - one [WriteCommandAction] wrapping every `Document.replaceString` -> one undo step; undo
 *    restoration through the platform undo manager is recorded.
 *  - one command per `replaceString` (naive per-island writing) -> one undo step per command.
 *  - [CommandProcessor.executeCommand] directly -> the same single-command boundary as
 *    [WriteCommandAction].
 *  - `WriteAction` outside any command -> recorded as observation only; its undo grouping is
 *    platform-dependent and is not asserted.
 *  - the platform `ReformatCode` action itself produces one undo step and one undo restores the
 *    original document text.
 *
 * Test-only: nothing in `src/main` references this probe.
 */
class UndoGranularitySpikeTest : BasePlatformTestCase() {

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

    fun testSingleWriteCommandAction_oneUndoStep_restoresOriginal() {
        val original = ORIGINAL
        myFixture.configureByText("UserMapper.xml", original)
        val doc = myFixture.editor.document
        val edits = editsFor(original)

        WriteCommandAction.runWriteCommandAction(myFixture.project) {
            applyEdits(doc, edits)
        }
        commit(doc)
        val (undoAfter, redoAfter) = stacks(doc)
        SpikeMetrics.record(
            "SPIKE-UNDO mode=singleWriteCommandAction edited=${doc.text != original} " +
                "undoStack=$undoAfter redoStack=$redoAfter",
        )
        assertEquals(1, undoAfter)

        val outcome = undoAndRecord("singleWriteCommandAction", original, doc)
        if (outcome.threw == null) {
            assertEquals(original, doc.text)
            assertEquals(0, outcome.undoStack)
        }
    }

    fun testOneCommandPerReplaceString_yieldsOneUndoStepPerCommand() {
        val original = ORIGINAL
        myFixture.configureByText("UserMapper.xml", original)
        val doc = myFixture.editor.document
        val edits = editsFor(original)

        edits.forEach { edit ->
            WriteCommandAction.runWriteCommandAction(myFixture.project) {
                applyEdits(doc, listOf(edit))
            }
        }
        commit(doc)
        val (undoAfter, redoAfter) = stacks(doc)
        SpikeMetrics.record(
            "SPIKE-UNDO mode=perCommand edited=${doc.text != original} " +
                "undoStack=$undoAfter redoStack=$redoAfter",
        )
        assertEquals(edits.size, undoAfter)

        val fullyEdited = applyEditsToText(original, edits)
        val outcome = undoAndRecord("perCommand", original, doc)
        if (outcome.threw == null) {
            val partial = doc.text
            assertFalse("partial text should not equal original", partial == original)
            assertFalse("partial text should not equal fully edited", partial == fullyEdited)
            assertEquals(1, outcome.undoStack)
        }
    }

    fun testCommandProcessorDirect_oneUndoStep_restoresOriginal() {
        val original = ORIGINAL
        myFixture.configureByText("UserMapper.xml", original)
        val doc = myFixture.editor.document
        val edits = editsFor(original)

        CommandProcessor.getInstance().executeCommand(
            myFixture.project,
            { WriteAction.run<Throwable> { applyEdits(doc, edits) } },
            "spike-format",
            null,
        )
        commit(doc)
        val (undoAfter, redoAfter) = stacks(doc)
        SpikeMetrics.record(
            "SPIKE-UNDO mode=commandProcessorDirect edited=${doc.text != original} " +
                "undoStack=$undoAfter redoStack=$redoAfter",
        )
        assertEquals(1, undoAfter)

        val outcome = undoAndRecord("commandProcessorDirect", original, doc)
        if (outcome.threw == null) {
            assertEquals(original, doc.text)
        }
    }

    fun testRawWriteActionOutsideCommand_observationOnly() {
        val original = ORIGINAL
        myFixture.configureByText("UserMapper.xml", original)
        val doc = myFixture.editor.document
        val edits = editsFor(original)

        var writeThrew: String? = null
        try {
            WriteAction.run<Throwable> { applyEdits(doc, edits) }
        } catch (t: Throwable) {
            writeThrew = "${t::class.java.name}: ${t.message}"
        }
        commit(doc)
        val (undoAfter, redoAfter) = stacks(doc)
        SpikeMetrics.record(
            "SPIKE-UNDO mode=rawWriteOutsideCommand writeThrew=$writeThrew " +
                "edited=${doc.text != original} undoStack=$undoAfter redoStack=$redoAfter",
        )

        val outcome = undoAndRecord("rawWriteOutsideCommand", original, doc)
        SpikeMetrics.record(
            "SPIKE-UNDO mode=rawWriteOutsideCommand observation restored=${outcome.restored}",
        )
    }

    fun testPlatformReformatCode_oneUndoStep_restoresOriginal() {
        val original = ORIGINAL
        myFixture.configureByText("UserMapper.xml", original)
        val doc = myFixture.editor.document
        val before = doc.text

        myFixture.performEditorAction(IdeActions.ACTION_EDITOR_REFORMAT)
        val (undoAfter, redoAfter) = stacks(doc)
        SpikeMetrics.record(
            "SPIKE-UNDO mode=platformReformatCode changed=${doc.text != before} " +
                "undoStack=$undoAfter redoStack=$redoAfter",
        )
        assertEquals(1, undoAfter)

        SpikeUndoAccess.manager(myFixture.project).undo(null)
        SpikeMetrics.record(
            "SPIKE-UNDO mode=platformReformatCode afterOneUndo textRestored=${doc.text == before}",
        )
        assertEquals(before, doc.text)
    }

    private fun stacks(doc: Document): Pair<Int, Int> = SpikeUndoAccess.stacks(myFixture.project, doc)

    private fun commit(doc: Document) {
        PsiDocumentManager.getInstance(myFixture.project).commitDocument(doc)
    }

    private data class UndoOutcome(val threw: String?, val restored: Boolean, val undoStack: Int)

    private fun undoAndRecord(mode: String, original: String, doc: Document): UndoOutcome {
        val um = SpikeUndoAccess.manager(myFixture.project)
        var threw: String? = null
        try {
            um.undo(null)
        } catch (t: Throwable) {
            threw = "${t::class.java.name}: ${t.message}"
        }
        commit(doc)
        val (undoPost, redoPost) = stacks(doc)
        val restored = doc.text == original
        SpikeMetrics.record(
            "SPIKE-UNDO mode=$mode afterOneUndo threw=$threw restored=$restored " +
                "undoStack=$undoPost redoStack=$redoPost",
        )
        return UndoOutcome(threw, restored, undoPost)
    }

    private fun applyEdits(doc: Document, edits: List<Edit>) {
        edits.sortedByDescending { it.start }.forEach { doc.replaceString(it.start, it.end, it.text) }
    }

    private fun applyEditsToText(original: String, edits: List<Edit>): String {
        val sb = StringBuilder(original)
        edits.sortedByDescending { it.start }.forEach { sb.replace(it.start, it.end, it.text) }
        return sb.toString()
    }

    private fun editsFor(original: String): List<Edit> {
        val aOld = "SELECT id, name FROM users WHERE id = #{id}"
        val bOld = "SELECT id, name FROM orders WHERE status = #{status}"
        val aNew = "SELECT id,\n        name\nFROM users\nWHERE id = #{id}"
        val bNew = "SELECT id,\n        name\nFROM orders\nWHERE status = #{status}"
        val aStart = original.indexOf(aOld)
        val bStart = original.indexOf(bOld)
        check(aStart >= 0 && bStart >= 0) { "island SQL not found in fixture" }
        return listOf(
            Edit(aStart, aStart + aOld.length, aNew),
            Edit(bStart, bStart + bOld.length, bNew),
        )
    }

    companion object {
        private val ORIGINAL = """
            <?xml version="1.0" encoding="UTF-8"?>
            <mapper namespace="com.example.UserMapper">
                <select id="selectById">
                    SELECT id, name FROM users WHERE id = #{id}
                </select>
                <select id="selectByStatus">
                    SELECT id, name FROM orders WHERE status = #{status}
                </select>
            </mapper>
        """.trimIndent()
    }
}
