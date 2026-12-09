package io.github.shuora.mybatissqlformatter.backfill

import io.github.shuora.mybatissqlformatter.backfill.BackfillResult.Failure
import io.github.shuora.mybatissqlformatter.backfill.BackfillResult.Success
import io.github.shuora.mybatissqlformatter.backfill.FailureReason.PROTECTED_SPAN_MISMATCH
import io.github.shuora.mybatissqlformatter.backfill.FailureReason.TOKEN_TEXT_MISMATCH
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure JUnit4 tests for issue #15's controlled WORD rewrite path in the token-anchored backfill.
 *
 * The SQL layer may legitimately rewrite ordinary SQL keywords' letter case (Code Style | SQL →
 * Keyword case). The [BackfillPolicy.SQL_WORD_CASE] policy permits a WORD token to differ by letter
 * case only, and adopts the formatted WORD text in that narrow case. Every other protection from
 * ADR-0006 stays strict: `#{...}` / `${...}` placeholders, string literals, CDATA, XML comments,
 * quoted attribute values, entities, numbers, punctuation, tag and attribute names still fail safe
 * on any text difference, and a failure never writes a slice of the formatted fragment.
 */
class BackfillWordCasePolicyTest {

    private val sql = BackfillPolicy.SQL_WORD_CASE
    private val strict = BackfillPolicy.STRICT

    private fun backfill(original: String, formatted: String, policy: BackfillPolicy) =
        TokenAnchoredBackfill.backfill(original, formatted, policy)

    @Test
    fun `sql policy adopts formatted letter case for case-only WORD differences and keeps formatted gaps`() {
        val original = "select id from users"
        val formatted = "SELECT\n  id\nFROM\n  users"

        val result = backfill(original, formatted, sql)

        assertTrue(result is Success)
        assertEquals(formatted, (result as Success).text)
    }

    @Test
    fun `sql policy still fails when an identifier differs by more than letter case`() {
        val original = "select id from users"
        val formatted = "select id from accounts"

        val result = backfill(original, formatted, sql)

        assertTrue(result is Failure)
        assertEquals(TOKEN_TEXT_MISMATCH, (result as Failure).reason)
        assertEquals(original, result.originalText)
    }

    @Test
    fun `placeholder rewritten by case remains a protected span mismatch under sql policy`() {
        val original = "where id = #{userId}"
        val formatted = "where id = #{userid}"

        val result = backfill(original, formatted, sql)

        assertTrue(result is Failure)
        assertEquals(PROTECTED_SPAN_MISMATCH, (result as Failure).reason)
        assertEquals(original, result.originalText)
    }

    @Test
    fun `string literal rewritten by case remains a protected span mismatch under sql policy`() {
        val original = "where name = 'Active'"
        val formatted = "where name = 'active'"

        val result = backfill(original, formatted, sql)

        assertTrue(result is Failure)
        assertEquals(PROTECTED_SPAN_MISMATCH, (result as Failure).reason)
        assertEquals(original, result.originalText)
    }

    @Test
    fun `xml comment rewritten by case remains a protected span mismatch under sql policy`() {
        val original = "<!-- Audit --> update t set a = 1"
        val formatted = "<!-- audit --> update t set a = 1"

        val result = backfill(original, formatted, sql)

        assertTrue(result is Failure)
        assertEquals(PROTECTED_SPAN_MISMATCH, (result as Failure).reason)
        assertEquals(original, result.originalText)
    }

    @Test
    fun `entity rewritten by case remains a protected span mismatch under sql policy`() {
        val original = "where a &lt; b"
        val formatted = "where a &LT; b"

        val result = backfill(original, formatted, sql)

        assertTrue(result is Failure)
        assertEquals(PROTECTED_SPAN_MISMATCH, (result as Failure).reason)
        assertEquals(original, result.originalText)
    }

    @Test
    fun `number token text change fails strict even under sql policy`() {
        val original = "select a from t where n = 1"
        val formatted = "select a from t where n = 2"

        val result = backfill(original, formatted, sql)

        assertTrue(result is Failure)
        assertEquals(TOKEN_TEXT_MISMATCH, (result as Failure).reason)
        assertEquals(original, result.originalText)
    }

    @Test
    fun `punctuation token text change fails strict even under sql policy`() {
        val original = "select a from t where n = 1"
        val formatted = "select a from t where n != 1"

        val result = backfill(original, formatted, sql)

        assertTrue(result is Failure)
        assertEquals(TOKEN_TEXT_MISMATCH, (result as Failure).reason)
        assertEquals(original, result.originalText)
    }

    @Test
    fun `tag name case change fails strict even under sql policy`() {
        val original = "<select id=\"x\">select 1</select>"
        val formatted = "<SELECT id=\"x\">select 1</SELECT>"

        val result = backfill(original, formatted, sql)

        assertTrue(result is Failure)
        assertEquals(TOKEN_TEXT_MISMATCH, (result as Failure).reason)
        assertEquals(original, result.originalText)
    }

    @Test
    fun `strict policy keeps failing on ordinary WORD case change, so relaxation is explicit per caller`() {
        val original = "select id from users"
        val formatted = "SELECT id FROM users"

        val result = backfill(original, formatted, strict)

        assertTrue(result is Failure)
        assertEquals(TOKEN_TEXT_MISMATCH, (result as Failure).reason)
        assertEquals(original, result.originalText)
    }

    @Test
    fun `second backfill on the adopted result is byte-for-byte stable under sql policy`() {
        val original = "select id from users"
        val formatted = "SELECT\n  id\nFROM\n  users"

        val first = backfill(original, formatted, sql) as Success
        val second = backfill(first.text, formatted, sql) as Success

        assertEquals(first.text, second.text)
    }
}
