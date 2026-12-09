package io.github.shuora.mybatissqlformatter.backfill

/**
 * Comparison policy for anchored ordinary tokens in [TokenAnchoredBackfill] (issue #15, ADR-0011).
 *
 *  * [STRICT] is the #11 baseline: every anchored token text must match character-for-character; the
 *    rebuilt text always takes the original token text. The XML Layer and any caller that must not
 *    adopt a formatter's token-text rewrite keeps this policy.
 *  * [SQL_WORD_CASE] is the SQL Layer policy: a [TokenAnchoredBackfill] ordinary `WORD` token may
 *    differ by letter case only (the SQL formatter's legitimate keyword/identifier case rewrite), and
 *    the formatted WORD text is adopted in that narrow case. Every protected span — `#{...}` /
 *    `${...}` placeholders, CDATA sections, XML comments, quoted OGNL/SQL literals and entity
 *    references — and every other token kind (tag name, attribute name, number, punctuation) stays
 *    strict, exactly as under [STRICT].
 *
 * The relaxation never swallows a real rewrite: a WORD whose letters differ beyond case still fails
 * safe, and any failure keeps the original fragment with no partial write (ADR-0006).
 */
class BackfillPolicy private constructor(internal val allowWordCaseRewrite: Boolean) {

    companion object {
        /** #11 baseline: strict character-for-character token text equality. */
        @JvmField
        val STRICT: BackfillPolicy = BackfillPolicy(false)

        /** SQL Layer: permit a case-only WORD rewrite and adopt the formatted WORD text. */
        @JvmField
        val SQL_WORD_CASE: BackfillPolicy = BackfillPolicy(true)
    }
}
