package io.github.shuora.mybatissqlformatter.style

/**
 * Immutable, IDE-free snapshot of the SQL code style inputs: SQL settings values plus the resolved
 * dialect name. Built at the platform boundary; the pure formatter must not resolve the dialect or
 * read SQL Code Style settings itself.
 *
 * When the Database plugin (SQL support) is absent, the boundary passes [DEFAULT_DIALECT],
 * [KeywordCase.UNCHANGED] and [CommaPosition.UNSPECIFIED]; the SQL Layer degrades to pass-through,
 * and production code must not link against `com.intellij.database`.
 */
data class SqlCodeStyle(
    /** Resolved SQL dialect name; `Generic` when the project has no dialect configured. */
    val dialect: String = DEFAULT_DIALECT,

    /** Snapshot of Code Style | SQL → Keyword case, resolved at the boundary on every format run. */
    val keywordCase: KeywordCase = KeywordCase.UNCHANGED,

    /** Snapshot of Code Style | SQL → SELECT list comma position, resolved at the boundary. */
    val commaPosition: CommaPosition = CommaPosition.UNSPECIFIED,

    /**
     * Indent unit of `Code Style | SQL`, in columns, resolved at the boundary (issue #55, ADR-0025
     * §7). The statement layout normaliser derives every level of the FROM / JOIN region as
     * `Base Column + indentSize × paren depth`, so the grid moves by the unit the user configured
     * for SQL — not by the XML one. [DEFAULT_INDENT_SIZE] means "not resolvable at the boundary";
     * the SQL Layer then falls back to the XML indent unit instead of collapsing to zero.
     */
    val indentSize: Int = DEFAULT_INDENT_SIZE,
) {
    companion object {
        const val DEFAULT_DIALECT: String = "Generic"

        /** Sentinel for "the platform did not give a usable SQL indent unit". */
        const val DEFAULT_INDENT_SIZE: Int = 0
    }
}

/** Keyword casing rule copied from the SQL Code Style settings; [UNCHANGED] when unset or unreadable. */
sealed class KeywordCase {
    object UPPER : KeywordCase()
    object LOWER : KeywordCase()
    object UNCHANGED : KeywordCase()
}

/** Comma placement rule copied from the SQL Code Style settings; [UNSPECIFIED] when unset or unreadable. */
sealed class CommaPosition {
    /** Comma before the select list element (`element,\n, next` → leading comma style). */
    object BEFORE : CommaPosition()

    /** Comma after the previous select list element (trailing comma style). */
    object AFTER : CommaPosition()

    object UNSPECIFIED : CommaPosition()
}
