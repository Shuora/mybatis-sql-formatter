package io.github.shuora.mybatissqlformatter.backfill

import io.github.shuora.mybatissqlformatter.backfill.AnchorTokenizer.Kind
import io.github.shuora.mybatissqlformatter.backfill.AnchorTokenizer.ParsedIsland

/**
 * Token-anchored backfill tool for issue #11 (spec #1, "Two-Layer Formatting": backfill anchors
 * on the token sequence, never on line numbers or character offsets).
 *
 * Given an [original] fragment as extracted from the source Mapper XML and a [formatted] fragment
 * produced by the platform XML / SQL formatter, the backfill rewrites the formatted whitespace
 * back onto the original text while keeping every anchored token's text character-for-character
 * unchanged. Anchoring is by ordered token sequence: repeated tokens are matched first-to-first,
 * in document order.
 *
 * Safety contract (the failure default is "leave the original untouched"):
 *  * If the two token sequences differ in count, kind, or token text, [backfill] returns a typed
 *    [BackfillResult.Failure] carrying the untouched [BackfillResult.originalText]. No partial
 *    write happens: a caller either applies [BackfillResult.Success.text] as a whole, or keeps
 *    the original region. There is no path that writes a slice of the formatted fragment.
 *  * Protected spans are compared verbatim and must not be rewritten: `#{...}` / `${...}`
 *    placeholder bodies, CDATA sections, XML comments, quoted attribute values (OGNL expressions
 *    and SQL string literals), and XML entity references.
 *  * Whitespace is the only free-to-change gap: indentation, line breaks and inter-token spacing
 *    come from the formatted fragment; leading and trailing whitespace of the region belong to
 *    the surrounding document and are preserved from the original. Adopted gaps keep the original
 *    region's dominant line ending (LF or CRLF).
 *
 * Issue #52 (spec #49 §5): the Entity Guard decodes the `&lt;` / `&gt;` / bare `&amp;` entities
 * before the SQL engine and hands the backfill the parsed engine-facing island together with a
 * per-token original-spelling table. Token anchoring runs on those decoded tokens; the rebuilt
 * token text is then swapped back to the original entity spelling at the recorded offsets, so the
 * engine never sees a raw entity while the output keeps the source spelling.
 *
 * This is the IDE-free pure-function seam (ADR-0004): no Project, PSI, `CodeStyleSettings` or
 * platform formatter appears here; inputs and outputs are plain strings. Applying the result to a
 * document happens later, inside a write command action, by the ReformatCode entry point.
 *
 * Token-text comparison follows the [BackfillPolicy]: [BackfillPolicy.STRICT] (#11 baseline)
 * requires exact equality for every anchored token; [BackfillPolicy.SQL_WORD_CASE] (issue #15)
 * additionally permits an ordinary WORD token to differ by letter case only, adopting the formatted
 * WORD text. Protected spans and every other token kind remain strict under both policies.
 */
object TokenAnchoredBackfill {

    /**
     * Aligns [original] and [formatted] by anchored token sequence.
     *
     * @return [BackfillResult.Success] with the backfilled text, or [BackfillResult.Failure]
     *   whose [BackfillResult.originalText] is the original fragment untouched.
     */
    fun backfill(original: String, formatted: String): BackfillResult =
        backfill(original, formatted, BackfillPolicy.STRICT)

    /**
     * Aligns [original] and [formatted] by anchored token sequence under the given [policy].
     *
     * @return [BackfillResult.Success] with the backfilled text, or [BackfillResult.Failure]
     *   whose [BackfillResult.originalText] is the original fragment untouched.
     */
    fun backfill(original: String, formatted: String, policy: BackfillPolicy): BackfillResult {
        val parsed = AnchorTokenizer.parse(original)
        return backfill(original, parsed, formatted, policy, emptyList())
    }

