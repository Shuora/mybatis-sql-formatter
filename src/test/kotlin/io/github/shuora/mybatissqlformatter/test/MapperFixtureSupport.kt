package io.github.shuora.mybatissqlformatter.test

import org.junit.Assert

/**
 * Test-only support for issue #16 (XML + SQL whole-file combination): statement extraction and
 * the token-inventory conservation check shared by the pure-JUnit composition test and the headless
 * platform combination test.
 *
 * The conservation claim (ADR-0012 §"Non-pollution evidence") is narrower than a full SQL/XML token
 * parse: it anchors on the protected and structural spans the combination contract promises to
 * preserve — `#{...}` / `${...}` placeholders, SQL string literals, XML attribute values, tag
 * names, CDATA sections, XML comments and entity references. Count and ordered text of each class
 * must be identical before and after formatting. Interior whitespace is free to change; token
 * text is not.
 */
object MapperFixtureSupport {

    /** One statement element extracted from a mapper fixture for per-statement assertions. */
    data class FixtureStatement(
        val tag: String,
        val id: String,
        val openTag: String,
        val body: String,
        val closeTag: String,
    )

    private val STATEMENT_OPEN = Regex(
        """<(select|insert|update|delete)\b[^>]*>""",
        RegexOption.IGNORE_CASE,
    )
    private val ID_ATTR = Regex("""\bid\s*=\s*"([^"]*)"""")

    /** Top-level select/insert/update/delete statements in document order; nested boundary tags are not statements. */
    fun statements(xml: String): List<FixtureStatement> {
        val result = mutableListOf<FixtureStatement>()
        var cursor = 0
        while (cursor < xml.length) {
            val match = STATEMENT_OPEN.find(xml, cursor) ?: break
            val tag = match.groupValues[1].lowercase()
            val close = Regex("</" + Regex.escape(tag) + """\s*>""", RegexOption.IGNORE_CASE)
                .find(xml, match.range.last + 1)
                ?: break
            val bodyStart = match.range.last + 1
            val body = xml.substring(bodyStart, close.range.first)
            val id = ID_ATTR.find(match.value)?.groupValues?.get(1).orEmpty()
            result += FixtureStatement(tag, id, match.value, body, close.value)
            cursor = close.range.last + 1
        }
        return result
    }

    /** The raw source region of a named top-level element (self-closing or paired), or null. */
    fun namedElement(xml: String, name: String): String? {
        Regex("""<$name\b[^>]*/>""", RegexOption.IGNORE_CASE).find(xml)?.let { return it.value }
        Regex("""<$name\b[\s\S]*?</$name>""", RegexOption.IGNORE_CASE).find(xml)?.let { return it.value }
        return null
    }

    /** Everything before the root `<mapper>` open tag: XML declaration, DOCTYPE and leading comments. */
    fun prolog(xml: String): String {
        val open = Regex("<mapper\\b", RegexOption.IGNORE_CASE).find(xml) ?: return xml
        return xml.substring(0, open.range.first)
    }

    /**
     * Mixed benchmark mapper for issue #30/#36 performance work: select / insert / update / delete /
     * `<sql>` rotation, one dynamic `<if>` + `<foreach>` statement every seven, plus resultMap, cache,
     * placeholders and literals. 430 statements produce ~1986 lines and 356 top-level statements; the
     * generator is shared by the #30 baseline benchmark, the #36 gate test and the detached-cost probe
     * so all three measure the same sample.
     */
    fun benchmarkMapper(statements: Int): String {
        val sb = StringBuilder(
            """
            <?xml version="1.0" encoding="UTF-8"?>
            <mapper namespace="com.example.PerfMapper">
                <resultMap id="userMap" type="com.example.User">
                    <id property="id" column="id"/>
                    <result property="name" column="name"/>
                </resultMap>
                <cache flushInterval="60000"/>
            """.trimIndent(),
        )
        sb.append('\n')
        val tags = listOf("select", "insert", "update", "delete", "sql")
        for (i in 0 until statements) {
            if (i % DYNAMIC_EVERY == DYNAMIC_EVERY - 1) {
                sb.append(benchmarkDynamicStatement(i))
            } else {
                sb.append(benchmarkEligibleStatement(i, tags[i % tags.size]))
            }
            sb.append('\n')
        }
        sb.append("</mapper>\n")
        return sb.toString()
    }

    private fun benchmarkEligibleStatement(i: Int, tag: String): String = when (tag) {
        "insert" -> """
            |    <insert id="insert_$i">
            |        INSERT INTO perf_$i (id, name, status)
            |        VALUES (#{id_$i}, #{name_$i}, 'ACTIVE')
            |    </insert>
        """.trimMargin()
        "update" -> """
            |    <update id="update_$i">
            |        UPDATE perf_$i SET name = #{name_$i}, status = 'ACTIVE'
            |        WHERE id = #{id_$i}
            |    </update>
        """.trimMargin()
        "delete" -> """
            |    <delete id="delete_$i">
            |        DELETE FROM perf_$i WHERE id = #{id_$i}
            |    </delete>
        """.trimMargin()
        "sql" -> """
            |    <sql id="columns_$i">
            |        SELECT id, name, status FROM perf_$i
            |    </sql>
        """.trimMargin()
        else -> """
            |    <select id="select_$i" resultType="map">
            |        SELECT id, name, status
            |        FROM perf_$i
            |        WHERE id = #{id_$i}
            |        AND status = 'ACTIVE'
            |        ORDER BY created_at DESC
            |    </select>
        """.trimMargin()
    }

    private fun benchmarkDynamicStatement(i: Int): String = """
        |    <select id="dynamic_$i" resultType="map">
        |        SELECT id, name
        |        FROM perf_$i
        |        WHERE 1 = 1
        |        <if test="name != null">AND name = #{name_$i}</if>
        |        <foreach collection="ids" item="id">AND id = #{id}</foreach>
        |    </select>
    """.trimMargin()

    private const val DYNAMIC_EVERY = 7
}

/** Ordered, comparable inventory of the structural / protected spans a combination format must conserve. */
data class TokenInventory(
    val placeholders: List<String>,
    val literals: List<String>,
    val attrValues: List<String>,
    val tagNames: List<String>,
    val cdata: List<String>,
    val comments: List<String>,
    val entities: List<String>,
) {
    /** Human-readable description of every inventory class that differs, empty when conserved. */
    fun mismatches(other: TokenInventory): List<String> = buildList {
        if (placeholders != other.placeholders) add("placeholders: $placeholders != ${other.placeholders}")
        if (literals != other.literals) add("literals: $literals != ${other.literals}")
        if (attrValues != other.attrValues) add("attribute values: $attrValues != ${other.attrValues}")
        if (tagNames != other.tagNames) add("tag names: $tagNames != ${other.tagNames}")
        if (cdata != other.cdata) add("CDATA: $cdata != ${other.cdata}")
        if (comments != other.comments) add("comments: $comments != ${other.comments}")
        if (entities != other.entities) add("entities: $entities != ${other.entities}")
    }

    val totalCount: Int
        get() = placeholders.size + literals.size + attrValues.size + tagNames.size +
            cdata.size + comments.size + entities.size
}

object TokenInventoryCollector {
    private val PLACEHOLDER = Regex("""[#$]\{[^{}]*}""")
    private val LITERAL = Regex("""'[^']*(?:''[^']*)*'""")
    private val ATTR_VALUE = Regex("""\b[\w:-]+\s*=\s*"([^"]*)"""")
    private val TAG_NAME = Regex("""</?([A-Za-z_][\w-]*)""")
    private val CDATA = Regex("""<!\[CDATA\[[\s\S]*?\]\]>""")
    private val COMMENT = Regex("""<!--[\s\S]*?-->""")
    private val ENTITY = Regex("""&#\d+;|&#x[0-9a-fA-F]+;|&[A-Za-z][A-Za-z0-9]*;""")

    fun collect(text: String): TokenInventory = TokenInventory(
        placeholders = PLACEHOLDER.findAll(text).map { it.value }.toList(),
        literals = LITERAL.findAll(text).map { it.value }.toList(),
        attrValues = ATTR_VALUE.findAll(text).map { it.groupValues[1] }.toList(),
        tagNames = TAG_NAME.findAll(text).map { it.groupValues[1].lowercase() }.toList(),
        cdata = CDATA.findAll(text).map { it.value }.toList(),
        comments = COMMENT.findAll(text).map { it.value }.toList(),
        entities = ENTITY.findAll(text).map { it.value }.toList(),
    )

    /** Fails with a readable diff when [expected] and [actual] do not conserve every inventory class. */
    fun assertConserved(label: String, expected: TokenInventory, actual: TokenInventory) {
        val mismatches = expected.mismatches(actual)
        Assert.assertTrue(
            "[$label] token inventory not conserved (expected ${expected.totalCount} spans, " +
                "actual ${actual.totalCount}):\n" + mismatches.joinToString("\n"),
            mismatches.isEmpty(),
        )
    }
}
