package io.github.shuora.mybatissqlformatter.recording

/**
 * Recording-pipeline line ending choice. The pipeline normalizes the recorded mapper to one EOL so a
 * CRLF source is recorded as CRLF and an LF source as LF; mixed line endings are never emitted.
 */
enum class RecordingEol(val marker: String) {
    LF("\n"),
    CRLF("\r\n"),
}

/**
 * Test-side recording options that the immutable [io.github.shuora.mybatissqlformatter.style.XmlCodeStyle]
 * snapshot does not carry yet: whether the XML indent unit is a tab, and the recorded EOL.
 *
 * The indent width itself is read from the XML style snapshot (`indentSize`), not duplicated here.
 */
data class RecordingStyle(
    /** `true` when the XML indent unit is a tab; `false` means spaces of [XmlCodeStyle.indentSize]. */
    val useTab: Boolean = false,

    /** Line ending the recorded mapper text must use. */
    val eol: RecordingEol = RecordingEol.LF,
)
