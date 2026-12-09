package io.github.shuora.mybatissqlformatter.xml

import com.intellij.lang.xml.XMLLanguage
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.TextRange
import com.intellij.psi.PsiFileFactory
import com.intellij.psi.PsiWhiteSpace
import com.intellij.psi.codeStyle.CodeStyleManager
import com.intellij.psi.xml.XmlComment
import com.intellij.psi.xml.XmlFile
import com.intellij.psi.xml.XmlTag

/**
 * Reformatting of a MyBatis Mapper XML fragment through a synthetic, non-`<mapper>` root
 * XML document, delegating tag indentation, attribute wrapping and inter-element blank
 * lines to the platform XML formatter under `Settings | Editor | Code Style | XML`.
 *
 * Rationale (see `docs/adr/0002-two-layer-formatting.md` and spike research
 * `docs/research/spike-temp-xml.md`): wrapping the fragment in a root tag other than
 * `<mapper>` keeps MBC / MybatisX mapper recognition from engaging, while the platform
 * XML formatter does not depend on the root tag name, so the formatted fragment matches
 * what the same formatter produces inside a real Mapper XML.
 *
 * Threading and preconditions
 * --------------------------
 * * The caller must invoke [format] inside a write command action (`WriteCommandAction`
 *   or a `CommandProcessor` command), which implies a write action.
 *   `CodeStyleManager.reformat` opens a POM/PSI transaction: the platform rejects PSI
 *   changes made outside a command even inside a plain write action (verified by the
 *   spike stack trace: `IncorrectOperationException: Must not change PSI outside
 *   command or undo-transparent action`). [format] acquires neither a command nor a
 *   write action itself; a `ReformatCode` post-processor and `ReformatCodeProcessor`
 *   already run inside such a command.
 * * [project] must be an open, alive project. The synthetic document is an in-memory PSI
 *   file created with [PsiFileFactory]; it is never written to disk and has no virtual
 *   file. Code style is resolved from the project's current `CodeStyleSettings` at call
 *   time (no caching across format runs).
 * * [fragment] must be a balanced, well-formed XML fragment (one or more top-level tags,
 *   comments, CDATA sections, interspersed whitespace). Unresolved XML entities are left
 *   as-is by the XML parser; this utility does not escape or decode entities.
 * * The formatter may restructure whitespace and wrap attributes; it must not rewrite
 *   text content, attribute values, OGNL expressions or CDATA bodies.
 *
 * Prolog / DOCTYPE contract (issue #7, `docs/research/spike-entities-cdata-doctype.md`)
 * ------------------------------------------------------------------------------------
 * The XML declaration and `<!DOCTYPE ...>` (including any internal subset `[ ... ]`)
 * belong to the source document's prolog. They are **never** passed to this utility and
 * **never** enter the token-anchored backfill region: the extraction step keeps them as
 * an opaque prefix, and backfill replaces only the anchored fragment region. The spike
 * verified that running the platform XML formatter over a whole real Mapper reformats the
 * whitespace inside an internal DTD subset (the declarations themselves survive, but
 * subset indentation does not stay byte-identical); keeping the prolog out of the
 * synthetic document is what preserves source DOCTYPE bytes. [format] rejects a fragment
 * that carries a DOCTYPE or XML declaration rather than wrapping it, so a future
 * extraction leak fails loudly instead of silently reformatting the prolog.
 *
 * Round-trip invariants verified by the issue #7 headless spike (IC 2026.2.6):
 * * Predefined and numeric character references (`&lt;` `&gt;` `&amp;` `&quot;` `&apos;`
 *   `&#10;` `&#x41;`) reach the synthetic PSI document and the backfilled fragment as
 *   raw source text: no entity is decoded into its character, and none is double-escaped
 *   (e.g. `&amp;lt;` is not produced from `&lt;`).
 * * A CDATA section's boundaries and body survive character-for-character, including `<`,
 *   `>`, `&`, line breaks and a `]]` sequence next to the `]]>` boundary; text inside
 *   CDATA is not treated as an entity reference.
 * * If the platform side ever rewrote a protected span (decoded an entity, altered a
 *   CDATA body), [TokenAnchoredBackfill] reports `PROTECTED_SPAN_MISMATCH` and keeps the
 *   original fragment untouched; this utility never returns a half-rewritten fragment.
 *
 * Offsets in [Result.parts] are offsets inside [Result.innerText] (string offsets of the
 * formatted synthetic document), because a detached PSI file exposes no stable document
 * offsets. Backfill must anchor on the ordered sequence of top-level elements (tag name
 * + ordinal), never on line numbers or character offsets; see the research document.
 */
object TempXmlFragmentFormatter {

    /** Root tag used for the synthetic document. Deliberately not `mapper`. */
    const val TEMP_ROOT_TAG: String = "root"

    private val DOCTYPE_DECLARATION = Regex("<!DOCTYPE", RegexOption.IGNORE_CASE)
    private val XML_DECLARATION = Regex("<\\?xml(\\s|\\?>|$)", RegexOption.IGNORE_CASE)

