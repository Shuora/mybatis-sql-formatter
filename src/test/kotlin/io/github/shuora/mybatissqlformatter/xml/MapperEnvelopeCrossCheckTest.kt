package io.github.shuora.mybatissqlformatter.xml

import io.github.shuora.mybatissqlformatter.MapperXmlDetector
import io.github.shuora.mybatissqlformatter.selection.ElementKey
import io.github.shuora.mybatissqlformatter.selection.MapperTopLevelElements
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Cross-check ("对拍") tests for the shared mapper envelope parse point (issue #35, ADR-0021).
 *
 * The same boundary input is fed to the three former split sites — [MapperXmlDetector] detection,
 * [MapperDocument] anchor slices and [MapperTopLevelElements] top-level element list — and to the
 * shared [MapperEnvelope]. The envelope ranges and attributes must agree with every call site's
 * derived conclusion; slices must reassemble the source text byte-for-byte.
 *
 * Boundary coverage: DOCTYPE on/off, MyBatis namespace on/off, self-closing root, PI / comment /
 * DOCTYPE before the root, trailing content after the close tag, attributes with quotes, entities
 * and newlines, non-mapper root, missing close tag, malformed open tag, blank and non-XML text.
 *
 * Pure JUnit: no Project, PSI, VFS or XML parser appears here (ADR-0004).
 */
class MapperEnvelopeCrossCheckTest {

    private data class Case(
        val name: String,
        val text: String,
        val detected: Boolean,
        val anchored: Boolean,
        val keys: List<ElementKey>,
        val envelopePresent: Boolean,
        val envelopeRootName: String? = null,
        val envelopeSelfClosing: Boolean = false,
        val envelopeClosePresent: Boolean = false,
        val namespace: String? = null,
    )

    @Test
    fun `envelope and three call sites agree on the boundary corpus`() {
        cases.forEach { case ->
            val detected = MapperXmlDetector.isMapperXml(case.text)
            val doc = MapperDocument.parse(case.text)
            val elements = MapperTopLevelElements.parse(case.text)
            val envelope = MapperEnvelope.parse(case.text)

            assertEquals("${case.name}: detection", case.detected, detected)
            assertEquals("${case.name}: document anchored", case.anchored, doc != null)
            assertEquals("${case.name}: elements anchored", case.anchored, elements != null)
            assertEquals("${case.name}: envelope present", case.envelopePresent, envelope is MapperEnvelope.Present)

            if (envelope is MapperEnvelope.Present) {
                assertEquals("${case.name}: root name", case.envelopeRootName, envelope.rootName)
                assertEquals("${case.name}: self closing", case.envelopeSelfClosing, envelope.selfClosing)
                assertEquals(
                    "${case.name}: close tag present",
                    case.envelopeClosePresent,
                    envelope.closeStart != null && envelope.closeEnd != null,
                )
                assertEquals("${case.name}: namespace attribute", case.namespace, envelope.attribute("namespace"))

                // Envelope slices reassemble the source byte-for-byte, with or without a close tag.
                val reassembled = envelope.prolog(case.text) +
                    envelope.openTag(case.text) +
                    envelope.body(case.text) +
                    (envelope.closeTag(case.text) ?: "") +
                    envelope.trailing(case.text)
                assertEquals("${case.name}: envelope slices reassemble source", case.text, reassembled)

                if (doc != null) {
                    assertEquals("${case.name}: prolog", doc.prolog, envelope.prolog(case.text))
                    assertEquals("${case.name}: open tag", doc.openTag, envelope.openTag(case.text))
                    assertEquals("${case.name}: body", doc.body, envelope.body(case.text))
                    assertEquals("${case.name}: close tag", doc.closeTag, envelope.closeTag(case.text))
                    assertEquals("${case.name}: trailing", doc.trailing, envelope.trailing(case.text))
                    assertEquals(
                        "${case.name}: body start matches anchor",
                        doc.prolog.length + doc.openTag.length,
                        envelope.bodyStart,
                    )
                    assertEquals(
                        "${case.name}: body end matches anchor",
                        envelope.bodyStart + doc.body.length,
                        envelope.bodyEnd,
                    )

                    val actualKeys = elements!!.map { it.key }
                    assertEquals("${case.name}: element keys", case.keys, actualKeys)
                    val bodyEnd = envelope.bodyEnd
                    elements.forEach { el ->
                        assertTrue("${case.name}: openStart inside body", el.openStart >= envelope.bodyStart && el.openStart < bodyEnd)
                        assertTrue("${case.name}: end inside body", el.end > el.openStart && el.end <= bodyEnd)
                    }
                } else {
                    assertEquals("${case.name}: elements absent with absent document", null, elements)
                }

                // The detection gate only accepts a lowercase mapper root; the envelope keeps the
                // verbatim name so other call sites can apply their own case policy.
                if (detected) assertEquals("${case.name}: detected root is mapper", "mapper", envelope.rootName)
            } else {
                assertEquals("${case.name}: elements absent with absent envelope", null, elements)
            }
        }
    }

    private companion object {
        val CASES = listOf(
            Case(
                "namespace-and-doctype-with-xml-decl",
                """
                |<?xml version="1.0" encoding="UTF-8"?>
                |<!DOCTYPE mapper PUBLIC "-//mybatis.org//DTD Mapper 3.0//EN" "http://mybatis.org/dtd/mybatis-3-mapper.dtd">
                |<mapper namespace="com.example.UserMapper">
                |    <select id="selectById" resultType="User">
                |        SELECT id FROM users WHERE id = #{id}
                |    </select>
                |</mapper>
                """.trimMargin(),
                detected = true,
                anchored = true,
                keys = listOf(ElementKey("select", "selectById", 0)),
                envelopePresent = true,
                envelopeRootName = "mapper",
                envelopeClosePresent = true,
                namespace = "com.example.UserMapper",
            ),
            Case(
                "doctype-only-no-namespace",
                """
                |<?xml version="1.0"?>
                |<!DOCTYPE mapper PUBLIC "-//mybatis.org//DTD Mapper 3.0//EN" "http://mybatis.org/dtd/mybatis-3-mapper.dtd">
                |<mapper>
                |    <cache/>
                |</mapper>
                """.trimMargin(),
                detected = true,
                anchored = true,
                keys = listOf(ElementKey("cache", null, 1)),
                envelopePresent = true,
                envelopeRootName = "mapper",
                envelopeClosePresent = true,
            ),
            Case(
                "mapper-root-without-evidence",
                """
                |<mapper>
                |    <select id="a">SELECT 1</select>
                |</mapper>
                """.trimMargin(),
                detected = false,
                anchored = true,
                keys = listOf(ElementKey("select", "a", 0)),
                envelopePresent = true,
                envelopeRootName = "mapper",
                envelopeClosePresent = true,
            ),
            Case(
                "pi-comment-doctype-comment-before-root",
                """
                |<?xml version="1.0" encoding="UTF-8"?>
                |<!-- leading note -->
                |<!DOCTYPE mapper PUBLIC "-//mybatis.org//DTD Mapper 3.0//EN" "http://mybatis.org/dtd/mybatis-3-mapper.dtd">
                |<!-- another note -->
                |<mapper namespace="com.example.LeadMapper">
                |    <resultMap id="rm" type="User"/>
                |</mapper>
                """.trimMargin(),
                detected = true,
                anchored = true,
                keys = listOf(ElementKey("resultmap", "rm", 0)),
                envelopePresent = true,
                envelopeRootName = "mapper",
                envelopeClosePresent = true,
                namespace = "com.example.LeadMapper",
            ),
            Case(
                "comment-before-root-no-prolog",
                """
                |<!-- file note -->
                |<mapper namespace="com.example.CommentMapper">
                |</mapper>
                """.trimMargin(),
                detected = true,
                anchored = true,
                keys = emptyList(),
                envelopePresent = true,
                envelopeRootName = "mapper",
                envelopeClosePresent = true,
                namespace = "com.example.CommentMapper",
            ),
            Case(
                "self-closing-root-with-namespace",
                "<mapper namespace=\"com.example.SelfClose\"/>",
                detected = true,
                anchored = false,
                keys = emptyList(),
                envelopePresent = true,
                envelopeRootName = "mapper",
                envelopeSelfClosing = true,
                namespace = "com.example.SelfClose",
            ),
            Case(
                "self-closing-root-without-evidence",
                "<mapper/>",
                detected = false,
                anchored = false,
                keys = emptyList(),
                envelopePresent = true,
                envelopeRootName = "mapper",
                envelopeSelfClosing = true,
            ),
            Case(
                "trailing-content-after-close",
                """
                |<mapper namespace="com.example.TailMapper">
                |    <include refid="cols"/>
                |</mapper>
                |<!-- trailing note -->
                """.trimMargin(),
                detected = true,
                anchored = true,
                keys = listOf(ElementKey("include", null, 1)),
                envelopePresent = true,
                envelopeRootName = "mapper",
                envelopeClosePresent = true,
                namespace = "com.example.TailMapper",
            ),
            Case(
                "attributes-quotes-entity-newline",
                """
                |<mapper
                |    namespace='com.example.AttrMapper'
                |    description="a &lt; b &amp; c"
                |    data-id="42">
                |    <sql id="cols">id</sql>
                |</mapper>
                """.trimMargin(),
                detected = true,
                anchored = true,
                keys = listOf(ElementKey("sql", "cols", 0)),
                envelopePresent = true,
                envelopeRootName = "mapper",
                envelopeClosePresent = true,
                namespace = "com.example.AttrMapper",
            ),
            Case(
                "non-mapper-root-project",
                """
                |<?xml version="1.0" encoding="UTF-8"?>
                |<project xmlns="http://maven.apache.org/POM/4.0.0">
                |    <modelVersion>4.0.0</modelVersion>
                |</project>
                """.trimMargin(),
                detected = false,
                anchored = false,
                keys = emptyList(),
                envelopePresent = true,
                envelopeRootName = "project",
                envelopeClosePresent = true,
            ),
            Case(
                "missing-close-tag",
                """
                |<mapper namespace="com.example.NoClose">
                |    <select id="a">SELECT 1
                """.trimMargin(),
                detected = true,
                anchored = false,
                keys = emptyList(),
                envelopePresent = true,
                envelopeRootName = "mapper",
                envelopeClosePresent = false,
                namespace = "com.example.NoClose",
            ),
            Case(
                "blank-text",
                "",
                detected = false,
                anchored = false,
                keys = emptyList(),
                envelopePresent = false,
            ),
            Case(
                "non-xml-text",
                "SELECT id FROM users\nWHERE id = #{id}\n",
                detected = false,
                anchored = false,
                keys = emptyList(),
                envelopePresent = false,
            ),
            Case(
                "mapper-doctype-but-root-is-configuration",
                """
                |<!DOCTYPE mapper PUBLIC "-//mybatis.org//DTD Mapper 3.0//EN" "http://mybatis.org/dtd/mybatis-3-mapper.dtd">
                |<configuration>
                |    <settings/>
                |</configuration>
                """.trimMargin(),
                detected = false,
                anchored = false,
                keys = emptyList(),
                envelopePresent = true,
                envelopeRootName = "configuration",
                envelopeClosePresent = true,
            ),
            Case(
                "root-open-tag-never-closed",
                """
                |<mapper namespace="com.example.Unclosed"
                |    <select id="a">SELECT 1
                """.trimMargin(),
                detected = false,
                anchored = false,
                keys = emptyList(),
                envelopePresent = false,
            ),
            Case(
                "xmlns-only-root-no-namespace-attribute",
                """
                |<mapper xmlns="http://mybatis.org/mybatis-3">
                |    <select id="a">SELECT 1</select>
                |</mapper>
                """.trimMargin(),
                detected = false,
                anchored = true,
                keys = listOf(ElementKey("select", "a", 0)),
                envelopePresent = true,
                envelopeRootName = "mapper",
                envelopeClosePresent = true,
            ),
            Case(
                "config-doctype-with-mapper-root",
                """
                |<!DOCTYPE configuration PUBLIC "-//mybatis.org//DTD Config 3.0//EN" "http://mybatis.org/dtd/mybatis-3-config.dtd">
                |<mapper>
                |    <select id="a">SELECT 1</select>
                |</mapper>
                """.trimMargin(),
                detected = false,
                anchored = true,
                keys = listOf(ElementKey("select", "a", 0)),
                envelopePresent = true,
                envelopeRootName = "mapper",
                envelopeClosePresent = true,
            ),
        )

        private val cases: List<Case> get() = CASES
    }
}
