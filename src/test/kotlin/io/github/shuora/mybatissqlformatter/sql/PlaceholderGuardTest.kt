package io.github.shuora.mybatissqlformatter.sql

import io.github.shuora.mybatissqlformatter.test.PlaceholderConservation
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure JUnit4 coverage for the [PlaceholderGuard] sentinel mask/restore round trip (issue #20).
 *
 * The guard is an IDE-free string seam: these tests pin the losslessness contract — captured
 * placeholder slices round-trip byte-for-byte, ordinary SQL whitespace outside placeholders is kept,
 * and any sentinel inventory break degrades to a `null` restore the caller treats as "keep the
 * original island".
 */
class PlaceholderGuardTest {

    private val fixtures = listOf(
        "select id from users where id = #{id}",
        "select #{ user.name }, #{ user.email } from users where id = #{id,jdbcType=BIGINT,mode=IN}",
        "select ${'$'}{tableName} from ${'$'}{schema.table} where name = #{name,javaType=String,mode=OUT}",
        "insert into t (a, b) values (#{a}, #{b,jdbcType=INT,mode=IN})",
        "select id, name from users where status = #{status} and deleted = false",
    )

    @Test
    fun `mask captures placeholders in order and restore round-trips bytes verbatim`() {
        for (sql in fixtures) {
            val masked = PlaceholderGuard.mask(sql)

            assertEquals("captured slice count and sentinel count must match", masked.placeholders.size, masked.sentinels.size)
            assertEquals("captured slices must equal a fresh balanced scan", PlaceholderGuard.extractRaw(sql), masked.placeholders)
            assertFalse("masked island must not carry placeholder syntax", PlaceholderConservation.hasPlaceholderSyntax(masked.masked))
            assertTrue("masked island must carry one sentinel per placeholder", masked.masked.contains(masked.sentinels.first()))

            val restored = PlaceholderGuard.restore(masked.masked, masked.placeholders)
            assertEquals("restore must return the original island byte-for-byte", sql, restored)
            PlaceholderConservation.assertConserved("guard round trip", sql, restored!!)
        }
    }

    @Test
    fun `restore keeps ordinary whitespace outside placeholders untouched`() {
        val sql = "select   id   from   t   where   id = #{id}   and   name = 'x'"
        val masked = PlaceholderGuard.mask(sql)

        assertEquals(sql, PlaceholderGuard.restore(masked.masked, masked.placeholders))
    }

    @Test
    fun `restore returns null when a sentinel is missing`() {
        val sql = "select id from t where a = #{a} and b = #{b}"
        val masked = PlaceholderGuard.mask(sql)
        val withoutFirst = masked.masked.replace(masked.sentinels[0], "")

        assertNull(PlaceholderGuard.restore(withoutFirst, masked.placeholders))
    }

    @Test
    fun `restore returns null when a sentinel slot is duplicated`() {
        val sql = "select id from t where a = #{a} and b = #{b}"
        val masked = PlaceholderGuard.mask(sql)
        val duplicated = masked.masked.replace(masked.sentinels[0], masked.sentinels[1])

        assertNull(PlaceholderGuard.restore(duplicated, masked.placeholders))
    }

    @Test
    fun `restore returns null when the placeholder count does not match the sentinel count`() {
        val sql = "select id from t where id = #{id}"
        val masked = PlaceholderGuard.mask(sql)

        assertNull(PlaceholderGuard.restore(masked.masked, masked.placeholders + "#{extra}"))
    }

    @Test
    fun `mask with no placeholder leaves the island identity-mapped`() {
        val sql = "select id, name from users where deleted = false order by id desc"
        val masked = PlaceholderGuard.mask(sql)

        assertEquals(sql, masked.masked)
        assertTrue(masked.placeholders.isEmpty())
        assertEquals(sql, PlaceholderGuard.restore(masked.masked, masked.placeholders))
    }
}
