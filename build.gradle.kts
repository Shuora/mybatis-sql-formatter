plugins {
    id("org.jetbrains.kotlin.jvm")
    id("org.jetbrains.intellij.platform")
}

dependencies {
    testImplementation("junit:junit:4.13.2")

    intellijPlatform {
        testFramework(org.jetbrains.intellij.platform.gradle.TestFrameworkType.Platform)
        val localPlatformPath = providers.gradleProperty("platformPath").orNull
        if (!localPlatformPath.isNullOrBlank()) {
            local(localPlatformPath)
        } else {
            intellijIdea(providers.gradleProperty("platformVersion"))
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
