package io.github.shuora.mybatissqlformatter.style

/**
 * Immutable, IDE-free snapshot of the SQL code style inputs: SQL settings values plus the
 * resolved dialect name. Built at the platform boundary; the pure formatter must not resolve the
 * dialect or read SQL Code Style settings itself.
 *
 * When the Database plugin (SQL support) is absent, the boundary passes [DEFAULT_DIALECT] and the
 * SQL Layer degrades to pass-through; production code must not link against `com.intellij.database`.
 */
data class SqlCodeStyle(
    /** Resolved SQL dialect name; `Generic` when the project has no dialect configured. */
    val dialect: String = DEFAULT_DIALECT,
) {
    companion object {
        const val DEFAULT_DIALECT: String = "Generic"
    }
}
