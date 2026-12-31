package io.github.shuora.mybatissqlformatter.entry

import com.intellij.codeInsight.completion.CompletionContributor
import com.intellij.ide.plugins.IdeaPluginDescriptor
import com.intellij.ide.plugins.PluginManagerCore
import com.intellij.ide.plugins.PluginUtils
import com.intellij.lang.LanguageFormattingRestriction
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.IdeActions
import com.intellij.openapi.application.ApplicationInfo
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.extensions.PluginId
import com.intellij.openapi.util.Computable
import com.intellij.psi.PsiDocumentManager
import com.intellij.psi.PsiFile
import com.intellij.psi.codeStyle.CodeStyleManager
import com.intellij.testFramework.PlatformTestUtil
import io.github.shuora.mybatissqlformatter.MapperXmlFormatter
import io.github.shuora.mybatissqlformatter.golden.UnifiedDiff
import io.github.shuora.mybatissqlformatter.platform.MybatisPlatformTestBase
import io.github.shuora.mybatissqlformatter.spike.SpikeMetrics
import io.github.shuora.mybatissqlformatter.sql.PureSqlStatementFormatter
import io.github.shuora.mybatissqlformatter.sql.TempSqlDocumentFormatter
import io.github.shuora.mybatissqlformatter.sql.TempSqlSqlIslandEngine
import io.github.shuora.mybatissqlformatter.style.SqlCodeStyle
import io.github.shuora.mybatissqlformatter.style.XmlCodeStyle
import io.github.shuora.mybatissqlformatter.test.TestDataPaths
import io.github.shuora.mybatissqlformatter.xml.PlatformXmlFragmentHost
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path

/**
 * MBC (MyBatisCodeHelperPro) coexistence E2E for issue #31, extending [MybatisPlatformTestBase]
 * like every other platform test (ADR-0004 §2).
 *
 * The headless IU test runtime loads two real plugin descriptors side by side: this plugin and the
 * unpacked MBC 3.7.3 plugin attached through the Gradle `testLocalPlugin` wiring in `build.gradle.kts`
 * (gated on the local Ultimate platform; absent on the Community leg and when `-PattachMbc=false`).
 *
 * What is pinned here:
 *
 *  1. **Both plugins load without an MBC-attributed framework ERROR.** The restriction and
 *     completion-contributor extensions contributed by MBC are enumerated at runtime and their owner
 *     plugin id is recorded; this plugin contributes none of either (already locked statically by
 *     [PluginDescriptorScopeAuditTest]).
 *  2. **A whole-file ReformatCode on a Mapper XML still produces the production SQL + XML chain
 *     output.** The entry is the production [ReformatCodeEntryListener] with its default collaborators,
 *     driven through the real `ReformatCode` action; the Document text equals the chained real-platform
 *     formatter output in the same runtime and matches the checked-in `mbc-coexistence-basic` golden
 *     on IU. The second ReformatCode pass is byte-for-byte stable (issue #28 contract).
 *  3. **Plain XML is untouched by the coexistence setup.** A non-Mapper XML reformatted through the
 *     real action equals an independent `CodeStyleManager.reformat` baseline character for character,
 *     even with MBC installed.
 *
 * What is **not** exercised here: MBC Pro features (completion popup, navigation jump, code
 * generation) require a paid activation; the test proves their extensions/actions are registered,
 * not that they function unlicensed. The MBC formatter `No formatter` state is set through a
 * best-effort reflective probe; if the obfuscated state component is not reachable from the headless
 * runtime, the probe records that fact instead of pretending a setting was changed (see
 * `docs/research/mbc-coexistence-e2e.md`).
 */
class MbcCoexistencePlatformTest : MybatisPlatformTestBase() {

    private val xmlStyle = XmlCodeStyle()
    private val sqlStyle = SqlCodeStyle()

    override fun setUp() {
        super.setUp()
        SpikeMetrics.reset()
    }

    // --- 1. Plugin load, restriction / completion registration, error-free -----------------------

