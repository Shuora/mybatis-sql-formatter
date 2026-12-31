package io.github.shuora.mybatissqlformatter.xml

import io.github.shuora.mybatissqlformatter.compat.matchAtCompat
/**
 * Pure, IDE-free decomposition of a recognized Mapper XML document into its opaque leading
 * prefix, root open tag, body fragment, close tag and trailing tail.
 *
 * This split mirrors the byte-preservation invariants fixed by spike #7 / ADR-0006: the XML
 * declaration and `<!DOCTYPE ...>` (including any internal subset `[ ... ]`) stay outside the
 * anchored fragment region. The prefix is preserved as one opaque string; the XML Layer never
 * parses, re-indents or rewrites it. No PSI, no XML parser and no regular-entity decoding appears
 * here: the split only carves the regions the platform fragment formatter is allowed to touch.
 *
 * The root/prolog carving itself is delegated to the shared [MapperEnvelope] parse point
 * (issue #35, ADR-0021); this type keeps only the XML Layer's anchor policy: the root must be a
 * paired, case-sensitive `<mapper>` open tag with a matching close tag.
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
        // Historical anchor policy: the XML Layer recognizes the lowercase `<mapper>` open tag and
        // a case-sensitive close tag. The shared envelope reports the root name verbatim; this
        // regex only re-checks the close tag spelling the way the previous scanner did.
        private val CLOSE_TAG = Regex("</mapper\\s*>")

        /**
         * Splits [text] into the regions above. Returns `null` when the document does not expose
         * a well-formed `<mapper> ... </mapper>` region the XML Layer can anchor on; the caller
         * then keeps the original text unchanged (fail-safe, no partial write).
         */
        fun parse(text: String): MapperDocument? {
            val envelope = MapperEnvelope.parse(text) as? MapperEnvelope.Present ?: return null
            if (envelope.rootName != "mapper" || envelope.selfClosing || envelope.closeStart == null) return null

            val closeTag = text.substring(envelope.closeStart, envelope.closeEnd!!)
            if (CLOSE_TAG.matchAtCompat(closeTag, 0) == null) return null

            return MapperDocument(
                prolog = envelope.prolog(text),
                openTag = envelope.openTag(text),
                body = envelope.body(text),
                closeTag = closeTag,
                trailing = envelope.trailing(text),
            )
        }
    }
}
