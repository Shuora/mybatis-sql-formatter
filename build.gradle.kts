import java.io.File

plugins {
    id("org.jetbrains.kotlin.jvm")
    id("org.jetbrains.intellij.platform")
}

// Resolved local platform path (from -PplatformPath=...); null when the platform is resolved
// from the JetBrains repository. The default platform in gradle.properties is the local IC
// installation, which ships no Database Tools plugin.
val platformPath: String? = providers.gradleProperty("platformPath").orNull?.takeIf { it.isNotBlank() }

// Ultimate ships the bundled Database Tools and SQL plugin under plugins/DatabaseTools. Attach it
// to the test runtime automatically when the resolved local platform actually contains it; the
// default IC platform leaves SQL support absent and the formatter degrades to a decidable no-op.
// No manual switch: presence of the plugin directory is the only condition.
val platformHasDatabaseTools: Boolean = platformPath?.let {
    File(it).resolve("plugins/DatabaseTools").isDirectory
} ?: false

dependencies {
    testImplementation("junit:junit:4.13.2")

    intellijPlatform {
        testFramework(org.jetbrains.intellij.platform.gradle.TestFrameworkType.Platform)

        if (platformPath != null) {
            local(platformPath)
        } else {
            intellijIdea(providers.gradleProperty("platformVersion"))
        }

        if (platformHasDatabaseTools) {
            bundledPlugin("com.intellij.database")
        }
    }
}

intellijPlatform {
    pluginConfiguration {
        id = "io.github.shuora.mybatissqlformatter"
        name = "Mybatis SQL Formatter"
        version = providers.gradleProperty("pluginVersion").get()
        description = """
            Formats an entire MyBatis Mapper XML file with IntelliJ IDEA's own XML and SQL code styles.
            <br/>
            Zero configuration: no plugin settings page, no extra shortcuts. The plugin hooks the standard
            <i>Reformat Code</i> action and applies <i>Code Style | XML</i> to the tags and
            <i>Code Style | SQL</i> to every SQL island inside the mapper.
        """.trimIndent()
        changeNotes = """
            <ul>
                <li>0.1.0 - initial development build.</li>
            </ul>
        """.trimIndent()
        vendor {
            name = "Shuora"
            url = "https://github.com/Shuora"
        }
        ideaVersion {
            sinceBuild = "262"
        }
    }
}
