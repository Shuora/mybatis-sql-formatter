package io.github.shuora.mybatissqlformatter.xml

/**
 * Pure, IDE-free decomposition of a recognized Mapper XML document into its opaque leading
 * prefix, root open tag, body fragment, close tag and trailing tail.
 *
 * This split mirrors the byte-preservation invariants fixed by spike #7 / ADR-0006: the XML
 * declaration and `<!DOCTYPE ...>` (including any internal subset `[ ... ]`) stay outside the
 * anchored fragment region. The prefix is preserved as one opaque string; the XML Layer never
 * parses, re-indents or rewrites it. No PSI, no XML parser and no regular-entity decoding appears
 * here: the split only carves the regions the platform fragment formatter is allowed to touch.
 */
internal data class MapperDocument(
    /** Everything before the root `<mapper>` open tag, verbatim (XML declaration, DOCTYPE, subset, leading EOLs). */
    val prolog: String,

    /** The full root open tag source, verbatim, e.g. `<mapper namespace="com.example.Mapper">`. */
    val openTag: String,

    /** Raw fragment between the root open tag and the root close tag. */
    val body: String,

    /** The root close tag source, verbatim, e.g. `</mapper>`. */
    val closeTag: String,

    /** Anything after the root close tag (usually empty); preserved verbatim. */
    val trailing: String,
) {
    companion object {
        private val OPEN_TAG = Regex("<mapper\\b[^>]*>")
        private val CLOSE_TAG = Regex("</mapper\\s*>")

        /**
         * Splits [text] into the regions above. Returns `null` when the document does not expose
         * a well-formed `<mapper> ... </mapper>` region the XML Layer can anchor on; the caller
         * then keeps the original text unchanged (fail-safe, no partial write).
         */
        fun parse(text: String): MapperDocument? {
            val open = OPEN_TAG.find(text) ?: return null
            // The open tag body must not hide a second '<' (e.g. a malformed tag the detector
            // tolerated): such a document is left untouched rather than anchored on a slice.
            if (open.value.indexOf('<', 1) >= 0) return null

            val close = CLOSE_TAG.find(text, open.range.last + 1) ?: return null

            val prolog = text.substring(0, open.range.first)
            val body = text.substring(open.range.last + 1, close.range.first)
            val trailing = text.substring(close.range.last + 1)
            return MapperDocument(
                prolog = prolog,
                openTag = open.value,
                body = body,
                closeTag = close.value,
                trailing = trailing,
            )
        }
    }
}
