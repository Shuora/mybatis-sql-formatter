package io.github.shuora.mybatissqlformatter.xml

import io.github.shuora.mybatissqlformatter.MapperXmlFormatter
import io.github.shuora.mybatissqlformatter.style.SqlCodeStyle
import io.github.shuora.mybatissqlformatter.style.XmlCodeStyle
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure JUnit core tests for the issue #13 XML Layer composition. The platform XML formatter is
 * replaced by a scripted [XmlFragmentHost]; these cover the IDE-free seam: prolog / root tag
 * preservation, token-anchored backfill adoption, fail-safe degradation, protected-span survival
 * and idempotence. Real formatter fidelity lives in [XmlLayerFormatterPlatformTest].
 */
class XmlLayerFormatterTest {

    private class ScriptedHost(
        var output: String? = null,
        private val boom: Boolean = false,
    ) : XmlFragmentHost {
        var calls: Int = 0
            private set
        var lastFragment: String? = null
            private set

        override fun formatFragment(fragment: String): String? {
            calls++
            lastFragment = fragment
            if (boom) throw IllegalStateException("host boom")
            return output
        }
    }

    private fun format(text: String, host: XmlFragmentHost? = null): String =
        MapperXmlFormatter(xmlHost = host).format(text, XmlCodeStyle(), SqlCodeStyle())

    @Test
    fun mapperBodyIsBackfilledFromHost_prologAndOpenCloseTagsPreserved() {
        val host = ScriptedHost(REFERENCE_BODY)

        val output = format(INPUT_MAPPER, host)

        assertTrue("host was consulted once", host.calls == 1)
        val head = INPUT_MAPPER.substringBefore("<resultMap")
        assertTrue("prolog and root open tag preserved byte-for-byte", output.startsWith(head))
        assertTrue("root close tag preserved verbatim", output.endsWith(CLOSE_TAG))
        assertTrue("indentation adopted from the formatted fragment", output.contains("    <resultMap"))
        assertTrue("nested element indentation adopted", output.contains("        <id property=\"id\""))
    }

    @Test
    fun placeholdersEntitiesAndCdataSurviveReassembly() {
        val host = ScriptedHost(REFERENCE_BODY)

        val output = format(INPUT_MAPPER, host)

        assertTrue("placeholder kept verbatim", output.contains("#{name}"))
        assertTrue("entity reference kept literal (not decoded, not double-escaped)", output.contains("&lt;x&gt;"))
        assertFalse("entity was not double-escaped", output.contains("&amp;lt;"))
        assertTrue("CDATA section kept verbatim", output.contains("<![CDATA[ a < b ]]>"))
        assertTrue("OGNL / resultMap attribute value kept verbatim", output.contains("\"userResultMap\""))
    }

    @Test
    fun idempotentOnAlreadyFormattedOutput() {
        val host = ScriptedHost(REFERENCE_BODY)
        val first = format(INPUT_MAPPER, host)
        val second = format(first, host)

        assertEquals("second XML Layer pass must not move content", first, second)
    }

    @Test
    fun hostNullResultKeepsOriginalWholeDocument() {
        val host = ScriptedHost(output = null)

        assertEquals(INPUT_MAPPER, format(INPUT_MAPPER, host))
    }

    @Test
    fun hostExceptionDegradesToOriginalWithoutEscaping() {
        val host = ScriptedHost(boom = true)

        assertEquals(INPUT_MAPPER, format(INPUT_MAPPER, host))
    }

    @Test
    fun missingHostKeepsPassthroughBehavior() {
        assertEquals(INPUT_MAPPER, format(INPUT_MAPPER, null))
    }

    @Test
    fun anchorMismatchKeepsOriginalWholeDocument() {
        // The formatted fragment renames a protected attribute value: backfill must refuse and
        // keep the original document as a whole, with no partial write.
        val host = ScriptedHost(REFERENCE_BODY.replace("userResultMap", "orderResultMap"))

        assertEquals(INPUT_MAPPER, format(INPUT_MAPPER, host))
    }

    @Test
    fun malformedMapperExposedNoAnchorableRegionKeepsOriginal() {
        val malformed = """
            <mapper namespace="com.example.Mapper">
                <select id="selectById"
        """.trimIndent()

        assertEquals(malformed, format(malformed, ScriptedHost(REFERENCE_BODY)))
    }

    @Test
    fun nonMapperDocumentIgnoresHostAndStaysUntouched() {
        val host = ScriptedHost(REFERENCE_BODY)
        val springBeans = """
            <?xml version="1.0" encoding="UTF-8"?>
            <beans xmlns="http://www.springframework.org/schema/beans">
                <bean id="userMapper" class="com.example.mapper.UserMapper"/>
            </beans>
        """.trimIndent()

        assertEquals(springBeans, format(springBeans, host))
        assertEquals("host must not be consulted for a non-Mapper document", 0, host.calls)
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
