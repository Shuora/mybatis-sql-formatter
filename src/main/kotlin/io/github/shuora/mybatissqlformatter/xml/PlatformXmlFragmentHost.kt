package io.github.shuora.mybatissqlformatter.xml

import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Computable
import io.github.shuora.mybatissqlformatter.failure.FailureCategory
import io.github.shuora.mybatissqlformatter.failure.FailureDescriptions
import io.github.shuora.mybatissqlformatter.failure.FailureSink

/**
 * Boundary adapter implementing [XmlFragmentHost] over [TempXmlFragmentFormatter]: the platform
 * XML formatter runs on a detached synthetic `<root>` document (spike #5, ADR-0002), so the
 * Mapper's own `<mapper>` recognition and any DTD-driven behavior stay out of scope.
 *
 * Threading and transaction preconditions (spike #5 §4.1): `CodeStyleManager.reformat` opens a
 * PSI transaction and the platform rejects PSI changes outside a command; the adapter therefore
 * runs the temporary formatting inside a [WriteCommandAction]. The synthetic file has no
 * VirtualFile and no Document, so this command creates no undo entry on the real Mapper Document;
 * the document-level replacement and its single undo unit are owned by `FormatSession` (issue
 * #12, ADR-0008).
 *
 * Failure contract: any `Throwable` (missing project, PSI creation failure, reformat failure)
 * degrades to `null`. The XML Layer then keeps the original fragment unchanged; the adapter never
 * returns a half-reformatted fragment and never throws across the seam.
 */
class PlatformXmlFragmentHost(
    private val project: Project?,
    private val failureSink: FailureSink = FailureSink.NONE,
) : XmlFragmentHost {

    // Issue #73: one reused detached XML PSI per host instance (one ReformatCode run); the session
    // drops and recreates the file on invalidation or failure.
    private val session: TempXmlFragmentSession? = project?.let { TempXmlFragmentSession(it) }

    override fun formatFragment(fragment: String): String? {
        val project = project ?: return null
        val session = session ?: return null
        return try {
            WriteCommandAction.runWriteCommandAction(project, Computable {
                session.format(fragment).innerText
            })
        } catch (t: Throwable) {
            // The adapter still degrades to `null` (the XML Layer keeps the original fragment);
            // the throwable detail is recorded here because the `null` return alone would lose it.
            failureSink.onFailure(FailureCategory.XML_FRAGMENT_FAILED, FailureDescriptions.describe(t))
            null
        }
    }
}
