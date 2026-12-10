package io.github.shuora.mybatissqlformatter.spike

import com.intellij.openapi.actionSystem.IdeActions
import com.intellij.openapi.actionSystem.ex.AnActionListener
import com.intellij.openapi.application.ApplicationManager
import com.intellij.psi.impl.source.codeStyle.PostFormatProcessor
import io.github.shuora.mybatissqlformatter.platform.MybatisPlatformTestBase

/**
 * Headless spike for issue #4: measure which Reformat Code entry points fire for which file
 * type / selection combination.
 *
 * These tests are evidence, not product regression tests. The probes and their registration
 * live under `src/test` only; the production plugin registers neither probe.
 */
class ReformatEntrySpikeTest : MybatisPlatformTestBase() {

    private lateinit var postProbe: PostFormatProcessorProbe
    private lateinit var actionProbe: ReformatActionListenerProbe

    override fun setUp() {
        super.setUp()
        postProbe = PostFormatProcessorProbe()
        actionProbe = ReformatActionListenerProbe()
        PostFormatProcessor.EP_NAME.point.registerExtension(postProbe, testRootDisposable)
        ApplicationManager.getApplication().messageBus
            .connect(testRootDisposable)
            .subscribe(AnActionListener.TOPIC, actionProbe)
        SpikeObservations.reset()
    }

    override fun tearDown() {
        SpikeObservations.reset()
        super.tearDown()
    }

    private fun reformat() {
        myFixture.performEditorAction(IdeActions.ACTION_EDITOR_REFORMAT)
    }

    fun testMapperXmlWithoutSelection_bothProbesFire() {
        myFixture.configureByText("UserMapper.xml", MAPPER_XML)
        reformat()

        val records = SpikeObservations.snapshot()
        assertEquals(1, SpikeObservations.count(ReformatActionListenerProbe.PROBE))
        assertTrue(
            "post processor fired, records=$records",
            SpikeObservations.count(PostFormatProcessorProbe.PROBE) >= 1,
        )
        val post = records.first { it.probe == PostFormatProcessorProbe.PROBE }
        assertEquals("UserMapper.xml", post.fileName)
        assertEquals("mapper", post.rootTag)
    }

    fun testPlainXmlWithoutSelection_actionListenerFires() {
        myFixture.configureByText("plain.xml", PLAIN_XML)
        reformat()

        assertEquals(1, SpikeObservations.count(ReformatActionListenerProbe.PROBE))
        println(
            "SPIKE-SUMMARY plainXmlWithoutSelection " +
                "postProcessorCount=${SpikeObservations.count(PostFormatProcessorProbe.PROBE)} " +
                "actionListenerCount=${SpikeObservations.count(ReformatActionListenerProbe.PROBE)}",
        )
    }

    fun testNonXmlJavaFile_actionListenerStillFires() {
        myFixture.configureByText("Sample.java", JAVA_TEXT)
        reformat()

        assertEquals(1, SpikeObservations.count(ReformatActionListenerProbe.PROBE))
        val action = SpikeObservations.snapshot().first { it.probe == ReformatActionListenerProbe.PROBE }
        assertEquals("ReformatCode", action.actionId)
        println(
            "SPIKE-SUMMARY javaFile postProcessorCount=${SpikeObservations.count(PostFormatProcessorProbe.PROBE)} " +
                "fileType=${action.fileType}",
        )
    }

    fun testMapperXmlWithSelection_actionListenerRecordsSelection() {
        myFixture.configureByText("UserMapper.xml", MAPPER_XML)
        val needle = "FROM users"
        val start = myFixture.file.text.indexOf(needle)
        assertTrue("needle not found: $needle", start >= 0)
        myFixture.editor.selectionModel.setSelection(start, start + needle.length)

        reformat()

        val action = SpikeObservations.snapshot().first { it.probe == ReformatActionListenerProbe.PROBE }
        assertEquals(true, action.hasSelection)
        assertEquals(needle.length, action.selectionLength)
    }

    fun testPlainXmlWithSelection_actionListenerRecordsSelection() {
        myFixture.configureByText("plain.xml", PLAIN_XML)
        val needle = "layout"
        val start = myFixture.file.text.indexOf(needle)
        assertTrue("needle not found: $needle", start >= 0)
        myFixture.editor.selectionModel.setSelection(start, start + needle.length)

        reformat()

        val action = SpikeObservations.snapshot().first { it.probe == ReformatActionListenerProbe.PROBE }
        assertEquals(true, action.hasSelection)
        assertEquals(needle.length, action.selectionLength)
    }

    fun testReformatTwice_listenerFiresOncePerAction_postCountStablePerRun() {
        myFixture.configureByText("UserMapper.xml", MAPPER_XML)

        reformat()
        val postAfterFirst = SpikeObservations.count(PostFormatProcessorProbe.PROBE)
        assertEquals(1, SpikeObservations.count(ReformatActionListenerProbe.PROBE))
        assertTrue("post processor fired on first run", postAfterFirst >= 1)

        reformat()
        assertEquals(2, SpikeObservations.count(ReformatActionListenerProbe.PROBE))
        val postAfterSecond = SpikeObservations.count(PostFormatProcessorProbe.PROBE)
        assertEquals(postAfterFirst * 2, postAfterSecond)
        println(
            "SPIKE-SUMMARY twice postPerRun=$postAfterFirst postTotal=$postAfterSecond " +
                "listenerTotal=${SpikeObservations.count(ReformatActionListenerProbe.PROBE)}",
        )
    }

    companion object {
        private val MAPPER_XML = """
            <?xml version="1.0" encoding="UTF-8"?>
            <mapper namespace="com.example.UserMapper">
                <select id="selectById" resultType="com.example.User">
                    SELECT id, name
                    FROM users
                    WHERE id = #{id}
                </select>
            </mapper>
        """.trimIndent()

        private val PLAIN_XML = """
            <?xml version="1.0" encoding="UTF-8"?>
            <configuration><appender name="stdout"><layout/></appender></configuration>
        """.trimIndent()

        private val JAVA_TEXT = """
            class Sample {
                int x = 1;
                String name = "a";
            }
        """.trimIndent()
    }
}
