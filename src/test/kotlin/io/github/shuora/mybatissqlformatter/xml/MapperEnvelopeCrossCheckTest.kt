package io.github.shuora.mybatissqlformatter.xml

import io.github.shuora.mybatissqlformatter.MapperXmlDetector
import io.github.shuora.mybatissqlformatter.selection.ElementKey
import io.github.shuora.mybatissqlformatter.selection.MapperTopLevelElements
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Cross-check tests for the three duplicated `<mapper>...</mapper>` plain-text split sites
 * (issue #35). Issue #35 extracts one shared envelope parse point; before that refactor lands,
 * these cases pin the observable conclusion of each site on the same boundary input:
 *
 *  - [MapperXmlDetector] detection boolean,
 *  - [MapperDocument] anchor slices (prolog / open tag / body / close tag / trailing),
 *  - [MapperTopLevelElements] top-level element list.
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
    )

    @Test
    fun `three sites agree on the boundary corpus`() {
        cases.forEach { case ->
            val detected = MapperXmlDetector.isMapperXml(case.text)
            val doc = MapperDocument.parse(case.text)
            val elements = MapperTopLevelElements.parse(case.text)

            assertEquals("${case.name}: detection", case.detected, detected)
            assertEquals("${case.name}: document anchored", case.anchored, doc != null)
            assertEquals("${case.name}: elements anchored", case.anchored, elements != null)

            if (doc != null) {
                // The opaque slices must reassemble the source text byte-for-byte.
                assertEquals(
                    "${case.name}: slices reassemble source",
                    case.text,
                    doc.prolog + doc.openTag + doc.body + doc.closeTag + doc.trailing,
                )
                val bodyStart = doc.prolog.length + doc.openTag.length
                val bodyEnd = bodyStart + doc.body.length

                val actualKeys = elements!!.map { it.key }
                assertEquals("${case.name}: element keys", case.keys, actualKeys)
                elements.forEach { el ->
                    assertTrue("${case.name}: openStart inside body", el.openStart >= bodyStart && el.openStart < bodyEnd)
                    assertTrue("${case.name}: end inside body", el.end > el.openStart && el.end <= bodyEnd)
                }
            } else {
                assertEquals("${case.name}: elements absent with absent document", null, elements)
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
            ),
            Case(
                "self-closing-root-with-namespace",
                "<mapper namespace=\"com.example.SelfClose\"/>",
                detected = true,
                anchored = false,
                keys = emptyList(),
            ),
            Case(
                "self-closing-root-without-evidence",
                "<mapper/>",
                detected = false,
                anchored = false,
                keys = emptyList(),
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
            ),
            Case(
                "blank-text",
                "",
                detected = false,
                anchored = false,
                keys = emptyList(),
            ),
            Case(
                "non-xml-text",
                "SELECT id FROM users\nWHERE id = #{id}\n",
                detected = false,
                anchored = false,
                keys = emptyList(),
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
            ),
        )

        private val cases: List<Case> get() = CASES
    }
}