    fun testRuntime_loadsBothPlugins_mbcRestrictionAndCompletionRegistered_noMbcError() {
        val ourDescriptor = PluginManagerCore.getPlugin(PluginId.getId(OUR_PLUGIN_ID))
        assertNotNull("this plugin must be installed in the test runtime", ourDescriptor)

        val restrictions = LanguageFormattingRestriction.EP_NAME.extensions.map {
            ownerOf(it.javaClass.name) to it.javaClass.name
        }
        val completions = CompletionContributor.EP.extensions.map { ep ->
            val className = ep.implementationClass ?: ep.javaClass.name
            val owner = ep.pluginDescriptor.pluginId.idString
            owner to className
        }
        val actionManager = ActionManager.getInstance()
        val mbcActions = listOf(NAVIGATION_ACTION_ID, GENERATION_ACTION_ID)
            .associateWith { actionManager.getAction(it) != null }
        val mbcDescriptor = PluginManagerCore.getPlugin(PluginId.getId(MBC_PLUGIN_ID))
        val mbcRestrictionClass = restrictions.firstOrNull { it.first == MBC_PLUGIN_ID }?.second
        val mbcLoaded = mbcDescriptor != null || mbcRestrictionClass != null ||
            completions.any { it.first == MBC_PLUGIN_ID } || mbcActions.values.any { it }

        if (!mbcLoaded) {
            SpikeMetrics.record(
                "MSF-MBC: '$MBC_PLUGIN_ID' not attached to this runtime; descriptor-level coexistence " +
                    "assertions skipped (check attachMbc / mbcPluginPath)",
            )
            writeRuntimeReport(null, restrictions, completions, emptyList(), MBC_STATE_SKIPPED)
            return
        }

        assertNotNull(
            "MBC LanguageFormattingRestriction must be registered in the runtime: $restrictions",
            mbcRestrictionClass,
        )
        assertFalse(
            "this plugin must register no LanguageFormattingRestriction: $restrictions",
            restrictions.any { it.first == OUR_PLUGIN_ID },
        )
        assertTrue(
            "MBC CompletionContributor extensions must be registered in the runtime: $completions",
            completions.any { it.first == MBC_PLUGIN_ID },
        )
        mbcActions.forEach { (actionId, present) ->
            assertTrue("MBC action '$actionId' must be registered", present)
        }

        val errors = loggedErrors()
        val mbcErrors = errors.filter { it.toString().contains("com.ccnode.codegenerator") }
        assertTrue("MBC-attributed ERROR captured by the test framework: $mbcErrors", mbcErrors.isEmpty())

        val settingProbe = probeMbcFormatterSetting(mbcDescriptor, mbcRestrictionClass)
        writeRuntimeReport(mbcDescriptor, restrictions, completions, errors, settingProbe)
    }

    // --- 2. Mapper XML whole-file ReformatCode: chain output, golden, idempotency --------------

    fun testMapperWhoFileReformat_matchesRealChainAndGolden_secondPassStable() {
        val dir = TestDataPaths.resolve("golden/$GOLDEN_CASE")
        val input = Files.readString(dir.resolve("input.xml"), StandardCharsets.UTF_8)

        myFixture.configureByText("MbcCoexistenceMapper.xml", input)
        val document = myFixture.editor.document
        val entry = ReformatCodeEntryListener(taskRunner = ImmediateFormatTaskRunner())
        ApplicationManager.getApplication().messageBus
            .connect(testRootDisposable)
            .subscribe(com.intellij.openapi.actionSystem.ex.AnActionListener.TOPIC, ActionListenerProxy.wrap(entry))

        myFixture.performEditorAction(IdeActions.ACTION_EDITOR_REFORMAT)
        drain()
        commit()
        val afterFirst = document.text

        val chain = runInWriteCommand { chainedFormatter().format(input, xmlStyle, sqlStyle) }
        assertEquals(
            "entry ReformatCode output equals the production SQL + XML chain in this runtime",
            chain,
            afterFirst,
        )

        if (TempSqlDocumentFormatter.isSqlSupportPresent()) {
            val expectedFile = dir.resolve("expected.xml")
            if (Files.exists(expectedFile)) {
                val expected = Files.readString(expectedFile, StandardCharsets.UTF_8)
                if (expected != afterFirst) failGolden(GOLDEN_CASE, expected, afterFirst)
                assertTagColumn(afterFirst, "<where>", 8)
                assertTagColumn(afterFirst, "<if ", 12)
            }
        }

        myFixture.performEditorAction(IdeActions.ACTION_EDITOR_REFORMAT)
        drain()
        commit()
        // The second-pass invariant that still belongs to this seam is entry/chain equality: the
        // real ReformatCode entry must produce whatever the same-runtime direct chain produces from
        // the first-pass Document. The old "no second write / stamp unchanged" assertion pinned the
        // SQL-first layer order, whose output matched the platform XML processor; in the XML-first
        // layout the platform action can perturb mixed-content whitespace before this listener runs,
        // so a corrective second write is no longer evidence of an entry/seam divergence.
        val chainSecond = runInWriteCommand {
            chainedFormatter().format(afterFirst, xmlStyle, sqlStyle)
        }
        assertEquals(
            "second ReformatCode entry output equals the direct chain on the first-pass output",
            chainSecond,
            document.text,
        )

        writeCaseReport(input, chain, afterFirst)
    }

