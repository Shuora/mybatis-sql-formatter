package io.github.shuora.mybatissqlformatter.spike

import com.intellij.openapi.command.impl.UndoManagerImpl
import com.intellij.openapi.command.undo.DocumentReferenceManager
import com.intellij.openapi.command.undo.UndoManager
import com.intellij.openapi.editor.Document
import com.intellij.openapi.project.Project

/**
 * Test-only access to the project undo manager. [UndoManagerImpl] exposes the per-document undo
 * and redo stack sizes (`getStackSize`), which the public [UndoManager] interface does not; the
 * spike needs the step count as headless evidence. Production code must not use this class.
 */
internal object SpikeUndoAccess {
    fun manager(project: Project): UndoManagerImpl =
        UndoManager.getInstance(project) as UndoManagerImpl

    /** Pair(undoStackSize, redoStackSize) for the document's references. */
    fun stacks(project: Project, document: Document): Pair<Int, Int> {
        val ref = DocumentReferenceManager.getInstance().create(document)
        val um = manager(project)
        return um.getStackSize(ref, true) to um.getStackSize(ref, false)
    }

    fun resetHistory(project: Project) {
        manager(project).dropHistoryInTests()
    }
}
