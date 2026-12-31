package io.github.shuora.mybatissqlformatter.entry

import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.DataContext
import com.intellij.openapi.actionSystem.ex.AnActionListener
import java.lang.reflect.InvocationHandler
import java.lang.reflect.Method
import java.lang.reflect.Proxy

/**
 * Adapts [ReformatCodeEntryListener] to the `AnActionListener` interface present in the running
 * IDE. IntelliJ IDEA 181 only declares the DataContext method signatures; 2022.1+ declares the
 * AnActionResult overloads and marks the old methods deprecated/for removal. A reflective proxy
 * avoids linking to `AnActionResult` (absent in 181) and avoids overriding deprecated interface
 * methods on new builds. The 3-argument after-callback carrying an `AnActionResult` still honors
 * `isPerformed`, via reflection, when the platform calls the modern signature.
 */
object ActionListenerProxy {
    fun wrap(listener: ReformatCodeEntryListener): AnActionListener {
        val interfaceClass = AnActionListener::class.java
        return Proxy.newProxyInstance(
            interfaceClass.classLoader,
            arrayOf(interfaceClass),
            Handler(listener),
        ) as AnActionListener
    }

    private class Handler(private val listener: ReformatCodeEntryListener) : InvocationHandler {
        override fun invoke(proxy: Any, method: Method, args: Array<out Any?>?): Any? {
            when (method.name) {
                "equals" -> return proxy === args?.getOrNull(0)
                "hashCode" -> return System.identityHashCode(proxy)
                "toString" -> return "ReformatCodeEntryListenerProxy"
                "beforeActionPerformed" -> {
                    val arguments = args ?: return null
                    if (arguments.size == 2) {
                        val event = arguments[1] as AnActionEvent
                        listener.beforeActionPerformed(
                            arguments[0] as AnAction,
                            event.dataContext,
                            event,
                        )
                    } else if (arguments.size == 3) {
                        listener.beforeActionPerformed(
                            arguments[0] as AnAction,
                            arguments[1] as DataContext,
                            arguments[2] as AnActionEvent,
                        )
                    }
                    return null
                }
                "afterActionPerformed" -> {
                    val arguments = args ?: return null
                    if (arguments.size == 3) {
                        val action = arguments[0] as AnAction
                        val third = arguments[2]
                        if (third is AnActionEvent) {
                            listener.afterActionPerformed(
                                action,
                                arguments[1] as DataContext,
                                third,
                            )
                        } else {
                            if (!isPerformed(third)) return null
                            val event = arguments[1] as AnActionEvent
                            listener.afterActionPerformed(action, event.dataContext, event)
                        }
                    }
                    return null
                }
            }
            return null
        }

        private fun isPerformed(result: Any?): Boolean {
            if (result == null) return false
            return try {
                val method = result.javaClass.methods.firstOrNull {
                    it.name == "isPerformed" && it.parameterCount == 0
                } ?: return true
                method.invoke(result) as? Boolean ?: true
            } catch (_: ReflectiveOperationException) {
                true
            }
        }
    }
}