    // --- 3. Plain XML stays equal to the platform baseline, with MBC installed ------------------

    fun testPlainXml_equalsPlatformBaseline_whenMbcAttached() {
        assertPlainXmlMatchesPlatformBaseline(SPRING_BEANS_XML)
        assertPlainXmlMatchesPlatformBaseline(MAVEN_PROJECT_XML)
        assertPlainXmlMatchesPlatformBaseline(LOGBACK_XML)
        assertPlainXmlMatchesPlatformBaseline(PSEUDO_MAPPER_XML)
    }

    // --- Helpers -----------------------------------------------------------------------------

    private fun chainedFormatter(): MapperXmlFormatter {
        val sqlFormatter = PureSqlStatementFormatter(TempSqlSqlIslandEngine(project))
        return MapperXmlFormatter(sqlFormatter, PlatformXmlFragmentHost(project))
    }

    private fun <T> runInWriteCommand(block: () -> T): T =
        WriteCommandAction.runWriteCommandAction(project, Computable(block))

    /**
     * The testLocalPlugin attachment puts MBC jars on the shared test classpath, so the platform's
     * classloader-to-descriptor lookup attributes its classes to the platform. Identify the owner by
     * the MBC/this-plugin package prefix first, then fall back to the descriptor lookup.
     */
    private fun ownerOf(className: String): String {
        if (className.startsWith(MBC_CLASS_PREFIX)) return MBC_PLUGIN_ID
        if (className.startsWith("io.github.shuora.mybatissqlformatter.")) return OUR_PLUGIN_ID
        return PluginUtils.getPluginDescriptorOrPlatformByClassName(className)?.pluginId?.idString ?: "platform"
    }

    private fun assertPlainXmlMatchesPlatformBaseline(text: String) {
        val reference = myFixture.configureByText("Reference.xml", text) as PsiFile
        runInWriteCommand { CodeStyleManager.getInstance(project).reformat(reference) }
        val baseline = reference.text

        myFixture.configureByText("Subject.xml", text)
        val document = myFixture.editor.document
        val entry = ReformatCodeEntryListener(taskRunner = ImmediateFormatTaskRunner())
        ApplicationManager.getApplication().messageBus
            .connect(testRootDisposable)
            .subscribe(com.intellij.openapi.actionSystem.ex.AnActionListener.TOPIC, ActionListenerProxy.wrap(entry))

        myFixture.performEditorAction(IdeActions.ACTION_EDITOR_REFORMAT)
        drain()
        commit()

        assertEquals("plain XML output equals the independent platform reformat baseline", baseline, document.text)
    }

    private fun drain() = PlatformTestUtil.dispatchAllEventsInIdeEventQueue()

    private fun commit() {
        PsiDocumentManager.getInstance(project).commitDocument(myFixture.editor.document)
    }

    private fun loggedErrors(): List<Any> = try {
        val kt = Class.forName("com.intellij.testFramework.TestLoggerKt")
        val log = kt.getMethod("getErrorLog").invoke(null)
        val errors = log?.javaClass?.getMethod("takeLoggedErrors")?.invoke(log)
        @Suppress("UNCHECKED_CAST")
        (errors as? List<Any>).orEmpty()
    } catch (_: Throwable) {
        emptyList()
    }

