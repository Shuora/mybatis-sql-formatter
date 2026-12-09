package io.github.shuora.mybatissqlformatter.entry

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element
import org.w3c.dom.Node
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import javax.xml.parsers.DocumentBuilderFactory

/**
 * Registration-surface audit for issue #32 (`docs/adr/0013-scope-guard-mybatisx.md`).
 *
 * Coexistence contract with MybatisX / MyBatisCodeHelperPro (ADR-0001, ADR-0007): the plugin must
 * not compete for the formatting pipeline. That means it registers no `lang.formatter`, no
 * `CustomFormattingModelBuilder`, no `LanguageFormattingRestriction`, no `PostFormatProcessor` and no
 * injected-options provider; its only entry is the action-layer [AnActionListener] wired in
 * `plugin.xml`.
 *
 * This audit is a pure JUnit test on purpose: it reads `plugin.xml` and the `src/main/kotlin` tree
 * without a platform fixture, so the registration surface is pinned on every build rather than only
 * in the headless platform suite. Test-only probes under `src/test/.../spike` are out of scope on
 * purpose; the production tree is what ships in the IDE.
 */
class PluginDescriptorScopeAuditTest {

    private val projectRoot: Path = run {
        var dir = Paths.get(System.getProperty("user.dir")).toAbsolutePath().normalize()
        while (true) {
            val candidate = dir.resolve("src/main/resources/META-INF/plugin.xml")
            if (Files.isRegularFile(candidate)) return@run dir
            dir = dir.parent ?: break
        }
        error("Cannot locate plugin.xml under ${System.getProperty("user.dir")}")
    }
    private val pluginXml: Path = projectRoot.resolve("src/main/resources/META-INF/plugin.xml")
    private val mainSourceRoot: Path = projectRoot.resolve("src/main/kotlin")

    /**
     * The descriptor's element/attribute surface is the allowlist. Any new registration — an
     * `<extensions>` block, a service, a second listener, a keymap, a startup activity — fails
     * here until ADR-0013 records why it does not compete with a third-party formatter.
     */
    @Test
    fun descriptorDeclaresOnlyTheAllowedRegistrationSurface() {
        val xml = Files.readString(pluginXml, Charsets.UTF_8)
        // Comments document the absence of these EPs; strip them before the token check so a
        // documentation mention cannot register (or accidentally authorize) a formatter hook.
        val withoutComments = xml.replace(Regex("""<!--.*?-->""", RegexOption.DOT_MATCHES_ALL), "")
        FORBIDDEN_DESCRIPTOR_TOKENS.forEach { token ->
            assertFalse(
                "plugin.xml must not reference '$token'",
                withoutComments.lowercase().contains(token.lowercase()),
            )
        }

        val root = parseRoot()
        val childNames = root.childElements().map { it.nodeName }.toSet()
        assertEquals("plugin.xml root children", ALLOWED_ROOT_CHILDREN, childNames)

        assertFalse(
            "plugin.xml must declare no <extensions> or <extensionPoints>",
            root.getElementsByTagName("extensions").length > 0 ||
                root.getElementsByTagName("extensionPoints").length > 0,
        )
    }

    @Test
    fun descriptorSubscribesExactlyOneApplicationActionListenerEntry() {
        val root = parseRoot()

        val listenerSections = root.childElements().filter { it.nodeName == "applicationListeners" }
        assertEquals("exactly one <applicationListeners> section", 1, listenerSections.size)
        val listeners = listenerSections.single().childElements()
        assertEquals("exactly one action listener", 1, listeners.size)

        val listener = listeners.single()
        assertEquals(TOPIC, listener.getAttribute("topic"))
        assertEquals(ENTRY_LISTENER_CLASS, listener.getAttribute("class"))

        assertTrue("no project-level listener", root.childElements().none { it.nodeName == "projectListeners" })
    }

