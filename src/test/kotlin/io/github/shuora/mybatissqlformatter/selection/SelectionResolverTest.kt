package io.github.shuora.mybatissqlformatter.selection

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure-JUnit coverage for Minimal Complete Element resolution (issue #27,
 * `docs/adr/0017-selection-minimal-complete-element.md`). The resolver is a plain-text pure
 * function: it maps a caret / an offset range over mapper source onto either the whole file or the
 * list of top-level elements the selection intersects. No Project, PSI or Document appears here.
 */
class SelectionResolverTest {

    @Test
    fun `no selection resolves to whole file`() {
        val scope = SelectionResolver.resolve(MAPPER, selection = null)
        assertTrue(scope is FormattingScope.WholeFile)
    }

    @Test
    fun `caret-only selection resolves to whole file`() {
        val island = MAPPER.indexOf("SELECT id, name FROM users")
        val scope = SelectionResolver.resolve(MAPPER, island..island)
        assertTrue(scope is FormattingScope.WholeFile)
    }

    @Test
    fun `selection inside a sql island extends to its statement element`() {
        val island = MAPPER.indexOf("SELECT id, name FROM users")
        val scope = SelectionResolver.resolve(MAPPER, island..(island + 6))

        val regions = assertRegions(scope)
        assertEquals(1, regions.size)
        assertEquals("select", regions[0].key.name)
        assertEquals("selectById", regions[0].key.id)
        // The block spans the leading indentation gap and the whole statement open/close pair.
        val open = MAPPER.indexOf("<select id=\"selectById\"")
        val close = MAPPER.indexOf("</select>", open) + "</select>".length
        assertEquals(leadingGapStart(MAPPER, open), regions[0].blockStart)
        assertEquals(close, regions[0].blockEnd)
    }

    @Test
    fun `selection crossing two statements selects both in document order`() {
        val selectIsland = MAPPER.indexOf("SELECT id, name FROM users")
        val insertOpen = MAPPER.indexOf("<insert id=\"insertUser\"")
        val secondClose = MAPPER.indexOf("</insert>", insertOpen) + "</insert>".length

        val scope = SelectionResolver.resolve(MAPPER, selectIsland..secondClose)
        val regions = assertRegions(scope)

        assertEquals(2, regions.size)
        assertEquals("select", regions[0].key.name)
        assertEquals("selectById", regions[0].key.id)
        assertEquals("insert", regions[1].key.name)
        assertEquals("insertUser", regions[1].key.id)
        assertTrue("regions must be ordered by source offset", regions[0].blockStart < regions[1].blockStart)
    }

    @Test
    fun `selection inside a resultMap body selects the resultMap element`() {
        val prop = MAPPER.indexOf("property=\"userName\"")
        val scope = SelectionResolver.resolve(MAPPER, prop..(prop + 4))
        val regions = assertRegions(scope)

        assertEquals(1, regions.size)
        assertEquals("resultmap", regions[0].key.name)
        assertEquals("userResultMap", regions[0].key.id)
    }

    @Test
    fun `selection inside a self-closing cache selects the cache element`() {
        val cache = MAPPER.indexOf("<cache ")
        val scope = SelectionResolver.resolve(MAPPER, cache..(cache + 6))
        val regions = assertRegions(scope)

        assertEquals(1, regions.size)
        assertEquals("cache", regions[0].key.name)
        assertFalse(regions[0].blockEnd <= cache)
    }

    @Test
    fun `selection in the prolog falls back to whole file`() {
        val scope = SelectionResolver.resolve(MAPPER, 1..8)
        assertTrue(scope is FormattingScope.WholeFile)
    }

    @Test
    fun `selection in an inter-element gap falls back to whole file`() {
        val gapStart = MAPPER.indexOf("</resultMap>") + "</resultMap>".length
        val cacheStart = MAPPER.indexOf("<cache ")
        val middle = (gapStart + cacheStart) / 2

        val scope = SelectionResolver.resolve(MAPPER, middle..(middle + 1))
        assertTrue(scope is FormattingScope.WholeFile)
    }

    @Test
    fun `selection outside the text length clamps and does not throw`() {
        val scope = SelectionResolver.resolve(MAPPER, -4..(MAPPER.length + 10))
        assertTrue(scope is FormattingScope.Regions || scope is FormattingScope.WholeFile)
    }

    @Test
    fun `non-anchorable text resolves to whole file`() {
        val scope = SelectionResolver.resolve("<beans><bean/></beans>", 2..20)
        assertTrue(scope is FormattingScope.WholeFile)
    }

    private fun assertRegions(scope: FormattingScope): List<SelectedElement> {
        check(scope is FormattingScope.Regions) { "expected region scope, but was $scope" }
        return scope.elements
    }

    private fun leadingGapStart(text: String, openStart: Int): Int {
        var i = openStart - 1
        while (i >= 0 && (text[i] == ' ' || text[i] == '\t')) i--
        return if (i >= 0 && text[i] == '\n') i + 1 else openStart
    }

    private companion object {
        val MAPPER = """
            <?xml version="1.0" encoding="UTF-8"?>
            <mapper namespace="com.example.Mapper">
                <resultMap id="userResultMap" type="com.example.User">
                    <id property="id" column="id"/>
                    <result property="userName" column="user_name"/>
                </resultMap>

                <cache eviction="LRU" flushInterval="60000" size="512"/>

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