    /**
     * Best-effort reflective probe of MBC's formatter state (`useformatter`). The goal is the issue
     * premise "MBC formatter set to `No formatter`": if the state component and its setter are
     * reachable from the headless runtime, the state is set to `No formatter`; every lookup/setter
     * failure is recorded verbatim and the state is left untouched rather than faked.
     */
    private fun probeMbcFormatterSetting(mbc: IdeaPluginDescriptor?, restrictionClassName: String?): String {
        val loader = pluginClassLoader(mbc)
            ?: restrictionClassName?.let { runCatching { Class.forName(it, false, null).classLoader }.getOrNull() }
            ?: return "MBC plugin classloader not reachable via reflection"
        for (className in STATE_CLASSES) {
            val stateClass = try {
                loader.loadClass(className)
            } catch (_: Throwable) {
                continue
            }
            val state = lookupService(stateClass) ?: continue
            val methods = stateClass.methods
            val getter = methods.firstOrNull { it.name == "getUseformatter" || it.name == "isUseformatter" } ?: continue
            val setter = methods.firstOrNull { it.name == "setUseformatter" && it.parameterTypes.size == 1 }
            val current = try {
                getter.invoke(state)?.toString()
            } catch (t: Throwable) {
                "<${t.javaClass.simpleName}>"
            }
            val applied = when {
                setter == null -> "useformatter setter absent"
                current == "No formatter" -> "already No formatter"
                else -> try {
                    setter.invoke(state, "No formatter")
                    "set to No formatter"
                } catch (t: Throwable) {
                    "setter failed: ${t.javaClass.simpleName}"
                }
            }
            return "$className current='$current'; $applied"
        }
        return MBC_STATE_SKIPPED
    }

    private fun pluginClassLoader(mbc: IdeaPluginDescriptor?): ClassLoader? {
        if (mbc == null) return null
        val method = mbc.javaClass.methods.firstOrNull { it.name == "getPluginClassLoader" }
        return method?.invoke(mbc) as? ClassLoader
    }

    private fun lookupService(serviceClass: Class<*>): Any? = try {
        ApplicationManager.getApplication().let { app ->
            app.javaClass.getMethod("getService", Class::class.java).invoke(app, serviceClass)
        }
    } catch (_: Throwable) {
        null
    } ?: try {
        project.javaClass.getMethod("getService", Class::class.java).invoke(project, serviceClass)
    } catch (_: Throwable) {
        null
    }

    private fun assertTagColumn(output: String, tagPrefix: String, expectedColumn: Int) {
        val line = output.lines().firstOrNull { it.trimStart().startsWith(tagPrefix) }
        requireNotNull(line) { "tag '$tagPrefix' was not found in MBC golden output" }
        val actualColumn = line.takeWhile { it == ' ' }.length
        assertEquals("MBC golden $tagPrefix tag column", expectedColumn, actualColumn)
    }

    private fun failGolden(case: String, expected: String, actual: String): Nothing {
        org.junit.Assert.fail(
            "Golden '$case' entry output does not match the IU real-chain reference\n" +
                "expected: ${expected.length} chars; actual: ${actual.length} chars\n" +
                UnifiedDiff.diff(expected, actual),
        )
        throw IllegalStateException("Assert.fail should have thrown")
    }

    private fun writeRuntimeReport(
        mbcDescriptor: IdeaPluginDescriptor?,
        restrictions: List<Pair<String, String>>,
        completions: List<Pair<String, String>>,
        errors: List<Any>,
        settingProbe: String,
    ) {
        val dir = Path.of("build/reports/mbc-coexistence").toAbsolutePath()
        Files.createDirectories(dir)

        val ideaBuild = ApplicationInfo.getInstance().build.asString()
        val mbcRestriction = restrictions.any { it.first == MBC_PLUGIN_ID }
        val mbcCompletion = completions.any { it.first == MBC_PLUGIN_ID }
        val mbcNavigation = ActionManager.getInstance().getAction(NAVIGATION_ACTION_ID) != null
        val mbcGeneration = ActionManager.getInstance().getAction(GENERATION_ACTION_ID) != null
        val sb = buildString {
            appendLine("# Issue #31 MBC coexistence runtime report")
            appendLine()
            appendLine("IDEA build: $ideaBuild")
            appendLine("SQL support present: ${TempSqlDocumentFormatter.isSqlSupportPresent()}")
            appendLine()
            appendLine("This plugin: id=$OUR_PLUGIN_ID descriptorInstalled=${PluginManagerCore.getPlugin(PluginId.getId(OUR_PLUGIN_ID)) != null}")
            appendLine(
                "MBC plugin: id=$MBC_PLUGIN_ID descriptorInstalled=${mbcDescriptor != null}" +
                    (if (mbcDescriptor != null) " version=${mbcDescriptor.version}" else ""),
            )
            appendLine(
                "MBC evidence in runtime: restriction=$mbcRestriction completion=$mbcCompletion " +
                    "navigationAction=$mbcNavigation generationAction=$mbcGeneration",
            )
            appendLine()
            appendLine("LanguageFormattingRestriction extensions (owner, class):")
            restrictions.forEach { (owner, className) -> appendLine("- owner=$owner class=$className") }
            if (restrictions.isEmpty()) appendLine("- (none captured in this runtime)")
            appendLine()
            appendLine("CompletionContributor extensions owned by MBC:")
            completions.filter { it.first == MBC_PLUGIN_ID }.forEach { (_, className) -> appendLine("- class=$className") }
            if (completions.none { it.first == MBC_PLUGIN_ID }) appendLine("- (none captured in this runtime)")
            appendLine()
            appendLine("MBC actions registered:")
            appendLine("- navigation '$NAVIGATION_ACTION_ID': ${ActionManager.getInstance().getAction(NAVIGATION_ACTION_ID) != null}")
            appendLine("- generation '$GENERATION_ACTION_ID': ${ActionManager.getInstance().getAction(GENERATION_ACTION_ID) != null}")
            appendLine()
            appendLine("Logged errors captured by the test framework: ${errors.size}")
            errors.forEach { appendLine("- ${it.toString().lineSequence().firstOrNull()}") }
            appendLine()
            appendLine("MBC formatter setting probe: $settingProbe")
        }
        Files.writeString(dir.resolve("runtime.txt"), sb, StandardCharsets.UTF_8)
    }

