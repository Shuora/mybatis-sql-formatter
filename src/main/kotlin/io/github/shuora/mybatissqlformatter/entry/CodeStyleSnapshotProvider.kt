package io.github.shuora.mybatissqlformatter.entry

import com.intellij.ide.highlighter.XmlFileType
import com.intellij.lang.Language
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.codeStyle.CodeStyleSettings
import com.intellij.psi.codeStyle.CodeStyleSettingsManager
import io.github.shuora.mybatissqlformatter.settings.SqlDialectResolver
import io.github.shuora.mybatissqlformatter.settings.SqlSettingsSnapshotMapper
import io.github.shuora.mybatissqlformatter.style.SqlCodeStyle
import io.github.shuora.mybatissqlformatter.style.XmlCodeStyle

/**
 * Boundary layer between the platform world and the IDE-free formatting seam (ADR-0004 §2): copies
 * the Code Style values the pure formatter reads out of the current project `CodeStyleSettings`
 * into immutable [XmlCodeStyle] / [SqlCodeStyle] snapshots. The pure formatter itself never reads
 * `CodeStyleSettings`, a Project, PSI or a service.
 *
 * Snapshots are rebuilt on every formatting run; nothing is cached across runs, so a Code Style or
 * SQL Dialect change is picked up by the next ReformatCode immediately (ADR-0002, issue #15).
 * The optional [VirtualFile] is the real Mapper file: SQL Dialects per-file and ancestor-directory
 * mappings are resolved against it, because the detached temporary SQL document has no VirtualFile.
 */
interface CodeStyleSnapshotProvider {
    fun snapshots(project: Project?, file: VirtualFile?): BoundarySnapshots
}

/** Immutable pair of style snapshots handed to the pure formatter for one formatting run. */
data class BoundarySnapshots(val xml: XmlCodeStyle, val sql: SqlCodeStyle)

/** Language ID of the SQL language as registered by the platform SQL plugin. */
private const val SQL_LANGUAGE_ID: String = "SQL"

object DefaultCodeStyleSnapshotProvider : CodeStyleSnapshotProvider {

    // Indent unit of Code Style | SQL (issue #55). It is a language-level value on the common
    // settings, not an SQL-specific option, so it stays readable even when the SQL plugin exposes
    // no SqlCodeStyleSettings; an unreadable language or option degrades to null.
    private fun readSqlIndentSize(settings: CodeStyleSettings?): Int? {
        if (settings == null) return null
        return try {
            val language = Language.findLanguageByID(SQL_LANGUAGE_ID) ?: return null
            settings.getCommonSettings(language)?.indentOptions?.INDENT_SIZE?.takeIf { it > 0 }
        } catch (_: Throwable) {
            null
        }
    }

    override fun snapshots(project: Project?, file: VirtualFile?): BoundarySnapshots {
        val settings = project?.let { CodeStyleSettingsManager.getInstance(it).currentSettings }

        val defaults = XmlCodeStyle()
        val indentSize = settings
            ?.getIndentSize(XmlFileType.INSTANCE)
            ?.takeIf { it >= 0 }
            ?: defaults.indentSize
        val tabSize = settings
            ?.getTabSize(XmlFileType.INSTANCE)
            ?.takeIf { it >= 0 }
            ?: defaults.tabSize
        val useTab = settings?.useTabCharacter(XmlFileType.INSTANCE) ?: defaults.useTab

        // SQL settings and dialect are read live on this run. On a platform without SQL support both
        // degrade to snapshot defaults; the SQL Layer then passes the mapper through untouched
        // (ADR-0004 §4, notes/14-sql-layer.md). Production code must not link com.intellij.database.
        val rawSql = ReflectiveSqlSettings.read(project)
        val dialect = SqlDialectResolver.resolve(ProjectSqlDialectMappingSource(project, file))

        // The FROM / JOIN grid moves by the indent unit the user configured for SQL, so that unit is
        // read here and carried in the snapshot; the pure formatter never touches CodeStyleSettings.
        val sqlIndentSize = readSqlIndentSize(settings)

        return BoundarySnapshots(
            xml = XmlCodeStyle(indentSize = indentSize, useTab = useTab, tabSize = tabSize),
            sql = SqlSettingsSnapshotMapper.map(
                keywordCaseRaw = rawSql.keywordCase,
                commaPositionRaw = rawSql.commaPosition,
                dialect = dialect,
                indentSizeRaw = sqlIndentSize,
            ),
        )
    }
}
