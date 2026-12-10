package io.github.shuora.mybatissqlformatter.recording

import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFile

/**
 * Reflective bridge to `com.intellij.sql.dialects.SqlDialectMappings`, copied for the recording
 * baseline from the existing dialect golden platform test. No `com.intellij.database` import appears
 * in production code; the reflection lives only in the platform test source.
 *
 * Per-file dialect mapping exists because the detached recording `.sql` document has no VirtualFile
 * and otherwise inherits the project default dialect.
 */
internal class RecordingDialectMappingBridge(private val project: Project) {

    private val mappingsClass = Class.forName("com.intellij.sql.dialects.SqlDialectMappings")
    private val mappings = mappingsClass.getMethod("getInstance", Project::class.java).invoke(null, project)
    private val langClass = Class.forName("com.intellij.sql.dialects.SqlLanguageDialect")
    private val setMappingMethod = mappingsClass.getMethod("setMapping", VirtualFile::class.java, Any::class.java)
    private val available: List<Any?> =
        mappingsClass.getMethod("getAvailableValues").invoke(mappings) as List<Any?>
    private val previousDefault: Any? = mappingsClass.getMethod("getConfiguredDefaultSqlDialect").invoke(null)

    fun setMapping(file: VirtualFile, fragment: String): Boolean {
        val found = available.firstOrNull { matches(it, fragment) } ?: return false
        setMappingMethod.invoke(mappings, file, found)
        return true
    }

    fun clearMapping(file: VirtualFile) {
        try {
            setMappingMethod.invoke(mappings, file, null)
        } catch (_: Throwable) {
            // Best-effort cleanup; the restored default in [restore] is the real rollback.
        }
    }

    fun restore() {
        try {
            mappingsClass.getMethod("setDefaultSqlDialect", langClass).invoke(null, previousDefault)
        } catch (_: Throwable) {
            // Default dialect rollback is best-effort in the headless test runtime.
        }
    }

    private fun matches(dialect: Any?, fragment: String): Boolean {
        val name = displayName(dialect).orEmpty()
        return name.contains(fragment, ignoreCase = true) ||
            dialect?.javaClass?.simpleName?.contains(fragment, ignoreCase = true) == true
    }

    private fun displayName(dialect: Any?): String? = try {
        val databaseDialect = dialect?.javaClass?.getMethod("getDatabaseDialect")?.invoke(dialect)
        databaseDialect?.javaClass?.getMethod("getDisplayName")?.invoke(databaseDialect) as? String
    } catch (_: Throwable) {
        null
    }
}
