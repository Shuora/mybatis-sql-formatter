import java.io.File

plugins {
    id("org.jetbrains.kotlin.jvm")
    id("org.jetbrains.intellij.platform")
}

// Resolved local platform path (from -PplatformPath=...); null when the platform is resolved
// from the JetBrains repository. The default platform in gradle.properties is the local IC
// installation, which ships no Database Tools plugin.
val platformPath: String? = providers.gradleProperty("platformPath").orNull?.takeIf { it.isNotBlank() }

// Marketplace vendor email is set in gradle.properties (`marketplaceVendorEmail`);
// pass -PmarketplaceVendorEmail=... to override it for a build.
val marketplaceVendorEmail: String? = providers.gradleProperty("marketplaceVendorEmail").orNull?.takeIf { it.isNotBlank() }

// Ultimate ships the bundled Database Tools and SQL plugin under plugins/DatabaseTools. Attach it
// to the test runtime automatically when the resolved local platform actually contains it; the
// default IC platform leaves SQL support absent and the formatter degrades to a decidable no-op.
// No manual switch: presence of the plugin directory is the only condition.
val platformHasDatabaseTools: Boolean = platformPath?.let {
    File(it).resolve("plugins/DatabaseTools").isDirectory
} ?: false

// Issue #31: optional local MyBatisCodeHelperPro 3.7.3 plugin directory attached to the test
// runtime so the coexistence E2E runs against two real plugin descriptors (MBC + this plugin), not a
// descriptor-level simulation. MBC depends on com.intellij.modules.java, which Community does not
// provide, so the attachment is gated on the local Ultimate platform (DatabaseTools present) and on
// the prepared plugin directory existing on disk. `-PattachMbc=false` disables it;
// `-PmbcPluginPath=/path/to/MyBatisCodeHelper-Pro` overrides the prepared directory. The test class
// degrades to skipped assertions when MBC is absent rather than failing the IC leg.
//
// The prepared directory is produced by `scripts/prepare-mbc-test-plugin.sh`: MBC 3.7.3 bundles a
// Kotlin 1.9 stdlib/reflect that shadows the platform Kotlin 2.4 stdlib on the shared headless test
// classpath and trips "Debug metadata version mismatch: Expected 1, got 2" fatal coroutine errors
// during project setup (see docs/research/mbc-coexistence-e2e.md §5). The script prunes those bundled
// Kotlin and JetBrains annotations jars so the platform Kotlin runtime wins.
val mbcPluginDir: File? = run {
    val configured = providers.gradleProperty("mbcPluginPath").orNull?.takeIf { it.isNotBlank() }
    val candidate = configured?.let { File(it) } ?: File("/home/shuora/.cache/msf-agent/mbc/v373/attached/MyBatisCodeHelper-Pro")
    candidate.takeIf { it.isDirectory }
}
val attachMbc: Boolean = providers.gradleProperty("attachMbc").orNull
    ?.takeIf { it.isNotBlank() }
    ?.let { it != "false" && it != "0" } ?: true