    @Test
    fun descriptorRegistersOnlyTheSmokePlaceholderAction_withoutShortcutCapture() {
        val root = parseRoot()
        val actionSections = root.childElements().filter { it.nodeName == "actions" }
        assertEquals("exactly one <actions> section", 1, actionSections.size)
        val actions = actionSections.single().childElements()
        assertEquals("exactly one action", 1, actions.size)

        val action = actions.single()
        assertEquals(SMOKE_ACTION_ID, action.getAttribute("id"))
        assertEquals(SMOKE_ACTION_CLASS, action.getAttribute("class"))
        assertFalse(
            "the placeholder action must not capture a shared shortcut",
            action.attributeNames().any { it == "use-shortcut-of" || it == "override-text" },
        )
    }

    @Test
    fun mainSourcesImplementNoFormatterBuilderRestrictionOrPostProcessor() {
        val kt = kotlinFiles()
        assertTrue("expected production Kotlin sources under $mainSourceRoot", kt.isNotEmpty())

        kt.forEach { file ->
            val text = Files.readString(file, Charsets.UTF_8)
            FORBIDDEN_SOURCE_TOKENS.forEach { token ->
                assertFalse("${file.fileName} must not reference '$token'", text.contains(token))
            }
        }
    }

    @Test
    fun productionCodeHasOneActionListenerEntryAndNoBusSubscriptionInCode() {
        val kt = kotlinFiles()
        val actionListenerFiles = kt
            .filter { Files.readString(it, Charsets.UTF_8).contains("AnActionListener") }
            .map { it.fileName.toString() }
            .toSet()
        assertEquals(setOf("ReformatCodeEntryListener.kt"), actionListenerFiles)

        kt.forEach { file ->
            val text = Files.readString(file, Charsets.UTF_8)
            assertFalse(
                "${file.fileName} must not subscribe to a message bus in production code; " +
                    "wiring lives in plugin.xml",
                text.contains(".subscribe("),
            )
        }
    }

    private fun kotlinFiles(): List<Path> =
        Files.walk(mainSourceRoot).use { stream ->
            stream.filter { Files.isRegularFile(it) && it.toString().endsWith(".kt") }.toList()
        }

    private fun parseRoot() = DocumentBuilderFactory.newInstance().apply {
        isNamespaceAware = false
        setFeature("http://xml.org/sax/features/external-general-entities", false)
        setFeature("http://xml.org/sax/features/external-parameter-entities", false)
    }.newDocumentBuilder().parse(pluginXml.toFile()).documentElement

    private fun Element.childElements(): List<Element> {
        val out = mutableListOf<Element>()
        val nodes = childNodes
        for (i in 0 until nodes.length) {
            val node: Node = nodes.item(i)
            if (node.nodeType == Node.ELEMENT_NODE) out += node as Element
        }
        return out
    }

    private fun Element.attributeNames(): List<String> {
        val out = mutableListOf<String>()
        val map = attributes
        for (i in 0 until map.length) out += map.item(i).nodeName
        return out
    }

    private companion object {
        const val TOPIC = "com.intellij.openapi.actionSystem.ex.AnActionListener"
        const val ENTRY_LISTENER_CLASS =
            "io.github.shuora.mybatissqlformatter.entry.ReformatCodeEntryListener"
        const val SMOKE_ACTION_ID = "MybatisSqlFormatter.SmokeTest"
        const val SMOKE_ACTION_CLASS =
            "io.github.shuora.mybatissqlformatter.actions.SmokeTestAction"

        val ALLOWED_ROOT_CHILDREN = setOf(
            "id",
            "name",
            "vendor",
            "description",
            "change-notes",
            "depends",
            "applicationListeners",
            "actions",
        )

        val FORBIDDEN_DESCRIPTOR_TOKENS = listOf(
            "lang.formatter",
            "postFormatProcessor",
            "formatting.injectedOptions",
            "injectedFormattingOptions",
            "customFormattingModelBuilder",
            "languageFormattingRestriction",
            "formattingModelBuilder",
            "com.intellij.lang.formatter",
        )

        val FORBIDDEN_SOURCE_TOKENS = listOf(
            "CustomFormattingModelBuilder",
            "LanguageFormattingRestriction",
            "PostFormatProcessor",
            "InjectedFormattingOptionsProvider",
            "FormattingModelBuilder",
            "com.intellij.lang.formatter",
        )
    }
}
