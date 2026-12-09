package io.github.shuora.mybatissqlformatter.settings

import io.github.shuora.mybatissqlformatter.style.SqlCodeStyle

/**
 * Narrow, IDE-free source of the SQL dialect mappings configured for the file being formatted. The
 * boundary implementation reads `SQL Dialects` settings reflectively behind this interface; pure
 * JUnit tests inject a fake, so the resolution priority chain stays testable without a Project.
 */
interface SqlDialectMappingSource {

    /** Display name of the explicit per-file SQL dialect mapping, or `null` when unset. */
    fun perFileDialectName(): String?

    /** Display name inherited from a configured parent directory mapping, or `null` when unset. */
    fun ancestorDialectName(): String?

    /** Display name of the configured project default SQL dialect, or `null` when unset. */
    fun projectDefaultDialectName(): String?
}

/**
 * Dialect resolution priority (issue #15): explicit per-file mapping → ancestor directory mapping →
 * project default dialect → [SqlCodeStyle.DEFAULT_DIALECT]. Blank names count as unset.
 *
 * The resolution happens in the real Mapper file context: the detached temporary SQL document has no
 * `VirtualFile`, so it cannot be attached to a per-file mapping (notes/06-sql.md); the resolved name
 * is snapshotted on [SqlCodeStyle.dialect] and passed to the SQL Layer.
 */
object SqlDialectResolver {

    const val RESOLVED_GENERIC: String = SqlCodeStyle.DEFAULT_DIALECT

    fun resolve(source: SqlDialectMappingSource): String {
        source.perFileDialectName()?.takeIf { it.isNotBlank() }?.let { return it }
        source.ancestorDialectName()?.takeIf { it.isNotBlank() }?.let { return it }
        source.projectDefaultDialectName()?.takeIf { it.isNotBlank() }?.let { return it }
        return RESOLVED_GENERIC
    }
}