    /**
     * Issue #52 overload: aligns a Guard-parsed engine-facing island against [formatted], then
     * restores the per-token original entity spellings recorded by the Entity Guard. The Guard's
     * [parsed] island is reused here instead of parsing the Guard's engine-facing island again; the
     * formatter's [formatted] fragment is still parsed below, so spelling indices and anchored token
     * indices stay aligned on the Guard-produced token list.
     */
    internal fun backfill(
        original: String,
        parsed: ParsedIsland,
        formatted: String,
        policy: BackfillPolicy,
        spellings: List<List<AnchorTokenizer.TokenSpelling>>,
    ): BackfillResult {
        val orig = parsed
        val fmt = AnchorTokenizer.parse(formatted)
        val adoptFormattedText = BooleanArray(orig.tokens.size)

        if (orig.tokens.size != fmt.tokens.size) {
            return BackfillResult.Failure(
                reason = FailureReason.TOKEN_COUNT_MISMATCH,
                tokenIndex = -1,
                expected = null,
                actual = null,
                message = "Backfill anchor failed: original has ${orig.tokens.size} anchored token(s), " +
                    "formatted has ${fmt.tokens.size}; keeping the original fragment.",
                originalText = original,
            )
        }
        if (orig.tokens.isEmpty()) {
            return BackfillResult.Success(text = original, originalText = original)
        }

        for (i in orig.tokens.indices) {
            val o = orig.tokens[i]
            val f = fmt.tokens[i]
            when {
                o.kind != f.kind -> return failure(
                    FailureReason.TOKEN_KIND_MISMATCH, i, o.text, f.text, original,
                    "token kind mismatch at anchored position $i: original ${o.kind} '${o.text}', " +
                        "formatted ${f.kind} '${f.text}'; keeping the original fragment.",
                )
                o.text != f.text -> {
                    val caseOnlyWordRewrite = policy.allowWordCaseRewrite &&
                        o.kind == Kind.WORD &&
                        o.text.equals(f.text, ignoreCase = true)
                    when {
                        caseOnlyWordRewrite -> adoptFormattedText[i] = true
                        o.kind in PROTECTED_KINDS -> return failure(
                            FailureReason.PROTECTED_SPAN_MISMATCH, i, o.text, f.text, original,
                            "protected span mismatch at anchored position $i (${o.kind}): original '${o.text}', " +
                                "formatted '${f.text}'; keeping the original fragment.",
                        )
                        else -> return failure(
                            FailureReason.TOKEN_TEXT_MISMATCH, i, o.text, f.text, original,
                            "token text mismatch at anchored position $i (${o.kind}): original '${o.text}', " +
                                "formatted '${f.text}'; keeping the original fragment.",
                        )
                    }
                }
            }
        }

        val eol = if (original.contains("\r\n")) "\r\n" else "\n"
        val text = buildString {
            append(orig.leadingGap)
            for (index in orig.tokens.indices) {
                val originalToken = orig.tokens[index]
                var tokenText = if (adoptFormattedText[index]) fmt.tokens[index].text else originalToken.text
                val anchors = spellings.getOrElse(index) { emptyList() }
                if (anchors.isNotEmpty()) {
                    // Right-to-left so an earlier offset stays valid after a longer spelling replaces it.
                    for (anchor in anchors.sortedByDescending { it.offsetInToken }) {
                        tokenText = tokenText.replaceRange(anchor.offsetInToken, anchor.offsetInToken + 1, anchor.spell)
                    }
                }
                append(tokenText)
                val gap = if (index == orig.tokens.lastIndex) {
                    orig.trailingGap
                } else {
                    normalizeEol(fmt.tokens[index].gapAfter, eol)
                }
                append(gap)
            }
        }
        return BackfillResult.Success(text = text, originalText = original)
    }

    /**
     * Backfill that throws on mismatch instead of returning a result. Preferred only where the
     * caller already runs inside a command and treats any anchor failure as a hard abort; the
     * thrown [BackfillMismatchException] exposes the typed [BackfillResult.Failure].
     */
    fun requireBackfill(original: String, formatted: String): String = when (val result = backfill(original, formatted)) {
        is BackfillResult.Success -> result.text
        is BackfillResult.Failure -> throw BackfillMismatchException(result)
    }

    private fun failure(
        reason: FailureReason,
        tokenIndex: Int,
        expected: String?,
        actual: String?,
        original: String,
        message: String,
    ) = BackfillResult.Failure(reason, tokenIndex, expected, actual, message, original)

    private fun normalizeEol(gap: String, eol: String): String =
        gap.replace("\r\n", "\n").replace("\n", eol)

    private val PROTECTED_KINDS = setOf(
        Kind.PLACEHOLDER,
        Kind.CDATA,
        Kind.COMMENT,
        Kind.ATTR_VALUE,
        Kind.ENTITY,
    )
}

/** Result of [TokenAnchoredBackfill.backfill]: either backfilled text, or a typed anchor failure. */
sealed interface BackfillResult {
    /** The original fragment, untouched. A caller keeps this on failure; a success keeps it for reference. */
    val originalText: String

    /** Backfill succeeded: [text] is the region to apply, as a whole, inside a write command. */
    data class Success(
        val text: String,
        override val originalText: String,
    ) : BackfillResult

    /**
     * Anchor failure: the token sequences differ and no slice of [formatted] was applied.
     * [originalText] is the only text the caller may keep; [tokenIndex] is the first aligned
     * position where the mismatch was detected, or `-1` for a count mismatch.
     */
    data class Failure(
        val reason: FailureReason,
        val tokenIndex: Int,
        val expected: String?,
        val actual: String?,
        val message: String,
        override val originalText: String,
    ) : BackfillResult
}

/** Why a token-anchored backfill refused to apply the formatted fragment. */
sealed class FailureReason {
    /** formatted has fewer or more anchored tokens than the original (token added or removed). */
    object TOKEN_COUNT_MISMATCH : FailureReason()

    /** Aligned anchored tokens belong to different token kinds (e.g. placeholder vs punctuation). */
    object TOKEN_KIND_MISMATCH : FailureReason()

    /** A protected span (`#{}` / `${}` / CDATA / comment / quoted value / entity) was rewritten. */
    object PROTECTED_SPAN_MISMATCH : FailureReason()

    /** An ordinary anchored token (tag name, attribute name, identifier, keyword, number, punctuation) differs. */
    object TOKEN_TEXT_MISMATCH : FailureReason()
}

/** Typed, catchable failure thrown by [TokenAnchoredBackfill.requireBackfill]; exposes the [failure]. */
class BackfillMismatchException(
    val failure: BackfillResult.Failure,
) : IllegalStateException(failure.message)
