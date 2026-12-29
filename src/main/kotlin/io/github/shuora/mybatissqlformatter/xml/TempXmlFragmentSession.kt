package io.github.shuora.mybatissqlformatter.xml

import com.intellij.lang.xml.XMLLanguage
import com.intellij.openapi.project.Project
import com.intellij.psi.PsiDocumentManager
import com.intellij.psi.PsiFileFactory
import com.intellij.psi.codeStyle.CodeStyleManager
import com.intellij.psi.xml.XmlFile
import io.github.shuora.mybatissqlformatter.progress.FormatPerfTracer

/**
 * Instance-scoped detached XML formatting session (issue #73), mirroring the SQL Layer's
 * `TempSqlDocumentSession`: one synthetic `<root>` PSI file is reused across calls by swapping
 * its view document text and committing PSI before each reformat, instead of creating a new PSI
 * file per call.
 *
 * Lifecycle and failure contract:
 *  * No static or cross-run state. The session dies with its owner ([PlatformXmlFragmentHost],
 *    created per ReformatCode run); the reused file and its view document are never shared
 *    between runs.
 *  * A cached file that is invalid, has no view document, fails the document swap or whose
 *    previous reformat threw is dropped and a fresh file is created. The failure contract stays
 *    with the caller (the host turns a throwable into `null`; the XML Layer keeps the original
 *    fragment), so a reused session never returns a half-formatted or cross-contaminated fragment.
 */
internal class TempXmlFragmentSession(private val project: Project) {

    private var cachedFile: XmlFile? = null

    fun format(
        fragment: String,
        rootTag: String = TempXmlFragmentFormatter.TEMP_ROOT_TAG,
    ): TempXmlFragmentFormatter.Result {
        TempXmlFragmentFormatter.validate(fragment, rootTag)
        val document = "<$rootTag>\n$fragment\n</$rootTag>"
        val file = obtainOrCreateFile(document)
        try {
            FormatPerfTracer.measure("XML_REFORMAT") {
                CodeStyleManager.getInstance(project).reformat(file)
            }
        } catch (t: Throwable) {
            cachedFile = null
            throw t
        }
        return TempXmlFragmentFormatter.extract(file, rootTag)
    }

    private fun obtainOrCreateFile(document: String): XmlFile {
        val cached = cachedFile
        if (cached != null && cached.isValid) {
            val viewDocument = cached.viewProvider.document
            if (viewDocument != null) {
                val reused = try {
                    val manager = PsiDocumentManager.getInstance(project)
                    manager.doPostponedOperationsAndUnblockDocument(viewDocument)
                    viewDocument.setText(document)
                    manager.commitDocument(viewDocument)
                    cached.isValid
                } catch (_: Throwable) {
                    false
                }
                if (reused) return cached
            }
        }
        cachedFile = null
        val fresh = FormatPerfTracer.measure("XML_PSI_CREATE") {
            PsiFileFactory.getInstance(project)
                .createFileFromText("mybatis-fragment.xml", XMLLanguage.INSTANCE, document) as XmlFile
        }
        cachedFile = fresh
        return fresh
    }
}