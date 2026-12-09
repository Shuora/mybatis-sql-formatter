package io.github.shuora.mybatissqlformatter.dynamic

/**
 * Semantic family of a MyBatis dynamic boundary tag (issue #17, `docs/adr/0016-dynamic-statement-islands.md`).
 *
 * Families describe what the tag means at runtime, so later tickets can attach their own boundary
 * semantics without touching the island splitter or the SQL island pipeline. The formatter never
 * emulates runtime behavior: in particular `<where>` / `<set>` strip a leading `AND`/`OR` or a
 * leading comma only inside MyBatis itself; this formatter keeps every conjunction and punctuation
 * token anchored in place (see [DynamicTagRegistry] entries and ADR-0016 §"Conjunction protection").
 */
enum class DynamicTagFamily(
    /** Human-readable family description, used in rejection diagnostics and notes only. */
    val description: String,
) {
    /** `<if test="...">`: conditional wrapper around one SQL fragment. */
    CONDITIONAL("Conditional wrapper (<if>)"),

    /** `<where>` / `<set>` / `<trim>`: container wrapping a list of conditional fragments. */
    CONTAINER("Container (<where>/<set>/<trim>)"),

    /** `<choose>` / `<when>` / `<otherwise>`: mutually exclusive branch group. */
    BRANCH("Branch group (<choose>/<when>/<otherwise>)"),

    /** `<foreach>`: loop over a collection, rendering an open / separator / close wrapper. */
    LOOP("Loop (<foreach>)"),

    /** `<include>` / `<bind>`: opaque reference or binding; no SQL island owned here. */
    OPAQUE("Opaque reference (<include>/<bind>)"),

    /** `<selectKey>`: nested element that carries its own SQL statement (ticket #24). */
    SQL_BEARING("Nested SQL-bearing element (<selectKey>)"),
}
