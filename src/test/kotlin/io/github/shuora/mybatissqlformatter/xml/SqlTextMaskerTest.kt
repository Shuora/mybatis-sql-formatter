package io.github.shuora.mybatissqlformatter.xml

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure JUnit seam tests for [SqlTextMasker] (issue #53, spec #49 §7): mask/restore round-trip,
 * boundary-whitespace preservation, sentinel collision refusal, restore inventory safety, the
 * layout-neutrality projection and the narrowing threshold. These assert external behavior only;
 * the XML Layer composition and the platform host stay out of scope here.
 */
class SqlTextMaskerTest {

    @Test
    fun `mask then restore round-trips the original bytes`() {
        val mask = SqlTextMasker.mask(MAPPER)!!

        assertEquals(MAPPER, SqlTextMasker.restore(mask.masked, mask.islands))
    }

    @Test
    fun `boundary whitespace is kept around the sentinel`() {
        val mask = SqlTextMasker.mask(MAPPER)!!

        // Own-line (source-block) island: the newline and child indentation before the sentinel and
        // the newline before the close tag after it are preserved; only the interior left.
        assertTrue(mask.masked.contains("\n        _MsfSql0000_\n        "))
        // The inline single-line island is left verbatim: the host's inline/own-line decision is
        // reproduced exactly only when the inline leaf keeps its original width (issue #53
        // narrowing rule, SqlTextMasker doc).
        assertTrue(mask.masked.contains("<insert id=\"ins\">INSERT INTO t (a) VALUES (#{a})</insert>"))
        assertEquals(1, mask.islands.size)
    }

    @Test
    fun `tags attributes comments cdata placeholders and entities survive the round-trip`() {
        val mask = SqlTextMasker.mask(MAPPER)!!
        val restored = SqlTextMasker.restore(mask.masked, mask.islands)!!

        assertEquals(MAPPER, restored)
        // The masked host input must not carry island SQL text, but CDATA and markup outside
        // islands stay verbatim.
        assertFalse(mask.masked.contains("FROM users"))
        assertTrue(mask.masked.contains("<![CDATA[ a < b ]]>"))
        assertTrue(mask.masked.contains("<!-- comment -->"))
        assertTrue(mask.masked.contains("""<resultMap id="rm" type="User">"""))
    }

    @Test
    fun `source already carrying a sentinel shape refuses to mask`() {
        val placeholderSentinel = MAPPER.replace("#{name}", "_MsfPh0007_")
        assertNull(SqlTextMasker.mask(placeholderSentinel))

        val islandSentinel = MAPPER.replace("#{name}", "_MsfSql0003_")
        assertNull(SqlTextMasker.mask(islandSentinel))
    }

    @Test
    fun `restore fails on missing duplicated or renumbered sentinel inventory`() {
        // No sentinel but an island captured: inventory does not round-trip.
        assertNull(SqlTextMasker.restore("plain text", listOf("interior")))
        // Two sentinels on the same slot: duplicates are rejected.
        assertNull(SqlTextMasker.restore("_MsfSql0000_ and _MsfSql0000_", listOf("a", "b")))
        // Sentinel count matches but slots are not 0..n-1.
        assertNull(SqlTextMasker.restore("_MsfSql0001_", listOf("a")))
    }

    @Test
    fun `threshold narrowing keeps islands shorter than the limit verbatim`() {
        val shortOnly = SqlTextMasker.mask(MAPPER, minIslandLength = 10_000)!!

        assertEquals(MAPPER, shortOnly.masked)
        assertTrue(shortOnly.islands.isEmpty())
    }

    @Test
    fun `signature ignores island interior but keeps tags attributes gaps and blank lines`() {
        val one = MAPPER
        val two = MAPPER.replace("SELECT id, name", "SELECT id, name /* a completely different comment */")

        val signatureOne = checkNotNull(SqlTextMasker.signature(one))
        val signatureTwo = checkNotNull(SqlTextMasker.signature(two))
        assertEquals(signatureOne, signatureTwo)

        // The projection covers inline and own-line islands alike; the multi-line mask eligibility
        // narrowing must not leak single-line SQL through the layout signature.
        val signature = checkNotNull(SqlTextMasker.signature(MAPPER))
        assertEquals(3, "«SQL_ISLAND»".toRegex().findAll(signature).count())
        assertFalse(signature.contains("INSERT INTO t"))
        assertFalse(signature.contains("COL_A"))

        val withExtraBlankLine = MAPPER.replace(
            "    <select id=\"find\"",
            "\n    <select id=\"find\"",
        )
        val signatureExtra = checkNotNull(SqlTextMasker.signature(withExtraBlankLine))
        assertTrue(signatureOne != signatureExtra)
    }

    @Test
    fun `signature returns null on unbalanced nested element instead of falling back to source`() {
        // A carve failure must be explicit: if signature silently returned the original text, the
        // neutrality gate could compare original against original and report green despite the
        // statement/where/if nesting not being balanced.
        val malformed = """
            <mapper namespace="com.example.MalformedMapper">
                <select id="bad">
                    SELECT a
                    <where><if test="x != null">AND a = #{x}</if>
                </select>
            </mapper>
        """.trimIndent()

        assertNull(SqlTextMasker.signature(malformed))
    }

    @Test
    fun `crlf boundary whitespace survives the mask restore round-trip`() {
        val crlf = MAPPER.replace("\n", "\r\n")
        val mask = SqlTextMasker.mask(crlf)!!

        assertEquals(crlf, SqlTextMasker.restore(mask.masked, mask.islands))
        assertTrue(mask.masked.contains("\r\n        _MsfSql0000_\r\n        "))
    }

    @Test
    fun `text outside statement elements is not an island`() {
        val mask = SqlTextMasker.mask(MAPPER)!!

        // resultMap / cache bodies are XML structure, not SQL islands: no sentinel may appear in
        // that slice, and only the source-block select body is captured (the inline insert and sql
        // fragment stay verbatim under the narrowing rule).
        assertFalse(mask.masked.substringBefore("<select").contains("_MsfSql"))
        assertEquals(1, mask.islands.size)
    }

    @Test
    fun `nested dynamic labels preserve boundary and restore interiors byte-for-byte`() {
        val nested = """
            <mapper namespace="com.example.NestedMapper">
                <select id="nested" resultType="com.example.User">
                    SELECT a,
                           b
                    <where><if test="x != null">AND a = #{x}</if></where>
                    ORDER BY a
                </select>
            </mapper>
        """.trimIndent()

        val mask = SqlTextMasker.mask(nested)!!

        // Restore must keep every island interior byte-for-byte; tag/comment/CDATA boundaries are
        // untouched. Only the multi-line SELECT interior is eligible; the inline <if> island and
        // the single-line ORDER BY island stay verbatim.
        assertEquals(nested, SqlTextMasker.restore(mask.masked, mask.islands))
        assertEquals(1, mask.islands.size)
        assertTrue(mask.masked.contains("AND a = #{x}"))
        assertTrue(mask.masked.contains("ORDER BY a"))
        assertEquals(1, mask.boundaries.size)
    }

    @Test
    fun `mask is idempotent over a restored document`() {
        val first = SqlTextMasker.mask(MAPPER)!!
        val restored = SqlTextMasker.restore(first.masked, first.islands)!!
        val second = SqlTextMasker.mask(restored)!!

        assertEquals(first.masked, second.masked)
    }

    private companion object {
        val MAPPER = """
            <mapper namespace="com.example.Mapper">
                <resultMap id="rm" type="User"><id property="id" column="uid"/></resultMap>
                <select id="find" resultMap="rm">
                    SELECT id, name
                    FROM users
                    WHERE name = #{name} AND note = &lt;x&gt;
                    <![CDATA[ a < b ]]>
                </select>
                <insert id="ins">INSERT INTO t (a) VALUES (#{a})</insert>
                <!-- comment -->
                <sql id="cols">COL_A, COL_B</sql>
            </mapper>
        """.trimIndent()
    }
}