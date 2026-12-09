package io.github.shuora.mybatissqlformatter.xml

import io.github.shuora.mybatissqlformatter.MapperXmlFormatter
import io.github.shuora.mybatissqlformatter.failure.FailureCategory
import io.github.shuora.mybatissqlformatter.failure.FailureSink
import io.github.shuora.mybatissqlformatter.style.SqlCodeStyle
import io.github.shuora.mybatissqlformatter.style.XmlCodeStyle
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure JUnit tests binding the XML Layer degradation paths to the failure seam (issue #29,
 * ADR-0014). As in the SQL Layer, a sink record accompanies a degradation that already kept the
 * original document: no partial write, and the formatter's return is unchanged by the report.
 */
class XmlLayerFailureSinkTest {

    private class RecordingSink {
        val events = mutableListOf<Event>()

        fun sink(): FailureSink = FailureSink { category, detail ->
            synchronized(events) { events += Event(category, detail) }
        }

        fun single(): Event = events.single()

        data class Event(val category: FailureCategory, val detail: String?)
    }

    private class ScriptedHost(
        var output: String? = null,
        private val boom: Boolean = false,
    ) : XmlFragmentHost {
        var calls = 0
            private set

        override fun formatFragment(fragment: String): String? {
            calls++
            if (boom) throw IllegalStateException("host boom")
            return output
        }
    }

    private fun format(text: String, host: XmlFragmentHost?, sink: RecordingSink): String =
        MapperXmlFormatter(xmlHost = host, failureSink = sink.sink())
            .format(text, XmlCodeStyle(), SqlCodeStyle())

    @Test
    fun `host exception degrades to original and records XML_FRAGMENT_FAILED`() {
        val sink = RecordingSink()
        val host = ScriptedHost(boom = true)

        val output = format(INPUT_MAPPER, host, sink)

        assertEquals(INPUT_MAPPER, output)
        val event = sink.single()
        assertEquals(FailureCategory.XML_FRAGMENT_FAILED, event.category)
        assertTrue(event.detail!!.startsWith("java.lang.IllegalStateException: host boom"))
    }

    @Test
    fun `host supplied but returning no fragment records XML_FRAGMENT_FAILED and keeps original`() {
        val sink = RecordingSink()
        val host = ScriptedHost(output = null)

        val output = format(INPUT_MAPPER, host, sink)

        assertEquals(INPUT_MAPPER, output)
        assertEquals(FailureCategory.XML_FRAGMENT_FAILED, sink.single().category)
    }

    @Test
    fun `disabled seam (no host) is not a failure and records nothing`() {
        val sink = RecordingSink()

        val output = format(INPUT_MAPPER, null, sink)

        assertEquals(INPUT_MAPPER, output)
        assertTrue("a skipped XML Layer is a passthrough, not a reported failure", sink.events.isEmpty())
    }

    @Test
    fun `malformed mapper with no anchorable region records MALFORMED_DOCUMENT and keeps original`() {
        val sink = RecordingSink()
        val malformed = """
            <mapper namespace="com.example.Mapper">
                <select id="selectById"
        """.trimIndent()

        val output = format(malformed, ScriptedHost(REFERENCE_BODY), sink)

        assertEquals(malformed, output)
        assertEquals(FailureCategory.MALFORMED_DOCUMENT, sink.single().category)
    }

    @Test
    fun `anchor mismatch keeps original and records BACKFILL_MISMATCH`() {
        val sink = RecordingSink()
        // Renaming a protected attribute value makes backfill refuse the formatted fragment.
        val host = ScriptedHost(REFERENCE_BODY.replace("userResultMap", "orderResultMap"))

        val output = format(INPUT_MAPPER, host, sink)

        assertEquals(INPUT_MAPPER, output)
        val event = sink.single()
        assertEquals(FailureCategory.BACKFILL_MISMATCH, event.category)
        assertTrue("backfill reason message travels on the detail", event.detail?.contains("protected span mismatch") == true || event.detail?.startsWith("token text mismatch") == true)
    }

    @Test
    fun `successful fragment formatting records no failure`() {
        val sink = RecordingSink()
        val host = ScriptedHost(REFERENCE_BODY)

        val output = format(INPUT_MAPPER, host, sink)

        assertTrue("successful formatting adopted the formatted body", output.contains("<resultMap"))
        assertTrue("a successful layer records no sink event", sink.events.isEmpty())
    }

    private companion object {
        const val PROLOG = """<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE mapper PUBLIC "-//mybatis.org//DTD Mapper 3.0//EN" "http://mybatis.org/dtd/mybatis-3-mapper.dtd">"""
        const val OPEN_TAG = """<mapper namespace="com.example.Mapper">"""
        const val CLOSE_TAG = "</mapper>"

        val INPUT_MAPPER = PROLOG + "\n" + OPEN_TAG + "\n" +
            "<resultMap id=\"userResultMap\" type=\"User\"><id property=\"id\" column=\"user_id\"/><result property=\"username\" column=\"username\"/></resultMap>\n" +
            "<select id=\"findById\" resultMap=\"userResultMap\">SELECT id FROM users WHERE name = #{name} AND note = &lt;x&gt;<![CDATA[ a < b ]]></select>\n" +
            CLOSE_TAG

        val REFERENCE_BODY =
            "\n    <resultMap id=\"userResultMap\" type=\"User\">\n" +
                "        <id property=\"id\" column=\"user_id\"/>\n" +
                "        <result property=\"username\" column=\"username\"/>\n" +
                "    </resultMap>\n" +
                "    <select id=\"findById\" resultMap=\"userResultMap\">\n" +
                "        SELECT id FROM users WHERE name = #{name} AND note = &lt;x&gt;<![CDATA[ a < b ]]>\n" +
                "    </select>\n"
    }
}
