package io.github.shuora.mybatissqlformatter.entry

import com.intellij.openapi.project.Project
import com.intellij.psi.codeStyle.CodeStyleSettingsManager
import io.github.shuora.mybatissqlformatter.sql.TempSqlDocumentFormatter

/**
 * Boundary reader for the raw SQL Code Style integers (issue #15). The SQL settings class and its
 * fields are accessed reflectively by string name: production code compiles against the Community
 * Platform, which ships no Database Tools plugin, and must never import `com.intellij.database.*`.
 *
 * Missing SQL support, an absent settings class, or any unreadable field degrades to `null` raw
 * values; [io.github.shuora.mybatissqlformatter.settings.SqlSettingsSnapshotMapper] then applies the
 * conservative snapshot default. The reader never throws.
 */
internal object ReflectiveSqlSettings {

    /** Raw SQL Code Style values; `null` means "unset / unreadable", not a configured zero. */
    data class Raw(val keywordCase: Int?, val commaPosition: Int?)

    private const val SQL_SETTINGS_CLASS = "com.intellij.sql.formatter.settings.SqlCodeStyleSettings"
    private const val FIELD_KEYWORD_CASE = "KEYWORD_CASE"
    private const val FIELD_COMMA_POSITION = "SELECT_EL_COMMA"

    fun read(project: Project?): Raw {
        if (project == null || !TempSqlDocumentFormatter.isSqlSupportPresent()) return Raw(null, null)
        return try {
            val settingsClass = Class.forName(SQL_SETTINGS_CLASS)
            val base = CodeStyleSettingsManager.getInstance(project).currentSettings
            val custom = base.javaClass
                .getMethod("getCustomSettings", Class::class.java)
                .invoke(base, settingsClass)

            Raw(
                keywordCase = readInt(custom, FIELD_KEYWORD_CASE),
                commaPosition = readInt(custom, FIELD_COMMA_POSITION),
            )
        } catch (_: Throwable) {
            Raw(null, null)
        }
    }

    private fun readInt(target: Any?, fieldName: String): Int? = try {
        target?.javaClass?.getField(fieldName)?.getInt(target)
    } catch (_: Throwable) {
        null
    }
}
