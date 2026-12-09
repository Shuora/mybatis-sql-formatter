package io.github.shuora.mybatissqlformatter.entry

import com.intellij.ide.highlighter.XmlFileType
import com.intellij.openapi.project.Project
import com.intellij.psi.codeStyle.CodeStyleSettingsManager
import io.github.shuora.mybatissqlformatter.style.SqlCodeStyle
import io.github.shuora.mybatissqlformatter.style.XmlCodeStyle

/**
 * Boundary layer between the platform world and the IDE-free formatting seam (ADR-0004 §2): copies
 * the Code Style values the pure formatter reads out of the current project `CodeStyleSettings`
 * into immutable [XmlCodeStyle] / [SqlCodeStyle] snapshots. The pure formatter itself never reads
 * `CodeStyleSettings`, a Project, PSI or a service.
 *
 * Snapshots are rebuilt on every formatting run; nothing is cached across runs, so a Code Style
 * change is picked up by the next ReformatCode immediately (ADR-0002).
 */
interface CodeStyleSnapshotProvider {
    fun snapshots(project: Project?): BoundarySnapshots
}

/** Immutable pair of style snapshots handed to the pure formatter for one formatting run. */
data class BoundarySnapshots(val xml: XmlCodeStyle, val sql: SqlCodeStyle)

object DefaultCodeStyleSnapshotProvider : CodeStyleSnapshotProvider {

    override fun snapshots(project: Project?): BoundarySnapshots {
        val settings = project?.let { CodeStyleSettingsManager.getInstance(it).currentSettings }

        val indentSize = settings
            ?.getIndentSize(XmlFileType.INSTANCE)
            ?.takeIf { it >= 0 }
            ?: XmlCodeStyle().indentSize

        // SQL dialect resolution belongs to the SQL layer and requires the Database plugin; absent
        // it, degrade to Generic and leave the SQL layer to pass through (ADR-0004 §4). Production
        // code must not link against com.intellij.database.
        return BoundarySnapshots(
            xml = XmlCodeStyle(indentSize = indentSize),
            sql = SqlCodeStyle(),
        )
    }
}
