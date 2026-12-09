package io.github.shuora.mybatissqlformatter.entry

import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFile
import io.github.shuora.mybatissqlformatter.settings.SqlDialectMappingSource
import io.github.shuora.mybatissqlformatter.sql.SqlDialectDisplayNames

/**
 * Reflective [SqlDialectMappingSource] over the project `SQL Dialects` mappings (issue #15).
 *
 * The real Mapper [VirtualFile] is required for the per-file and ancestor-directory lookups: the
 * detached temporary SQL document has no `VirtualFile` and cannot be attached to a per-file mapping
 * (notes/06-sql.md), so the dialect must be resolved in this real-file context and snapshotted on
 * `SqlCodeStyle.dialect` before the SQL Layer formats.
 *
 * Every reflective access degrades to `null` on a missing Database plugin, a changed platform
 * signature or an unreadable value; [io.github.shuora.mybatissqlformatter.settings.SqlDialectResolver]
 * then falls through to the project default and `Generic`. The source never throws and never links a
 * `com.intellij.database` type.
 */
internal class ProjectSqlDialectMappingSource(
    private val project: Project?,
    private val file: VirtualFile?,
) : SqlDialectMappingSource {

    private val mappings: Any? = resolveMappings()

    override fun perFileDialectName(): String? =
        mappings?.let { dialectNameOf(it, "getDirectlyConfiguredMapping") }

    override fun ancestorDialectName(): String? =
        mappings?.let { dialectNameOf(it, "getConfiguredMapping") }

    override fun projectDefaultDialectName(): String? = try {
        val mappingsClass = mappingsClass() ?: return null
        val dialect = mappingsClass.getMethod("getConfiguredDefaultSqlDialect").invoke(null)
        SqlDialectDisplayNames.displayNameOfDialect(dialect)
    } catch (_: Throwable) {
        null
    }

    private fun resolveMappings(): Any? = try {
        val mappingsClass = mappingsClass() ?: return null
        if (project == null) null
        else mappingsClass.getMethod("getInstance", Project::class.java).invoke(null, project)
    } catch (_: Throwable) {
        null
    }

    private fun dialectNameOf(mappings: Any, method: String): String? {
        val virtualFile = file ?: return null
        return try {
            val dialect = mappings.javaClass.getMethod(method, VirtualFile::class.java).invoke(mappings, virtualFile)
            SqlDialectDisplayNames.displayNameOfDialect(dialect)
        } catch (_: Throwable) {
            null
        }
    }

    private fun mappingsClass(): Class<*>? = try {
        Class.forName(MAPPINGS_CLASS)
    } catch (_: Throwable) {
        null
    }

    private companion object {
        const val MAPPINGS_CLASS = "com.intellij.sql.dialects.SqlDialectMappings"
    }
}
