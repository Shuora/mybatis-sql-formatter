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
     * Right margin in columns, resolved at the boundary (issue #58, ADR-0025 §7). The statement
     * layout normaliser folds a join line that would cross it. Kept as a snapshot field so the pure
     * formatter never reads `CodeStyleSettings`; [DEFAULT_MARGIN] is the conservative fallback used
     * when the platform value is unreadable.
     */
    val margin: Int = DEFAULT_MARGIN,
) {
    companion object {
        const val DEFAULT_DIALECT: String = "Generic"

        /** Fallback right margin when the platform value cannot be read. */
        const val DEFAULT_MARGIN: Int = 120
    }
}

/** Keyword casing rule copied from the SQL Code Style settings; [UNCHANGED] when unset or unreadable. */
enum class KeywordCase {
    UPPER,
    LOWER,
    UNCHANGED,
}

/** Comma placement rule copied from the SQL Code Style settings; [UNSPECIFIED] when unset or unreadable. */
enum class CommaPosition {
    /** Comma before the select list element (`element,\n, next` → leading comma style). */
    BEFORE,

    /** Comma after the previous select list element (trailing comma style). */
    AFTER,

    UNSPECIFIED,
}
