package io.github.shuora.mybatissqlformatter.sql

import io.github.shuora.mybatissqlformatter.backfill.AnchorTokenizer
import io.github.shuora.mybatissqlformatter.backfill.AnchorTokenizer.TokenSpelling

/**
 * Issue #52 Entity Guard (spec #49 §5, "XML Entity Guard：解码 + token 原样回写").
 *
 * Pipeline position, between [PlaceholderGuard] masking and the SQL engine:
 *
 * ```
 * normalize island → PlaceholderGuard mask → Entity Guard decode → engine →
 *   token-anchored backfill (per-token original spelling table) → PlaceholderGuard restore
 * ```
 *
 * The engine must never see a raw XML entity: `&lt;` / `&gt;` / a bare `&amp;` are decoded to
 * `<` / `>` / `&` so the platform SQL formatter anchors on a legal operator or ampersand token.
 * The original entity spelling is recorded against the engine-facing token that replaces it, and
 * the token-anchored backfill swaps the spelling back when the island is rebuilt; whitespace
 * still comes from the formatter.
 *
 * Protection rules (the Guard never decodes):
 *  * entities inside a quoted SQL string literal, a CDATA section or an XML comment reach the
 *    Guard as part of their protected span token, never as a standalone ENTITY token;
 *  * `&quot;` / `&apos;` / numeric / custom entities are kept raw and stay protected anchors;
 *  * a double escape such as `&amp;lt;` or `&amp;amp;` keeps its `&amp;` raw: decoding it would
 *    expose a second entity layer to the engine and collapse the source spelling.
 *
 * The Guard is dialect-independent: entity protection applies on every dialect; the dialect only
 * decides how the SQL engine lays the decoded SQL out. No dialect name is read or branched on here.
 *
 * The masked island is parsed once here to decode its entities; the reconstructed engine-facing
 * island is parsed once more to build [GuardedIsland.parsed] and [GuardedIsland.spellings]. That
 * `ParsedIsland` is handed to the backfill, so the backfill does not parse the Guard's
 * engine-facing island again; it still parses the formatter's output when anchoring restored
 * spelling. Anchor indices and spelling indices stay aligned on this Guard-produced token list.
 */
internal object EntityGuard {

    /**
     * Result of one Guard pass over the placeholder-masked island.
     *
     * @property engineText island text for the SQL engine, with decodable entities replaced by
     *   their SQL-equivalent characters.
     * @property parsed [engineText] parsed by the shared tokenizer; handed to the backfill so it
     *   does not parse the Guard's engine-facing island again.
     * @property spellings per-token original entity spellings, parallel to [parsed] tokens; an
     *   empty list means the token keeps its engine-facing text verbatim.
     */
    data class GuardedIsland(
        val engineText: String,
        val parsed: AnchorTokenizer.ParsedIsland,
        val spellings: List<List<TokenSpelling>>,
        /**
         * The island carries a second-level escape (`&amp;lt;`, `&amp;amp;`, ...). Such a literal is
         * opaque to the SQL parser: letting the formatter reflow it exposes malformed token splits and
         * is not second-pass stable. The island keeps its source spelling and layout verbatim; the
         * decodable operator entities in other islands still anchor normally.
         */
        val preserveVerbatim: Boolean,
    )

    /**
     * Decodes the decodable operator entities in [masked] and records their original spellings.
     * Anything not recognized as a decodable entity is left byte-for-byte in
     * [GuardedIsland.engineText]; the island failure boundary around this call lives in
     * [SqlIslandReformer].
     */
    fun decode(masked: String): GuardedIsland {
        val src = AnchorTokenizer.parse(masked)
        val anchors = mutableListOf<Anchor>()
        var preserveVerbatim = false
        val builder = StringBuilder(masked.length)
        builder.append(src.leadingGap)

        src.tokens.forEach { token ->
            val decoded = decodeReplacement(masked, token)
            if (decoded == null && token.kind == AnchorTokenizer.Kind.ENTITY &&
                AnchorTokenizer.entityName(token.text) == "amp" && followsEntityLike(masked, token.end)
            ) {
                preserveVerbatim = true
            }
            val piece = decoded ?: token.text
            val pieceStart = builder.length
            builder.append(piece)
            if (decoded != null) {
                anchors += Anchor(engineOffset = pieceStart, spell = token.text)
            }
            builder.append(token.gapAfter)
        }
        builder.append(src.trailingGap)

        val engineText = builder.toString()
        val parsed = AnchorTokenizer.parse(engineText)
        val spellings = Array(parsed.tokens.size) { mutableListOf<TokenSpelling>() }

        anchors.forEach { anchor ->
            val tokenIndex = parsed.tokens.indexOfFirst {
                it.start <= anchor.engineOffset && anchor.engineOffset < it.end
            }
            if (tokenIndex >= 0) {
                spellings[tokenIndex] += TokenSpelling(
                    offsetInToken = anchor.engineOffset - parsed.tokens[tokenIndex].start,
                    spell = anchor.spell,
                )
            }
        }

        return GuardedIsland(engineText, parsed, spellings.map { it.toList() }, preserveVerbatim)
    }

    private data class Anchor(val engineOffset: Int, val spell: String)

    private fun decodeReplacement(masked: String, token: AnchorTokenizer.AnchorToken): String? {
        if (token.kind != AnchorTokenizer.Kind.ENTITY) return null
        val name = AnchorTokenizer.entityName(token.text) ?: return null
        val decoded = when (name) {
            "lt" -> "<"
            "gt" -> ">"
            "amp" -> "&"
            else -> return null
        }
        // A double escape (`&amp;lt;`, `&amp;amp;`, ...) keeps its first `&amp;` raw: the text
        // after the entity spelling itself looks like the next entity reference.
        if (name == "amp" && followsEntityLike(masked, token.end)) return null
        return decoded
    }

    private val CONTINUATION_ENTITY = Regex(
        """^(?:lt|gt|amp|quot|apos|[A-Za-z][A-Za-z0-9]*|#\d+|#x[0-9a-fA-F]+);""",
        RegexOption.IGNORE_CASE,
    )

    private fun followsEntityLike(masked: String, end: Int): Boolean {
        if (end >= masked.length) return false
        val tail = masked.substring(end, (end + 32).coerceAtMost(masked.length))
        return CONTINUATION_ENTITY.containsMatchIn(tail)
    }
}