    /** A formatted top-level unit of the fragment, together with its leading whitespace. */
    sealed interface FormattedPart {
        /** Formatted source slice (leading indentation + element/comment) as it appears in [Result.innerText]. */
        val formattedText: String

        /** [formattedText]'s offset inside [Result.innerText]. */
        val rangeInInner: TextRange
    }

    /** A top-level XML tag, formatted. */
    data class TagPart(
        val tagName: String,
        override val formattedText: String,
        override val rangeInInner: TextRange,
    ) : FormattedPart

    /** A top-level XML comment, formatted. */
    data class CommentPart(
        override val formattedText: String,
        override val rangeInInner: TextRange,
    ) : FormattedPart

    /** Any other top-level content (text, CDATA, processing instruction) not classified as tag or comment. */
    data class OtherPart(
        override val formattedText: String,
        override val rangeInInner: TextRange,
    ) : FormattedPart

    /** Result of reformatting one fragment through the synthetic document. */
    data class Result(
        /** Full formatted synthetic document, for diagnostics only. */
        val documentText: String,

        /** Formatted region between the synthetic root's open and close tags, excluding the root tags themselves. */
        val innerText: String,

        /** [innerText]'s range inside [documentText]. */
        val innerRangeInDocument: TextRange,

        /** Top-level formatted units, in document order. Backfill maps them back by ordinal + tag name. */
        val parts: List<FormattedPart>,

        /** Name of the synthetic root tag. */
        val rootTagName: String,

        /** `true` when the synthetic root carries a `namespace` attribute (it never does). */
        val rootHasNamespace: Boolean,

        /** `Language` ID of the synthetic document (expected `XML`). */
        val languageId: String,
    )

    /**
     * Wraps [fragment] in a synthetic `<root>` document, reformats it with the platform
     * XML formatter, and returns the formatted inner region plus structured top-level parts.
     *
     * @param project open project; supplies the current `CodeStyleSettings`.
     * @param fragment raw fragment XML as extracted from the source Mapper XML. Must not
     *   carry a DOCTYPE declaration or XML declaration; the prolog is preserved outside
     *   the anchored region (see the class-level prolog contract).
     * @param rootTag root tag name for the synthetic document; must not be `mapper`.
     */
    fun format(
        project: Project,
        fragment: String,
        rootTag: String = TEMP_ROOT_TAG,
    ): Result {
        require(rootTag.matches(Regex("[A-Za-z_][A-Za-z0-9_.-]*"))) { "illegal root tag: '$rootTag'" }
        require(rootTag != "mapper") { "synthetic root must not be <mapper>" }
        require(!DOCTYPE_DECLARATION.containsMatchIn(fragment)) {
            "DOCTYPE declarations are not part of a format fragment: keep the prolog and internal DTD " +
                "subset outside the anchored region; see docs/research/spike-entities-cdata-doctype.md"
        }
        require(!XML_DECLARATION.containsMatchIn(fragment)) {
            "The XML declaration is not part of a format fragment: keep the prolog outside the anchored region"
        }

        val document = "<$rootTag>\n$fragment\n</$rootTag>"
        val file = PsiFileFactory.getInstance(project)
            .createFileFromText("mybatis-fragment.xml", XMLLanguage.INSTANCE, document) as XmlFile

        CodeStyleManager.getInstance(project).reformat(file)

        return extract(file, rootTag)
    }

    private fun extract(file: XmlFile, rootTag: String): Result {
        val text = file.text
        val openMatch = Regex("<" + Regex.escape(rootTag) + "(?=[\\s>])").find(text)
            ?: error("synthetic root <$rootTag> not found in temp document")
        val openEnd = text.indexOf('>', openMatch.range.last) + 1
        val closeStart = text.lastIndexOf("</$rootTag")
        check(closeStart > openEnd) { "synthetic close tag </$rootTag> not found" }
        val inner = text.substring(openEnd, closeStart)

        val root = file.rootTag
        val parts = mutableListOf<FormattedPart>()
        if (root != null) {
            val children = root.children.toList()
            var i = 0
            var cursor = 0
            while (i < children.size) {
                val child = children[i]
                if (child is PsiWhiteSpace) {
                    i++
                    continue
                }
                val prefix = buildString {
                    var j = i - 1
                    while (j >= 0 && children[j] is PsiWhiteSpace) {
                        insert(0, children[j].text)
                        j--
                    }
                }
                val partText = prefix + child.text
                val range = TextRange(cursor, cursor + partText.length)
                cursor += partText.length
                parts += when (child) {
                    is XmlTag -> TagPart(child.name, partText, range)
                    is XmlComment -> CommentPart(partText, range)
                    else -> OtherPart(partText, range)
                }
                i++
            }
        }

        return Result(
            documentText = text,
            innerText = inner,
            innerRangeInDocument = TextRange(openEnd, closeStart),
            parts = parts,
            rootTagName = rootTag,
            rootHasNamespace = root?.getAttribute("namespace") != null,
            languageId = file.language.id,
        )
    }
}
