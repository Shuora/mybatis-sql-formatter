package io.github.shuora.mybatissqlformatter.spike

import com.intellij.psi.PsiFile
import com.intellij.psi.xml.XmlFile

/**
 * Immutable snapshot of one probe observation, captured as evidence for issue #4
 * ("Spike：MBC No formatter 下的 ReformatCode 入口").
 *
 * Everything under `spike/` is test-only. Nothing in `src/main` may reference it.
 */
data class ProbeObservation(
    val probe: String,
    val phase: String,
    val actionId: String?,
    val actionClass: String?,
    val fileName: String?,
    val fileType: String?,
    val language: String?,
    val rootTag: String?,
    val hasSelection: Boolean?,
    val selectionLength: Int?,
    val explicitReformat: Boolean?,
) {
    fun toLogLine(): String =
        "SPIKE-OBSERVATION($probe/$phase) " + listOfNotNull(
            actionId?.let { "actionId=$it" },
            actionClass?.let { "actionClass=$it" },
            fileName?.let { "file=$it" },
            fileType?.let { "fileType=$it" },
            language?.let { "language=$it" },
            rootTag?.let { "rootTag=$it" },
            hasSelection?.let { "selection=$it" },
            selectionLength?.let { "selectionLength=$it" },
            explicitReformat?.let { "explicit=$it" },
        ).joinToString(" ")
}

/**
 * Process-wide mutable record store. Tests run single-threaded; the synchronization is a
 * guard against the formatter running callbacks on a different thread than the test thread.
 */
object SpikeObservations {
    private val records = mutableListOf<ProbeObservation>()

    @Synchronized
    fun reset() {
        records.clear()
    }

    @Synchronized
    fun add(record: ProbeObservation) {
        records.add(record)
        println(record.toLogLine())
    }

    @Synchronized
    fun snapshot(): List<ProbeObservation> = records.toList()

    @Synchronized
    fun count(probe: String, phase: String? = null): Int =
        records.count { it.probe == probe && (phase == null || it.phase == phase) }
}

internal object SpikeFileInfo {
    fun rootTag(file: PsiFile?): String? = (file as? XmlFile)?.rootTag?.name

    fun language(file: PsiFile?): String? = file?.language?.displayName
}
