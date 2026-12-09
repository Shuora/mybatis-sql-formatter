package io.github.shuora.mybatissqlformatter.actions

import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.diagnostic.thisLogger

/**
 * Placeholder action: proves that the plugin descriptor is valid, the action is registered
 * and the sandbox chain works. It does no formatting and is not part of the production pipeline.
 */
class SmokeTestAction : AnAction() {

    override fun actionPerformed(event: AnActionEvent) {
        thisLogger().info(
            "Mybatis SQL Formatter smoke action invoked: ${event.presentation.text} " +
                "on project=${event.project?.name}",
        )
    }
}
