package io.github.shuora.mybatissqlformatter.spike

import com.intellij.openapi.util.TextRange
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import com.intellij.psi.codeStyle.CodeStyleSettings
import com.intellij.psi.formatter.FormatterUtil
import com.intellij.psi.impl.source.codeStyle.PostFormatProcessor

/**
 * Probe A: registered on the `com.intellij.postFormatProcessor` extension point.
 *
 * A post-format processor is invoked only after the platform formatting pipeline has built a
 * formatting model for the file. If a `LanguageFormattingRestriction` refuses formatting for
 * the file, the pipeline stops before this point and the probe must never fire.
 */
class PostFormatProcessorProbe : PostFormatProcessor {

    override fun processElement(source: PsiElement, settings: CodeStyleSettings): PsiElement {
        record("processElement", source.containingFile)
        return source
    }

    override fun processText(file: PsiFile, range: TextRange, settings: CodeStyleSettings): TextRange {
        record("processText", file)
        return range
    }

    private fun record(phase: String, file: PsiFile?) {
        SpikeObservations.add(
            ProbeObservation(
                probe = PROBE,
                phase = phase,
                actionId = null,
                actionClass = null,
                fileName = file?.name,
                fileType = file?.fileType?.name,
                language = SpikeFileInfo.language(file),
                rootTag = SpikeFileInfo.rootTag(file),
                hasSelection = null,
                selectionLength = null,
                explicitReformat = FormatterUtil.isFormatterCalledExplicitly(),
            ),
        )
    }

    companion object {
        const val PROBE = "PostFormatProcessor"
    }
}
