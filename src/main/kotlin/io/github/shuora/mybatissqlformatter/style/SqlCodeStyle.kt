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
) {
    companion object {
        const val DEFAULT_DIALECT: String = "Generic"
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
