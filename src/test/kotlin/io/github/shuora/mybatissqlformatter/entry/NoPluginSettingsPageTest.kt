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
 * Issue #15 acceptance: the plugin adds no settings page and owns no settings file. Code Style
 * follow-through is read live from the platform's `Code Style | SQL` and the project `SQL Dialects`
 * settings at format time; this test guards that [plugin.xml] registers no configurable or
 * persisted component extension and that the packaged XML resources are only the plugin descriptor
 * plus the intentionally empty conditional descriptor required by the optional `com.intellij.database`
 * dependency.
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
            "plugin.xml registers no persisted project or module component state",
            pluginXml.contains("<project-components", ignoreCase = true) ||
                pluginXml.contains("<module-components", ignoreCase = true),
        )
        assertTrue(
            "optional database dependency must point to its conditional descriptor",
            pluginXml.contains(
                """optional="true" config-file="mybatis-sql-formatter-database.xml"""",
            ),
        )
    }

    @Test
    fun `packaged xml resources are the plugin descriptor plus the empty database descriptor`() {
        val resources = mainResourcesRoot()
        val xmlFiles = Files.walk(resources).use { walk ->
            walk.filter { Files.isRegularFile(it) }
                .filter { it.toString().endsWith(".xml") }
                .map { resources.relativize(it).toString().replace('\\', '/') }
                .sorted()
                .collect(Collectors.toList())
        }

        assertEquals(
            "packaged XML resources must be META-INF/plugin.xml and the empty database config-file",
            listOf(
                "META-INF/mybatis-sql-formatter-database.xml",
                "META-INF/plugin.xml",
            ),
            xmlFiles,
        )

        val databaseDescriptor = javaClass
            .getResource("/META-INF/mybatis-sql-formatter-database.xml")
        assertTrue(
            "META-INF/mybatis-sql-formatter-database.xml must be on the test classpath",
            databaseDescriptor != null,
        )
        val text = databaseDescriptor!!.openStream().bufferedReader().use { it.readText() }
        assertFalse(
            "the conditional database descriptor must register no extensions",
            text.contains("<extensions", ignoreCase = true),
        )
        assertFalse(
            "the conditional database descriptor must register no component",
            text.contains("<component", ignoreCase = true),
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
