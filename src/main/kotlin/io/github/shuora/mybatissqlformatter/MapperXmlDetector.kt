package io.github.shuora.mybatissqlformatter

import io.github.shuora.mybatissqlformatter.xml.MapperEnvelope

/**
 * Pure, IDE-free classifier deciding whether plain file text is a MyBatis Mapper XML
 * (issue #9, `docs/adr/0005-mapper-xml-detection.md`).
 *
 * Per ADR-0004 this object never touches Project, PSI, VFS or `CodeStyleSettings`: the entry
 * adapter resolves a `PsiFile` / `VirtualFile` to plain text before calling [isMapperXml].
 *
 * Recognition rule
 * ----------------
 * The result is `true` only when **both** hold:
 *
 *  1. The root element is `<mapper>` (the first element after the XML prolog, comments,
 *     processing instructions and the DOCTYPE declaration). The root/prolog scan itself lives in
 *     the shared [MapperEnvelope] parse point (issue #35, ADR-0021), together with the XML anchor
 *     and the selection body region.
 *  2. At least one strong MyBatis evidence is present:
 *      - **Mapper DOCTYPE**: the DOCTYPE public identifier `-//mybatis.org//DTD Mapper 3.0//EN`
 *        or the mapper DTD name `mybatis-3-mapper.dtd` (case-insensitive). The MyBatis
 *        configuration DTD (`mybatis-3-config.dtd`) and the generator DTD do not count.
 *      - **Namespace**: the root `<mapper>` carries a non-blank `namespace` attribute.
 *
 * A `<mapper>` root with neither namespace nor mapper DOCTYPE is a pseudo mapper and returns
 * `false`. A mapper DOCTYPE or a `namespace` attribute attached to any other root element does
 * not count.
 *
 * Tolerance: blank text, non-XML text and malformed XML return `false`; recognition never throws.
 *
 * The decision is content-authoritative: the entry adapter applies its own file-type / extension
 * fast pre-filter before reading the text, but that hint never reaches this classifier, and a file
 * name can neither upgrade a content-negative result to `true` nor downgrade a content-positive one.
 */
object MapperXmlDetector {

    private val doctypeRegex = Regex("""<!DOCTYPE\b[^>]*>""", RegexOption.IGNORE_CASE)
    private val mapperPublicIdRegex = Regex(
        "-//mybatis\\.org//DTD\\s+Mapper\\s+3\\.0//EN",
        RegexOption.IGNORE_CASE,
    )
    private val mapperDtdNameRegex = Regex("mybatis-3-mapper\\.dtd", RegexOption.IGNORE_CASE)

    /**
     * Returns `true` if [text] is recognized as a MyBatis Mapper XML.
     *
     * @param text raw file text as read by the caller; must not be a PSI-derived fragment.
     */
    fun isMapperXml(text: String): Boolean {
        try {
            if (text.isBlank()) return false

            val doctypeMatch = doctypeRegex.find(text)
            val hasMapperDoctype = doctypeMatch != null && (
                mapperPublicIdRegex.containsMatchIn(doctypeMatch.value) ||
                    mapperDtdNameRegex.containsMatchIn(doctypeMatch.value)
                )

            val envelope = MapperEnvelope.parse(text) as? MapperEnvelope.Present ?: return false
            if (envelope.rootName != "mapper") return false

            val namespace = envelope.attribute("namespace")?.trim().orEmpty()
            return hasMapperDoctype || namespace.isNotEmpty()
        } catch (_: Exception) {
            return false
        }
    }
}
