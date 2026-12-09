package io.github.shuora.mybatissqlformatter.backfill

import io.github.shuora.mybatissqlformatter.backfill.BackfillResult.Failure
import io.github.shuora.mybatissqlformatter.backfill.BackfillResult.Success
import io.github.shuora.mybatissqlformatter.backfill.FailureReason.PROTECTED_SPAN_MISMATCH
import io.github.shuora.mybatissqlformatter.backfill.FailureReason.TOKEN_COUNT_MISMATCH
import io.github.shuora.mybatissqlformatter.backfill.FailureReason.TOKEN_KIND_MISMATCH
import io.github.shuora.mybatissqlformatter.backfill.FailureReason.TOKEN_TEXT_MISMATCH
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure-JUnit seam for issue #11: the token-anchored backfill tool. Tests observe external
 * behavior only: given an original fragment and a formatted fragment, either the backfilled
 * text is returned (formatted whitespace, original token text) or a typed [Failure] keeps the
 * original text untouched. No Project, PSI or platform formatter is involved.
 */
class TokenAnchoredBackfillTest {

    private fun backfill(original: String, formatted: String): BackfillResult =
        TokenAnchoredBackfill.backfill(original, formatted)

    private fun assertFailure(
        result: BackfillResult,
        reason: FailureReason,
        original: String,
    ): Failure {
        assertTrue("expected a Failure, got $result", result is Failure)
        val failure = result as Failure
        assertEquals(reason, failure.reason)
        assertEquals("failure must expose the untouched original text", original, failure.originalText)
        return failure
    }

    // --- Success paths --------------------------------------------------------

    @Test
    fun `whitespace-only change is backfilled with formatted gaps and original token text`() {
        val original =
            "<select id=\"findUsers\">SELECT id,username FROM users WHERE id=#{userId}</select>"
        val formatted =
            "<select id=\"findUsers\">\n  SELECT id, username\n  FROM users\n  WHERE id = #{userId}\n</select>"

        val result = backfill(original, formatted)

        assertTrue(result is Success)
        assertEquals(formatted, (result as Success).text)
    }

    @Test
    fun `empty fragment backfills to empty`() {
        val result = backfill("", "")
        assertTrue(result is Success)
        assertEquals("", (result as Success).text)
    }

    @Test
    fun `whitespace-only fragment is kept unchanged`() {
        val original = "  \n\t "
        val result = backfill(original, "   ")
        assertTrue(result is Success)
        assertEquals(original, (result as Success).text)
    }

    @Test
    fun `single token fragment backfills`() {
        val original = "  #{userId}  "
        val result = backfill(original, "#{userId}")
        assertTrue(result is Success)
        // Edge whitespace belongs to the surrounding region and is preserved from the original.
        assertEquals("  #{userId}  ", (result as Success).text)
    }

    @Test
    fun `leading and trailing whitespace are kept from the original`() {
        val original = " SELECT a "
        val formatted = "SELECT   a"

        val result = backfill(original, formatted)

        assertTrue(result is Success)
        assertEquals(" SELECT   a ", (result as Success).text)
    }

    @Test
    fun `adopted gaps keep the original document line ending`() {
        val original = "<select>\r\nSELECT a\r\nFROM b\r\n</select>"
        val formatted = "<select>\n  SELECT a\n  FROM b\n</select>"
        val expected = "<select>\r\n  SELECT a\r\n  FROM b\r\n</select>"

        val result = backfill(original, formatted)

        assertTrue(result is Success)
        assertEquals(expected, (result as Success).text)
    }

    @Test
    fun `repeated placeholders are anchored in document order`() {
        val original = "WHERE #{first} AND #{second}"
        val formatted = "WHERE #{first}\n  AND #{second}"

        val result = backfill(original, formatted)

        assertTrue(result is Success)
        assertEquals(formatted, (result as Success).text)
    }

    @Test
    fun `include tag is treated as an opaque anchored unit`() {
        val original = "<include refid=\"UserMapper.selectUsers\"/><where>"
        val formatted = "<include refid=\"UserMapper.selectUsers\"/>\n<where>"

        val result = backfill(original, formatted)

        assertTrue(result is Success)
        assertEquals(formatted, (result as Success).text)
    }

    @Test
    fun `entity reference survives whitespace-only change`() {
        val original = "WHERE a &lt; b AND c &gt; d"
        val formatted = "WHERE a &lt; b\n  AND c &gt; d"

        val result = backfill(original, formatted)

        assertTrue(result is Success)
        assertEquals(formatted, (result as Success).text)
    }

    // --- Failure paths: original text is returned untouched, no partial write ---

    @Test
    fun `reordered ordinary identifiers fail with token text mismatch`() {
        val original = "SELECT a, b FROM c"
        val formatted = "SELECT b, a FROM c"

        val result = backfill(original, formatted)

        assertFailure(result, TOKEN_TEXT_MISMATCH, original)
    }

    @Test
    fun `placeholder body change fails with protected span mismatch`() {
        val original = "WHERE id = #{userId}"
        val formatted = "WHERE id = #{id}"

        val result = backfill(original, formatted)

        assertFailure(result, PROTECTED_SPAN_MISMATCH, original)
    }

