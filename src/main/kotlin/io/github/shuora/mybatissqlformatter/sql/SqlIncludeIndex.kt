package io.github.shuora.mybatissqlformatter.sql

import io.github.shuora.mybatissqlformatter.xml.XmlTagScan

/**
 * Include fragments (ADR-0026): literal `refid` → body of the unique `<sql id="...">` element in
 * the same Mapper text. Duplicate ids, blank bodies and bodies that are not pure SQL text
 * (containing markup `<`: boundary tags / XML comments / CDATA / nested `<include>` / `<property>`)
 * stay unresolved so the `<include>` remains an opaque leaf marker.
 */
internal class SqlIncludeIndex(private val bodies: Map<String, List<String?>>) {

    fun fragmentFor(refid: String): String? {
        val candidates = bodies[refid] ?: return null
        if (candidates.size != 1) return null
        return candidates[0]
    }

    companion object {
        val EMPTY = SqlIncludeIndex(emptyMap())
        private val ID_ATTRIBUTE = Regex("""\bid\s*=\s*"([^"]*)"""")

        fun scan(xmlText: String): SqlIncludeIndex {
            val text = if (xmlText.contains("\r\n")) xmlText.replace("\r\n", "\n") else xmlText
            val bodies = LinkedHashMap<String, MutableList<String?>>()
            var from = 0
            while (true) {
                val open = text.indexOf("<sql", from)
                if (open < 0) break
                val afterName = open + 4
                if (afterName < text.length && (text[afterName].isLetterOrDigit() || text[afterName] == '_' || text[afterName] == '-')) {
                    from = afterName
                    continue
                }
                val tag = XmlTagScan.openTagAt(text, open)
                if (tag == null || !tag.name.equals("sql", ignoreCase = true) || tag.selfClosing) {
                    from = open + 1
                    continue
                }
                val close = text.indexOf("</sql", tag.endExclusive)
                if (close < 0) break
                val body = text.substring(tag.endExclusive, close)
                val id = ID_ATTRIBUTE.find(text.substring(open, tag.endExclusive))?.groupValues?.get(1)
                if (id != null) {
                    val pure = body.isNotBlank() && !body.contains('<')
                    bodies.getOrPut(id) { mutableListOf() } += (if (pure) body else null)
                }
                from = close + 5
            }
            return SqlIncludeIndex(bodies)
        }
    }
}