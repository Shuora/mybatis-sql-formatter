package io.github.shuora.mybatissqlformatter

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
 *     processing instructions and the DOCTYPE declaration).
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
 * [fileName] is a boundary-layer hint only: the decision is content-authoritative. A file name
 * can neither upgrade a content-negative result to `true` nor downgrade a content-positive one;
 * the entry adapter may use the extension as a fast pre-filter before reading the text.
 */
object MapperXmlDetector {

    private val doctypeRegex = Regex("""<!DOCTYPE\b[^>]*>""", RegexOption.IGNORE_CASE)
    private val mapperPublicIdRegex = Regex(
        "-//mybatis\\.org//DTD\\s+Mapper\\s+3\\.0//EN",
        RegexOption.IGNORE_CASE,
    )
    private val mapperDtdNameRegex = Regex("mybatis-3-mapper\\.dtd", RegexOption.IGNORE_CASE)
    private val rootTagRegex = Regex("""<\s*([A-Za-z_][A-Za-z0-9_.-]*)""")

    /**
     * Returns `true` if [text] is recognized as a MyBatis Mapper XML.
     *
     * @param text raw file text as read by the caller; must not be a PSI-derived fragment.
     * @param fileName optional file name, retained for the boundary layer; does not flip the
     *   content-based decision.
     */
    fun isMapperXml(text: String, fileName: String? = null): Boolean {
        try {
            if (text.isBlank()) return false

            val doctypeMatch = doctypeRegex.find(text)
            val hasMapperDoctype = doctypeMatch != null && (
                mapperPublicIdRegex.containsMatchIn(doctypeMatch.value) ||
                    mapperDtdNameRegex.containsMatchIn(doctypeMatch.value)
                )

            val root = parseRootTag(text) ?: return false
            if (root.name != "mapper") return false

            val namespace = root.namespace?.trim().orEmpty()
            return hasMapperDoctype || namespace.isNotEmpty()
        } catch (_: Exception) {
            return false
        }
    }

    private data class RootTag(val name: String, val namespace: String?)

    private fun parseRootTag(text: String): RootTag? {
        val i = skipPrologAndMarkup(text, 0)
        if (i >= text.length || text[i] != '<') return null
        if (i + 1 < text.length && text[i + 1] == '/') return null

        val match = rootTagRegex.matchAt(text, i) ?: return null
        val name = match.groupValues[1]
        val bodyStart = match.range.last + 1
        val close = text.indexOf('>', bodyStart)
        if (close < 0) return null
        if (text.substring(bodyStart, close).indexOf('<') >= 0) return null

        val body = text.substring(bodyStart, close)
        return RootTag(name, attributeValue(body, "namespace"))
    }

    private fun skipPrologAndMarkup(text: String, from: Int): Int {
        var i = from
        while (i < text.length) {
            when {
                text[i].isWhitespace() -> i++
                text.startsWith("<?", i) -> {
                    val end = text.indexOf("?>", i)
                    if (end < 0) return text.length
                    i = end + 2
                }
                text.startsWith("<!--", i) -> {
                    val end = text.indexOf("-->", i)
                    if (end < 0) return text.length
                    i = end + 3
                }
                text.startsWith("<!DOCTYPE", i, ignoreCase = true) -> {
                    val match = doctypeRegex.matchAt(text, i) ?: return text.length
                    i = match.range.last + 1
                }
                else -> return i
            }
        }
        return i
    }

    private fun attributeValue(tagBody: String, attributeName: String): String? {
        val regex = Regex(
            """\b""" + Regex.escape(attributeName) + """\s*=\s*("[^"]*"|'[^']*'|[^\s>]+)""",
        )
        val match = regex.find(tagBody) ?: return null
        val raw = match.groupValues[1]
        return when {
            raw.length >= 2 && (raw[0] == '"' || raw[0] == '\'') -> raw.substring(1, raw.length - 1)
            else -> raw
        }
    }
}