    @Test
    fun `dollar placeholder body change fails with protected span mismatch`() {
        val original = "SELECT * FROM \${tableName}"
        val formatted = "SELECT * FROM \${table}"

        val result = backfill(original, formatted)

        assertFailure(result, PROTECTED_SPAN_MISMATCH, original)
    }

    @Test
    fun `CDATA body change fails with protected span mismatch`() {
        val original = "<![CDATA[ AND name < 'a' ]]>"
        val formatted = "<![CDATA[ AND name > 'a' ]]>"

        val result = backfill(original, formatted)

        assertFailure(result, PROTECTED_SPAN_MISMATCH, original)
    }

    @Test
    fun `OGNL attribute value change fails with protected span mismatch`() {
        val original = "<if test=\"name != null\">AND 1 = 1</if>"
        val formatted = "<if test=\"name == null\">AND 1 = 1</if>"

        val result = backfill(original, formatted)

        assertFailure(result, PROTECTED_SPAN_MISMATCH, original)
    }

    @Test
    fun `comment text change fails with protected span mismatch`() {
        val original = "<!-- old comment --> SELECT a"
        val formatted = "<!-- new comment --> SELECT a"

        val result = backfill(original, formatted)

        assertFailure(result, PROTECTED_SPAN_MISMATCH, original)
    }

    @Test
    fun `include refid change fails with protected span mismatch`() {
        val original = "<include refid=\"UserMapper.selectUsers\"/>"
        val formatted = "<include refid=\"OtherMapper.selectUsers\"/>"

        val result = backfill(original, formatted)

        assertFailure(result, PROTECTED_SPAN_MISMATCH, original)
    }

    @Test
    fun `added token fails with count mismatch`() {
        val original = "SELECT a FROM b"
        val formatted = "SELECT a FROM b WHERE c"

        val result = backfill(original, formatted)

        assertFailure(result, TOKEN_COUNT_MISMATCH, original)
    }

    @Test
    fun `removed token fails with count mismatch`() {
        val original = "SELECT a FROM b"
        val formatted = "SELECT a b"

        val result = backfill(original, formatted)

        assertFailure(result, TOKEN_COUNT_MISMATCH, original)
    }

    @Test
    fun `token kind change fails with kind mismatch`() {
        val original = "WHERE id = #{userId}"
        val formatted = "WHERE id = ?"

        val result = backfill(original, formatted)

        assertFailure(result, TOKEN_KIND_MISMATCH, original)
    }

    @Test
    fun `entity decoded into punctuation fails`() {
        val original = "WHERE a &lt; b"
        val formatted = "WHERE a < b"

        val result = backfill(original, formatted)

        assertTrue("expected a Failure, got $result", result is Failure)
        assertEquals(original, result.originalText)
    }

    @Test
    fun `tag name change fails with token text mismatch`() {
        val original = "<select id=\"a\">SELECT a</select>"
        val formatted = "<update id=\"a\">SELECT a</update>"

        val result = backfill(original, formatted)

        assertFailure(result, TOKEN_TEXT_MISMATCH, original)
    }

    @Test
    fun `swapped repeated placeholders fail and keep the original order`() {
        val original = "WHERE #{first} AND #{second}"
        val formatted = "WHERE #{second}\n  AND #{first}"

        val result = backfill(original, formatted)

        val failure = assertFailure(result, PROTECTED_SPAN_MISMATCH, original)
        assertEquals(1, failure.tokenIndex)
        assertEquals("#{first}", failure.expected)
        assertEquals("#{second}", failure.actual)
    }

    // --- Typed exception and idempotence ---------------------------------------

    @Test
    fun `requireBackfill returns text on success and throws typed failure on mismatch`() {
        val original = "SELECT a FROM b"
        val formatted = "SELECT a\n  FROM b"

        assertEquals(formatted, TokenAnchoredBackfill.requireBackfill(original, formatted))

        val thrown = try {
            TokenAnchoredBackfill.requireBackfill(original, "SELECT a FROM b WHERE c")
            null
        } catch (e: BackfillMismatchException) {
            e
        }
        assertTrue(thrown is BackfillMismatchException)
        assertEquals(original, thrown!!.failure.originalText)
        assertNull(thrown.failure.expected) // count mismatch leaves no aligned diagnostic
    }

    @Test
    fun `backfill is idempotent, refilling the result with the same formatted text is a no-op`() {
        val original = "<select id=\"findUsers\">SELECT id,username FROM users</select>"
        val formatted = "<select id=\"findUsers\">\n  SELECT id, username\n  FROM users\n</select>"

        val first = backfill(original, formatted) as Success
        val second = backfill(first.text, formatted) as Success

        assertEquals(first.text, second.text)
    }

    @Test
    fun `failure diagnostic carries aligned token positions and never exposes formatted text`() {
        val original = "SELECT a FROM b"
        val formatted = "SELECT a FROM c"

        val failure = assertFailure(result = backfill(original, formatted), TOKEN_TEXT_MISMATCH, original)
        assertEquals(3, failure.tokenIndex)
        assertEquals("b", failure.expected)
        assertEquals("c", failure.actual)
    }
}