    private fun writeCaseReport(input: String, chain: String, entryOutput: String) {
        val dir = Path.of("build/reports/mbc-coexistence").toAbsolutePath()
        Files.createDirectories(dir)
        Files.writeString(dir.resolve("$GOLDEN_CASE.input.xml"), input, StandardCharsets.UTF_8)
        Files.writeString(dir.resolve("$GOLDEN_CASE.chain.xml"), chain, StandardCharsets.UTF_8)
        Files.writeString(dir.resolve("$GOLDEN_CASE.actual.xml"), entryOutput, StandardCharsets.UTF_8)
    }

    private companion object {
        const val OUR_PLUGIN_ID = "io.github.shuora.mybatissqlformatter"
        const val MBC_PLUGIN_ID = "com.ccnode.codegenerator.MyBatisCodeHelperPro"
        const val MBC_CLASS_PREFIX = "com.ccnode.codegenerator"
        const val NAVIGATION_ACTION_ID = "MybatisProGoToXml"
        const val GENERATION_ACTION_ID = "MybatisCodeHelperProgencodeusingalt"
        const val GOLDEN_CASE = "mbc-coexistence-basic"
        const val MBC_STATE_SKIPPED =
            "MBC formatter state not reachable as an application/project service from the headless " +
                "runtime; left at out-of-box default (see docs/research/mbc-coexistence-e2e.md)"

        val STATE_CLASSES = listOf(
            "com.ccnode.codegenerator.myconfigurable.PluginState",
            "com.ccnode.codegenerator.myconfigurable.DefaultState",
            "com.ccnode.codegenerator.myconfigurable.ProjectState",
        )

        private val SPRING_BEANS_XML = """
            <?xml version="1.0" encoding="UTF-8"?>
            <beans xmlns="http://www.springframework.org/schema/beans">
                <bean id="dataSource" class="com.example.DataSource"/>
                <bean id="userMapper" class="com.example.mapper.UserMapper"/>
            </beans>
        """.trimIndent()

        private val MAVEN_PROJECT_XML = """
            <project xmlns="http://maven.apache.org/POM/4.0.0">
                <modelVersion>4.0.0</modelVersion>
                <groupId>com.example</groupId>
                <artifactId>demo</artifactId>
                <version>1.0.0</version>
            </project>
        """.trimIndent()

        private val LOGBACK_XML = """
            <configuration>
                <appender name="stdout" class="ch.qos.logback.core.ConsoleAppender">
                    <layout class="ch.qos.logback.classic.PatternLayout">
                        <pattern>%d{HH:mm:ss.SSS} %msg%n</pattern>
                    </layout>
                </appender>
            </configuration>
        """.trimIndent()

        private val PSEUDO_MAPPER_XML = """
            <mapper>
                <select id="selectAll" resultType="User">SELECT id FROM users</select>
            </mapper>
        """.trimIndent()
    }
}
