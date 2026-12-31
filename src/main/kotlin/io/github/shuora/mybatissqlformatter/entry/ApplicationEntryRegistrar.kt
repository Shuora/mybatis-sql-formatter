package io.github.shuora.mybatissqlformatter.entry

import com.intellij.openapi.Disposable
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.ex.AnActionListener
import com.intellij.openapi.application.ApplicationManager
import com.intellij.util.messages.MessageBusConnection
import com.intellij.util.messages.Topic

/**
 * Stateless application component declared in plugin.xml. IntelliJ IDEA 181 has neither
 * `<applicationListeners>` in plugin.xml nor `AnActionListener.TOPIC`; it exposes
 * `ActionManager.addAnActionListener`. Newer IDEs expose the message-bus topic and may no longer
 * expose the old registration method, so both paths are resolved reflectively at startup. The
 * descriptor component itself is supported by every build from 181 through 262+.
 */
class ApplicationEntryRegistrar : Disposable {
    private val listener: AnActionListener = ActionListenerProxy.wrap(ReformatCodeEntryListener())
    private var connection: MessageBusConnection? = null
    private var legacyRegistered = false

    init {
        val topicField = try {
            AnActionListener::class.java.getField("TOPIC")
        } catch (_: NoSuchFieldException) {
            null
        }
        if (topicField != null) {
            @Suppress("UNCHECKED_CAST")
            val topic = topicField.get(null) as Topic<AnActionListener>
            val messageBusConnection = ApplicationManager.getApplication().messageBus.connect()
            messageBusConnection.subscribe(topic, listener)
            connection = messageBusConnection
        } else {
            val actionManager = ActionManager.getInstance()
            val addListener = actionManager.javaClass.getMethod("addAnActionListener", AnActionListener::class.java)
            addListener.invoke(actionManager, listener)
            legacyRegistered = true
        }
    }

    override fun dispose() {
        connection?.disconnect()
        connection = null
        if (legacyRegistered) {
            try {
                val actionManager = ActionManager.getInstance()
                val removeListener =
                    actionManager.javaClass.getMethod("removeAnActionListener", AnActionListener::class.java)
                removeListener.invoke(actionManager, listener)
            } catch (_: ReflectiveOperationException) {
            }
            legacyRegistered = false
        }
    }
}
