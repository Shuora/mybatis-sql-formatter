package io.github.shuora.mybatissqlformatter.dynamic

/**
 * Whether a boundary tag is split into SQL islands by this release, or kept deferred.
 *
 * [SUPPORTED] tags are recognized by [DynamicStatementSplitter]: their open / close / self-close
 * tags become [BoundaryTagPart]s and the SQL fragments between them are reformatted one island at a
 * time. [DEFERRED] tags are recognized for conservative diagnosis, but any statement body carrying
 * one is left completely untouched (the baseline failure-safe behavior); splitting their islands
 * belongs to the follow-up ticket named in [DynamicTagDescriptor.followUp].
 */
enum class DynamicSupport {
    SUPPORTED,
    DEFERRED,
}

/**
 * One registered boundary tag: its name, runtime [family], [support] state and follow-up note.
 *
 * @property tagName lowercase tag name as it appears in the source, e.g. `foreach`.
 * @property family runtime semantic group; drives future family-specific boundary layout.
 * @property support whether the #17 pipeline claims this tag in this release.
 * @property followUp follow-up ticket / extension note for a [DynamicSupport.DEFERRED] tag;
 *   human-readable and diagnostic only, never parsed back.
 */
data class DynamicTagDescriptor(
    val tagName: String,
    val family: DynamicTagFamily,
    val support: DynamicSupport,
    val followUp: String,
) {
    val supported: Boolean get() = support == DynamicSupport.SUPPORTED
}

/**
 * Table-driven registry of MyBatis dynamic boundary tags (issue #17).
 *
 * The splitter, the eligibility gate and the tests all read tag semantics from this one map; no
 * tag name is hard-coded in the island pipeline.
 *
 * ## Extension points — adding a new tag family (also recorded in `notes/17-dynamic-core.md`)
 *
 *  1. **Registry (this file).** Add a [DynamicTagFamily] constant for the new runtime group, then
 *     register one [DynamicTagDescriptor] per tag name here with its [DynamicSupport] and follow-up
 *     ticket. A deferred entry makes any statement carrying the tag skip the SQL Layer untouched;
 *     flipping it to [DynamicSupport.SUPPORTED] claims the tag for the splitter.
 *  2. **Splitter semantics ([DynamicStatementSplitter]).** If the new family owns sub-structure the
 *     current open / close / self-close model does not capture (e.g. `<include>` has no children,
 *     `<selectKey>` carries a nested statement, `<trim>` computes prefix/suffix), add the part kind
 *     and its scan rule here. Tags that behave like a plain container need no splitter change.
 *  3. **Assembler / island ownership ([DynamicStatementFormatter] and `PureSqlStatementFormatter`).**
 *     If the family changes how an island is extracted, indented or backfilled (e.g. a nested
 *     statement formatted as its own SQL island), add the layout / ownership rule there, then move
 *     the tag's fixture out of the deferred ids in `WholeFileCombinationTest` /
 *     `WholeFileCombinationPlatformTest` and add a pure-JUnit case plus a golden case.
 */
object DynamicTagRegistry {

    val byTagName: Map<String, DynamicTagDescriptor> = buildMap {
        fun register(name: String, family: DynamicTagFamily, support: DynamicSupport, followUp: String) {
            put(name.lowercase(), DynamicTagDescriptor(name.lowercase(), family, support, followUp))
        }

        // Landed in #17: conditional wrapper, container and loop.
        register(
            "if",
            DynamicTagFamily.CONDITIONAL,
            DynamicSupport.SUPPORTED,
            "landed in #17: the <if> body is one SQL island; the test attribute stays byte-identical.",
        )
        register(
            "where",
            DynamicTagFamily.CONTAINER,
            DynamicSupport.SUPPORTED,
            "landed in #17: the formatter never strips a leading AND/OR; the conjunction token stays anchored.",
        )
        register(
            "foreach",
            DynamicTagFamily.LOOP,
            DynamicSupport.SUPPORTED,
            "landed in #17: collection/item/index/separator/open/close attributes stay byte-identical; " +
                "the separator lives only in an attribute value and never reaches the SQL engine.",
        )

        // Landed in #18: <set> / <trim> container islands; commas and override attribute bytes
        // stay anchored the same way the #17 <where> AND/OR conjunction does.
        register(
            "set",
            DynamicTagFamily.CONTAINER,
            DynamicSupport.SUPPORTED,
            "landed in #18: the <set> body is one SQL island; leading / trailing commas stay anchored in " +
                "place; the formatter never emulates MyBatis runtime comma stripping.",
        )
        register(
            "trim",
            DynamicTagFamily.CONTAINER,
            DynamicSupport.SUPPORTED,
            "landed in #18: prefix / suffix / prefixOverrides / suffixOverrides attribute values stay " +
                "byte-identical; the trim wrapper does not compute its runtime prefix / suffix.",
        )

        // Landed in #18: mutually exclusive branch group; <choose> groups branches and carries
        // no SQL island of its own.
        register(
            "choose",
            DynamicTagFamily.BRANCH,
            DynamicSupport.SUPPORTED,
            "landed in #18: <choose> groups <when>/<otherwise> branches and owns no SQL island itself; " +
                "whitespace between <choose> and the first branch produces no empty island line.",
        )
        register(
            "when",
            DynamicTagFamily.BRANCH,
            DynamicSupport.SUPPORTED,
            "landed in #18: <when> keeps its test attribute byte-identical; the branch body is one SQL island.",
        )
        register(
            "otherwise",
            DynamicTagFamily.BRANCH,
            DynamicSupport.SUPPORTED,
            "landed in #18: the <otherwise> fallback body is one SQL island; an empty self-closing or empty " +
                "paired tag is kept verbatim and is neither expanded nor collapsed.",
        )

        // #21: <include> stays an opaque reference — tag, <property> children and every attribute
        // value are kept verbatim; the referenced <sql> fragment is neither resolved nor inlined.
        register(
            "include",
            DynamicTagFamily.OPAQUE,
            DynamicSupport.SUPPORTED,
            "landed in #21: <include> and its <property> children are opaque parts; no SQL fragment is inlined and no referenced <sql> is resolved.",
        )
        // <bind> remains deferred: when claimed it reuses the same OPAQUE_TAG part model as <include>;
        // its OGNL value must never be rewritten as SQL.
        register(
            "bind",
            DynamicTagFamily.OPAQUE,
            DynamicSupport.DEFERRED,
            "follow-up: <bind> opaque binding; reuse the #21 OPAQUE_TAG part model; the OGNL value must not be rewritten as SQL.",
        )

        // Landed in #24: <selectKey> SQL-bearing element; its interior is an independent nested
        // statement with its own islands and failure-safe abort.
        register(
            "selectKey",
            DynamicTagFamily.SQL_BEARING,
            DynamicSupport.SUPPORTED,
            "landed in #24: the <selectKey> interior is an independent SQL statement island; " +
                "order / keyProperty / keyColumn / resultType / statementType / databaseId attributes " +
                "stay byte-identical; a nested tag the pipeline does not claim aborts the whole " +
                "statement (fail-safe).",
        )
    }

    /** Registry entry for [tagName], case-insensitive; `null` when the markup is not a MyBatis tag. */
    fun descriptorOf(tagName: String): DynamicTagDescriptor? = byTagName[tagName.lowercase()]
}
