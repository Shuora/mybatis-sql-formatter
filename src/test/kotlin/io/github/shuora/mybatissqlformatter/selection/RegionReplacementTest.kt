package io.github.shuora.mybatissqlformatter.selection

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure-JUnit coverage for region-scoped replacement planning (issue #27). Given the original text,
 * the whole-file formatted text and the resolved selection regions, the planner produces document
 * edits anchored on original offsets. Elements the selection did not claim stay outside every
 * edit, so their bytes are never rewritten.
 */
class RegionReplacementTest {

    @Test
    fun `one selected statement produces one edit, unselected blocks stay verbatim`() {
        val scope = SelectionResolver.resolve(ORIGINAL, islandSelection()) as FormattingScope.Regions
        val edits = RegionReplacement.plan(ORIGINAL, FORMATTED, scope)

        assertNotNull("selected elements must match onto the formatted text", edits)
        assertEquals(1, edits!!.size)
        val edit = edits[0]

        // Replacement comes from the formatted document; the untouched insertUser and resultMap
        // blocks keep their source bytes in the reassembled text.
        val reassembled = RegionReplacement.apply(ORIGINAL, edits)
        assertTrue(
            "unselected insertUser block must survive verbatim",
            reassembled.contains(blockById(ORIGINAL, "insertUser")),
        )
        assertTrue(
            "unselected resultMap block must survive verbatim",
            reassembled.contains(blockById(ORIGINAL, "userResultMap")),
        )
        // The replacement may be longer or shorter than the source slice: compare the replacement
        // against the same-length slice now occupying the replacement's original start offset.
        assertEquals(edit.replacement, reassembled.substring(edit.start, edit.start + edit.replacement.length))
        assertEquals(
            blockById(FORMATTED, "selectById").trim(),
            edit.replacement.trim(),
        )
    }

    @Test
    fun `two selected statements produce two ordered non-overlapping edits`() {
        val selectIsland = ORIGINAL.indexOf("SELECT id, name FROM users")
        val insertClose = ORIGINAL.indexOf("</insert>") + "</insert>".length
        val scope = SelectionResolver.resolve(ORIGINAL, selectIsland..insertClose) as FormattingScope.Regions
        val edits = RegionReplacement.plan(ORIGINAL, FORMATTED, scope)

        assertNotNull(edits)
        assertEquals(2, edits!!.size)
        assertTrue(edits[0].start < edits[1].start)
        assertTrue(edits[0].end <= edits[1].start)

        val reassembled = RegionReplacement.apply(ORIGINAL, edits)
        assertTrue(reassembled.contains(blockById(ORIGINAL, "userResultMap")))
        assertTrue(reassembled.contains(selfCloseTag(ORIGINAL, "cache")))
    }

    @Test
    fun `formatted identical to original yields no edits and reports unchanged`() {
        val scope = SelectionResolver.resolve(ORIGINAL, islandSelection()) as FormattingScope.Regions
        val edits = RegionReplacement.plan(ORIGINAL, ORIGINAL, scope)

        assertNotNull(edits)
        assertTrue("identical replacements are skipped so the session can report Unchanged", edits!!.isEmpty())
    }

    @Test
    fun `indentation-only delta on a selected block still plans a region edit`() {
        val scope = SelectionResolver.resolve(ORIGINAL, islandSelection()) as FormattingScope.Regions
        val sourceBlock = blockById(ORIGINAL, "selectById")
        val indentedBlock = sourceBlock.lines().joinToString("\n") { "  $it" }
        val reformattedIndentOnly = ORIGINAL.replace(sourceBlock, indentedBlock)

        val edits = RegionReplacement.plan(ORIGINAL, reformattedIndentOnly, scope)

        assertNotNull("the selected element still anchors", edits)
        assertEquals(
            "XML/SQL indentation is plugin-owned output: a selected indentation correction must not be " +
                "treated as an equivalent no-op",
            1,
            edits!!.size,
        )
        val reassembled = RegionReplacement.apply(ORIGINAL, edits)
        assertTrue("the corrected selected block is spliced back", reassembled.contains(indentedBlock))
        assertTrue("the unselected insert block stays verbatim", reassembled.contains(blockById(ORIGINAL, "insertUser")))
    }

    @Test
    fun `unmatched selected element plans null and the entry keeps the Document instead of a whole-file fallback`() {
        val scope = SelectionResolver.resolve(ORIGINAL, islandSelection()) as FormattingScope.Regions
        // The formatted text lost the selectById element id: matching fails closed rather than
        // splicing a wrong slice into the Document. Under issue #50 a null plan is the anchor
        // mismatch the entry reports as BACKFILL_MISMATCH; it must not trigger a whole-file
        // replacement (spec #49 §8, acceptance criterion 4).
        val renamed = FORMATTED.replace("selectById", "selectByIdRenamed")

        assertNull(RegionReplacement.plan(ORIGINAL, renamed, scope))
    }

    @Test
    fun `edits apply in descending offset order and reassemble the expected text`() {
        val scope = SelectionResolver.resolve(ORIGINAL, islandSelection()) as FormattingScope.Regions
        val edits = RegionReplacement.plan(ORIGINAL, FORMATTED, scope)!!

        val manual = StringBuilder(ORIGINAL)
        edits.sortedByDescending { it.start }.forEach {
            manual.replace(it.start, it.end, it.replacement)
        }

        assertEquals(manual.toString(), RegionReplacement.apply(ORIGINAL, edits))
    }

    @Test
    fun `current-document re-anchor locates blocks by ElementKey without reusing original offsets`() {
        val scope = SelectionResolver.resolve(ORIGINAL, islandSelection()) as FormattingScope.Regions
        val edits = RegionReplacement.planForCurrent(CURRENT, FORMATTED, scope)

        assertNotNull("selected element must match in both current and formatted text", edits)
        assertEquals(1, edits!!.size)

        val currentSelect = MapperTopLevelElements.parse(CURRENT)!!.first { it.id == "selectById" }
        assertEquals(
            "re-anchored edit must own the current Document block, not the pre-action offsets",
            SelectionResolver.leadingGapStart(CURRENT, currentSelect.openStart),
            edits[0].start,
        )
        assertEquals(currentSelect.end, edits[0].end)
        val formattedSelect = MapperTopLevelElements.parse(FORMATTED)!!.first { it.id == "selectById" }
        val formattedBlock = FORMATTED.substring(SelectionResolver.leadingGapStart(FORMATTED, formattedSelect.openStart), formattedSelect.end)
        assertEquals(formattedBlock, edits[0].replacement)

        val reassembled = RegionReplacement.apply(CURRENT, edits)
        assertTrue("unselected insertUser block keeps its current-Document bytes", reassembled.contains(blockById(CURRENT, "insertUser")))
        assertTrue("unselected resultMap block keeps its current-Document bytes", reassembled.contains(blockById(CURRENT, "userResultMap")))
    }

    @Test
    fun `current-document re-anchor returns null when the selected key disappears from the current text`() {
        val scope = SelectionResolver.resolve(ORIGINAL, islandSelection()) as FormattingScope.Regions
        // The platform Document renamed or replaced the selected element after the pre-action
        // snapshot: key matching fails closed, so the planner does not splice a formatted slice onto
        // the wrong block and the entry reports BACKFILL_MISMATCH instead of a whole-file fallback.
        val drifted = CURRENT.replace("selectById", "selectByIdRenamed")

        assertNull(RegionReplacement.planForCurrent(drifted, FORMATTED, scope))
    }

    private fun islandSelection(): IntRange {
        val island = ORIGINAL.indexOf("SELECT id, name FROM users")
        return island..(island + 6)
    }

    private fun blockById(text: String, id: String): String {
        for (tag in KNOWN_TAGS) {
            Regex("<$tag\\b[^>]*\\bid=\"$id\"[\\s\\S]*?(?:/>|</$tag>)", RegexOption.IGNORE_CASE)
                .find(text)?.let { return it.value }
        }
        error("element with id '$id' not found")
    }

    private fun selfCloseTag(text: String, tag: String): String =
        Regex("<$tag\\b[^>]*/>", RegexOption.IGNORE_CASE).find(text)!!.value

    private companion object {
        val KNOWN_TAGS = listOf("select", "insert", "update", "delete", "sql", "resultMap", "cache")

        val ORIGINAL = """
            <?xml version="1.0" encoding="UTF-8"?>
            <mapper namespace="com.example.Mapper">
                <resultMap id="userResultMap" type="com.example.User">
                    <id property="id" column="id"/>
                </resultMap>

                <cache eviction="LRU"/>

                <select id="selectById" resultType="map">
                    SELECT id, name FROM users WHERE id = #{id}
                </select>

                <insert id="insertUser" parameterType="com.example.User">
                    INSERT INTO users (name) VALUES (#{name})
                </insert>
            </mapper>
        """.trimIndent()

        // Whole-file formatted counterpart: the selected statement's SQL spacing and indentation
        // are canonicalized; every unselected block is byte-identical to the original.
        val FORMATTED = """
            <?xml version="1.0" encoding="UTF-8"?>
            <mapper namespace="com.example.Mapper">
                <resultMap id="userResultMap" type="com.example.User">
                    <id property="id" column="id"/>
                </resultMap>

                <cache eviction="LRU"/>

                <select id="selectById" resultType="map">
                    SELECT id, name
                    FROM users
                    WHERE id = #{id}
                </select>

                <insert id="insertUser" parameterType="com.example.User">
                    INSERT INTO users (name)
                    VALUES (#{name})
                </insert>
            </mapper>
        """.trimIndent()

        // Platform-rewritten Document: tags and SQL text keep their ElementKeys, but indentation and
        // line offsets differ from the pre-action snapshot, so original block offsets cannot be reused.
        val CURRENT = """
            <?xml version="1.0" encoding="UTF-8"?>
            <mapper namespace="com.example.Mapper">
              <resultMap id="userResultMap" type="com.example.User">
                <id property="id" column="id"/>
              </resultMap>

              <cache eviction="LRU"/>

              <select id="selectById" resultType="map">
                SELECT id, name FROM users WHERE id = #{id}
              </select>

              <insert id="insertUser" parameterType="com.example.User">
                INSERT INTO users (name) VALUES (#{name})
              </insert>
            </mapper>
        """.trimIndent()
    }
}
