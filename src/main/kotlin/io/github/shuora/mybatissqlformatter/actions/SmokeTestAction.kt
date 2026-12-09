package io.github.shuora.mybatissqlformatter.actions

import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.diagnostic.thisLogger

/**
 * Legacy placeholder action, retained only until the pending file-level deletion is confirmed.
 *
 * This class was unregistered from `plugin.xml` in issue #39 (review follow-up): the descriptor no
 * longer declares any `<actions>` / `<action>`, so the platform never loads or instantiates this
 * class, and no production source references it. It was never part of the formatting pipeline and
 * does no formatting.
 *
 * The file itself stays under the no-deletion confirmation policy of the #39 follow-up: deleting
 * `actions/SmokeTestAction.kt` (and the now-empty `actions` package) is pending user confirmation.
 * Tests pin the registration surface on the descriptor and on references outside this package; they
 * must not assert this file's absence, so the later file deletion cannot turn a green build red.
 */
class SmokeTestAction : AnAction() {

    override fun actionPerformed(event: AnActionEvent) {
        thisLogger().info(
            "Mybatis SQL Formatter smoke action invoked: ${event.presentation.text} " +
                "on project=${event.project?.name}",
        )
    }
}
