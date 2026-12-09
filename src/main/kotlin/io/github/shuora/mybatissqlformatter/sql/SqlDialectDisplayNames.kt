package io.github.shuora.mybatissqlformatter.sql

import com.intellij.psi.PsiFile
import io.github.shuora.mybatissqlformatter.style.SqlCodeStyle

/**
 * Reflective extraction of a SQL dialect display name, shared by the detached-document formatter and
 * the boundary dialect-mapping source. Every missing class, changed signature or unreadable value
 * degrades to `null` / [SqlCodeStyle.DEFAULT_DIALECT] instead of throwing; production code never
 * imports a `com.intellij.database` type (issue #6, notes/06-sql.md).
 */
internal object SqlDialectDisplayNames {

    const val GENERIC: String = SqlCodeStyle.DEFAULT_DIALECT

    /** Display name of a `SqlLanguageDialect` reflective instance, or `null` when unreadable. */
    fun displayNameOfDialect(dialect: Any?): String? {
        return try {
            val databaseDialect = dialect?.javaClass?.getMethod("getDatabaseDialect")?.invoke(dialect)
            val name = databaseDialect?.javaClass?.getMethod("getDisplayName")?.invoke(databaseDialect) as? String
            name?.takeIf { it.isNotBlank() }
        } catch (_: Throwable) {
            null
        }
    }

    /** Display name resolved from a SQL PSI file; [GENERIC] when the file or dialect is unreadable. */
    fun displayNameOfFile(file: PsiFile?): String {
        return try {
            file ?: return GENERIC
            val sqlFileClass = Class.forName("com.intellij.sql.psi.SqlFile")
            if (!sqlFileClass.isInstance(file)) return GENERIC
            val dialect = sqlFileClass.getMethod("getSqlLanguage").invoke(file) ?: return GENERIC
            displayNameOfDialect(dialect) ?: GENERIC
        } catch (_: Throwable) {
            GENERIC
        }
    }
}
