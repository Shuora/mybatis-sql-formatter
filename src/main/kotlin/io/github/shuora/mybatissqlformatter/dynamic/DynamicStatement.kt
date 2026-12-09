package io.github.shuora.mybatissqlformatter.dynamic

/**
 * One segment of a statement body alternated between SQL islands and boundary tags (issue #17).
 *
 * The splitter ([DynamicStatementSplitter]) works on plain text, with no PSI and no Project: each
 * part keeps the exact source slice it came from, and the assembler ([DynamicStatementFormatter])
 * owns only line breaks and indentation around parts. Token text — SQL words, placeholders,
 * literals, tag names and attribute values — is anchored back onto the original by the SQL Layer's
 * token-anchored backfill; this layer never rewrites it.
 */
sealed interface DynamicPart {

    /** Exact source slice this part was carved from. */
    val source: String
}

/** A run of SQL text between boundary tags; it is sent to the SQL engine as one island. */
data class SqlIslandPart(
    override val source: String,

    /** XML nesting level of this island: 0 at statement-body level, one deeper per enclosing tag. */
    val depth: Int,
) : DynamicPart

/**
 * One boundary tag, kept byte-for-byte (tag name, every attribute name and value) and laid out on
 * its own line by the assembler. Tag whitespace follows XML nesting rules, never SQL rules.
 */
data class BoundaryTagPart(
    override val source: String,
    val descriptor: DynamicTagDescriptor,
    val kind: TagKind,

    /** XML nesting level at which this tag sits; 0 at statement-body level. */
    val depth: Int,
) : DynamicPart

/** Open tag, close tag or self-closing tag of a boundary element. */
enum class TagKind {
    OPEN,
    CLOSE,
    SELF_CLOSE,
}

/**
 * An opaque structure carved by the splitter and copied byte-for-byte by the assembler: a registered
 * opaque reference element and its children ([OpaqueKind.OPAQUE_TAG], issue #21 `<include>` /
 * `<property>`) or a CDATA section ([OpaqueKind.CDATA], issue #23). Its interior is never sent to
 * the SQL engine and never reformatted; only the exact source slice is laid out at [depth], like a
 * boundary tag. XML comments are still rejected upstream and do not produce an [OpaquePart].
 */
data class OpaquePart(
    override val source: String,
    val kind: OpaqueKind,

    /** XML nesting level at which this slice sits; 0 at statement-body level. */
    val depth: Int,
) : DynamicPart

enum class OpaqueKind {
    CDATA,
    XML_COMMENT,

    /** Registered opaque reference element (`<include>` and its `<property>` children, issue #21). */
    OPAQUE_TAG,
}

/** Outcome of splitting one statement body. */
sealed interface SplitResult {

    /** Body split into [parts]; every boundary tag in it is [DynamicSupport.SUPPORTED]. */
    data class Parts(val parts: List<DynamicPart>) : SplitResult

    /** Body must stay completely untouched; [reason] and [detail] are diagnostic only. */
    data class Rejected(
        val reason: RejectReason,
        val detail: String,
    ) : SplitResult
}

/** Why a statement body is deferred to the follow-up ticket, or rejected as malformed. */
enum class RejectReason {
    /** Body carries a tag this release defers (or an unregistered tag name). */
    DEFERRED_TAG,

    /** Body carries an XML comment (comment preservation, #22). */
    XML_COMMENT,

    /** Tag nesting is unbalanced / mismatched, or the markup cannot be parsed conservatively. */
    MALFORMED,
}
