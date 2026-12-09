package io.github.shuora.mybatissqlformatter.entry

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.util.stream.Collectors

/**
 * Issue #15 acceptance: the plugin adds no settings page and owns no configuration file. Code Style
 * follow-through is read live from the platform's `Code Style | SQL` and the project `SQL Dialects`
 * settings at format time; this test guards that [plugin.xml] registers no configurable extension
 * and that the packaged resources carry no second plugin XML configuration.
 */
class NoPluginSettingsPageTest {

    @Test
    fun `plugin descriptor registers no application or project settings configurable`() {
        val pluginXml = pluginDescriptor()

        assertFalse(
            "plugin.xml must not register an application settings page",
            pluginXml.contains("applicationConfigurable", ignoreCase = true),
        )
        assertFalse(
            "plugin.xml must not register a project settings page",
            pluginXml.contains("projectConfigurable", ignoreCase = true),
        )
        assertFalse(
            "plugin.xml registers no extension blocks that could host a settings page",
            pluginXml.contains("<extensions", ignoreCase = true),
        )
        assertFalse(
            "plugin.xml registers no persisted plugin component state (own configuration file)",
            pluginXml.contains("<component", ignoreCase = true),
        )
    }

    @Test
    fun `packaged resources contain only the plugin descriptor, no own settings xml`() {
        val resources = mainResourcesRoot()
        val xmlFiles = Files.walk(resources).use { walk ->
            walk.filter { Files.isRegularFile(it) }
                .filter { it.toString().endsWith(".xml") }
                .map { resources.relativize(it).toString().replace('\\', '/') }
                .collect(Collectors.toList())
        }

        assertEquals(
            "the only packaged XML resource must be META-INF/plugin.xml",
            listOf("META-INF/plugin.xml"),
            xmlFiles,
        )
    }

    private fun pluginDescriptor(): String {
        val resource = javaClass.getResource("/META-INF/plugin.xml")
        assertTrue("META-INF/plugin.xml must be on the test classpath", resource != null)
        return resource!!.openStream().bufferedReader().use { it.readText() }
    }

    private fun mainResourcesRoot(): Path {
        var dir = Paths.get(System.getProperty("user.dir")).toAbsolutePath().normalize()
        while (true) {
            val candidate = dir.resolve("src/main/resources")
            if (Files.isDirectory(candidate)) return candidate
            dir = dir.parent ?: break
        }
        error("Cannot locate src/main/resources under ${System.getProperty("user.dir")}")
    }
}
