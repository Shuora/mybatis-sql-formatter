package io.github.shuora.mybatissqlformatter.spike

import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.AnActionResult
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.actionSystem.ex.AnActionListener
import com.intellij.psi.formatter.FormatterUtil

/**
 * Probe B: subscribed to [AnActionListener.TOPIC].
 *
 * The action layer is observed before any formatter or `LanguageFormattingRestriction` is
 * consulted, so the probe receives a Reformat Code invocation even when formatting itself is
 * refused for the file.
 */
class ReformatActionListenerProbe : AnActionListener {

    override fun afterActionPerformed(
        action: AnAction,
        event: AnActionEvent,
        result: AnActionResult,
    ) {
        val file = event.getData(CommonDataKeys.VIRTUAL_FILE)
        val editor = event.getData(CommonDataKeys.EDITOR)
        val selection = editor?.selectionModel
        val hasSelection = selection?.hasSelection()
        val selectionLength =
            if (hasSelection == true) selection.selectionEnd - selection.selectionStart else null
        SpikeObservations.add(
            ProbeObservation(
                probe = PROBE,
                phase = "afterActionPerformed",
                actionId = ActionManager.getInstance().getId(action),
                actionClass = action::class.java.name,
                fileName = file?.name,
                fileType = file?.fileType?.name,
                language = null,
                rootTag = null,
                hasSelection = hasSelection,
                selectionLength = selectionLength,
                explicitReformat = FormatterUtil.isFormatterCalledExplicitly(),
            ),
        )
    }

    companion object {
        const val PROBE = "AnActionListener"
    }
}