dependencies {
    testImplementation("junit:junit:4.13.2")

    intellijPlatform {
        testFramework(org.jetbrains.intellij.platform.gradle.TestFrameworkType.Platform)
        zipSigner()

        if (platformPath != null) {
            local(platformPath)
        } else {
            intellijIdea(providers.gradleProperty("platformVersion"))
        }

        if (platformHasDatabaseTools) {
            bundledPlugin("com.intellij.database")
        }

        // Issue #31: real MBC 3.7.3 plugin in the IU test runtime, side by side with this plugin.
        if (platformHasDatabaseTools && mbcPluginDir != null && attachMbc) {
            testLocalPlugin(mbcPluginDir)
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
            <i>Code Style | SQL</i> to every SQL statement inside the mapper, using your current SQL dialect
            and formatting settings.
            <br/>
            <b>Requirements:</b> works in any IntelliJ IDEA edition, including Community — no Ultimate
            subscription is required to install the plugin or to format the XML layer. Formatting SQL
            statements additionally uses the Database Tools and SQL plugin where available (bundled with
            IntelliJ IDEA Ultimate, DataGrip, PyCharm Professional and other JetBrains IDEs that include
            it); without it the plugin still formats the XML layer and leaves SQL text unchanged.
            <br/>
            <b>Privacy:</b> no telemetry, no network access, no data collection.
            <br/>
            <b>Support and source:</b> <a href="https://github.com/Shuora/mybatis-sql-formatter">GitHub repository</a>
        """.trimIndent()
        changeNotes = """
            <ul>
                <li>0.6.0 - whole-statement layout now expands eligible own-line &lt;include&gt; references (literal local refid, unique pure-SQL &lt;sql&gt; body) into the statement, lets the platform format it as a complete SQL statement, and collapses the span back to the original include tag; top-level clauses after an include (where / group by / having / order by / limit / union) now align on the statement base column.</li>
                <li>0.5.1 - new MyBatis-bird plugin icon; cleared the Marketplace verification warnings: replaced the deprecated CodeStyleSettingsManager lookup with CodeStyle.getSettings and declared the empty conditional descriptor required by the optional Database Tools dependency. No formatting behaviour change.</li>
                <li>0.5.0 - whole statements are now laid out by the platform SQL formatter (Code Style | SQL) as one unit: boundary tags travel as comment markers, clause tags (where / set / trim / foreach) contribute ghost SQL tokens, and tags are welded back at the columns the platform chose; the 0.4.x FROM/JOIN grid and Boundary Tag aligner remain only as the fallback when the platform formatter is unavailable or its output cannot be welded.</li>
                <li>0.4.2 - boundary tags inside a gridded statement follow the SQL grid:
                    container tags (<i>where</i>, <i>if</i>, <i>foreach</i>, ...) land on the
                    level column of their bracket depth, leaf tags (<i>include</i>, <i>bind</i>)
                    follow the previous SQL line, and the whole subtree shifts as one block.</li>
                <li>0.4.1 - the FROM/JOIN grid now follows <i>Code Style | SQL</i>: the indent unit
                    is read from SQL IndentOptions, <i>from</i> and joins share one column per level,
                    and inline <i>on</i> / long join lines are no longer forcibly wrapped.</li>
                <li>0.4.0 - the FROM/JOIN area of a statement is laid out on one column grid:
                    every <i>join</i> of a statement shares a column, each top-level <i>on</i> sits
                    one indent unit deeper, a derived-table body starts one unit deeper than its
                    join and its closing parenthesis falls back, a <i>left join (select ...</i> line
                    that would pass the SQL code style's right margin breaks after the parenthesis,
                    and <i>max (</i> becomes <i>max(</i>. The layout is now produced by the plugin
                    itself instead of being inherited from the platform SQL formatter, so it is the
                    same on the first pass and on every later Reformat Code, and on a statement
                    whose tail is dynamic (&lt;where&gt; ... group by ... ) alias on ... &lt;foreach&gt;).</li>
                <li>0.3.0 - the mapper tag scan now respects quotes, so a bare &gt; inside an OGNL
                    test (&lt;if test="list.length &gt; 0"&gt;) no longer truncates the tag and leaks
                    the remainder into the SQL; a statement whose boundary sentinels cost the
                    formatter its parse is re-run with comment-shaped sentinels, so the tail after
                    &lt;where&gt; (group by ... ) alias, on ..., a run of left joins) is indented
                    again; formatting now runs to a fixed point, so a second Reformat Code is a
                    no-op.</li>
                <li>0.2.0 - formats a statement as one unit, so a SQL island that is only a
                    statement fragment (for example the FROM/JOIN part after an &lt;include/&gt;)
                    is no longer left in its source layout: parenthesized derived tables get the
                    same line breaks and relative indentation as an ordinary .sql file.</li>
                <li>0.1.0 - initial development build.</li>
            </ul>
        """.trimIndent()
        vendor {
            name = "Shuora"
            url = "https://github.com/Shuora"
            if (marketplaceVendorEmail != null) {
                email = marketplaceVendorEmail
            }
        }
        ideaVersion {
            sinceBuild = "262"
        }
    }

    // Marketplace credentials come from the environment and are never committed:
    //   CERTIFICATE_CHAIN / PRIVATE_KEY / PRIVATE_KEY_PASSWORD -> signPlugin (auto-runs before publishPlugin)
    //   PUBLISH_TOKEN -> publishPlugin (first upload must be done manually via plugins.jetbrains.com/author/me)
    // See docs/marketplace/README.md for the signing-key setup and upload checklist.
    publishing {
        token = providers.environmentVariable("PUBLISH_TOKEN")
    }

    signing {
        certificateChain = providers.environmentVariable("CERTIFICATE_CHAIN")
        privateKey = providers.environmentVariable("PRIVATE_KEY")
        password = providers.environmentVariable("PRIVATE_KEY_PASSWORD")
    }

    // Issue #33: pre-release compatibility gate. The packaged plugin is checked by the JetBrains
    // Plugin Verifier against the two 2026.2.6 distributions used by this repository:
    //   - Community at /home/shuora/.local/ide-ic (build 262.13037.15, no Database Tools): this is
    //     the optional-dependency degradation leg.
    //   - Ultimate at /home/shuora/.cache/msf-agent/ide-iu/IU-2026.2.6 (build 262.13037.15, bundled
    //     plugins/DatabaseTools): this is the SQL-supported leg.
    // Local installations are reused so the gate stays reproducible offline; the default
    // failureLevel (COMPATIBILITY_PROBLEMS + INTERNAL_API_USAGES + OVERRIDE_ONLY_API_USAGES) is left
    // intact. No failure level or ignored-problems filter is configured to suppress warnings; the
    // triage of every reported entry is recorded in docs/research/plugin-verification.md.
    pluginVerification {
        ides {
            local("/home/shuora/.local/ide-ic")
            local("/home/shuora/.cache/msf-agent/ide-iu/IU-2026.2.6")
        }
    }
}
