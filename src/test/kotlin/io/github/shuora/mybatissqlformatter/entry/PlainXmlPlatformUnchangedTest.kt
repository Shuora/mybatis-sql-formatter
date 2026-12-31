package io.github.shuora.mybatissqlformatter.entry

import com.intellij.openapi.actionSystem.IdeActions
import com.intellij.openapi.actionSystem.ex.AnActionListener
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.psi.PsiDocumentManager
import com.intellij.psi.PsiFile
import com.intellij.psi.codeStyle.CodeStyleManager
import com.intellij.testFramework.PlatformTestUtil
import io.github.shuora.mybatissqlformatter.platform.MybatisPlatformTestBase

/**
 * Plain-XML equivalence tests for issue #32 (`docs/adr/0013-scope-guard-mybatisx.md`): after the
 * plugin is installed and its production entry is subscribed to the real [AnActionListener.TOPIC],
 * formatting a non-Mapper XML through the platform ReformatCode action must produce the exact same
 * Document bytes as the platform formatter on its own.
 *
 * Equivalence baseline (ADR-0004 §3, external behavior only): an independent `CodeStyleManager
 * .reformat` run on a throwaway PSI file of the same text stands in for "the IDE without this
 * plugin". The subject file goes through the real ReformatCode action; the production entry only
 * observes it. Because the Mapper content gate rejects every case below, the entry takes no snapshot
 * and schedules no write, so the two results must match character for character.
 */
class PlainXmlPlatformUnchangedTest : MybatisPlatformTestBase() {

    fun testSpringBeans_outputEqualsIndependentPlatformReformat() {
        assertPlainXmlMatchesPlatformReformat(SPRING_BEANS_XML)
    }

    fun testMavenProject_outputEqualsIndependentPlatformReformat() {
        assertPlainXmlMatchesPlatformReformat(MAVEN_PROJECT_XML)
    }

    fun testLogbackConfiguration_outputEqualsIndependentPlatformReformat() {
        assertPlainXmlMatchesPlatformReformat(LOGBACK_XML)
    }

    fun testPseudoMapperWithoutNamespace_outputEqualsIndependentPlatformReformat() {
        assertPlainXmlMatchesPlatformReformat(PSEUDO_MAPPER_XML)
    }

    private fun assertPlainXmlMatchesPlatformReformat(text: String) {
        val reference = myFixture.configureByText("Reference.xml", text) as PsiFile
        WriteCommandAction.runWriteCommandAction(project) {
            CodeStyleManager.getInstance(project).reformat(reference)
        }
        val baseline = reference.text

        myFixture.configureByText("Subject.xml", text)
        val document = myFixture.editor.document
        val entry = ReformatCodeEntryListener(taskRunner = ImmediateFormatTaskRunner())
        ApplicationManager.getApplication().messageBus
            .connect(testRootDisposable)
            .subscribe(AnActionListener.TOPIC, ActionListenerProxy.wrap(entry))

        myFixture.performEditorAction(IdeActions.ACTION_EDITOR_REFORMAT)
        PlatformTestUtil.dispatchAllEventsInIdeEventQueue()
        PsiDocumentManager.getInstance(project).commitDocument(document)

        assertEquals(baseline, document.text)
    }

    private companion object {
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
