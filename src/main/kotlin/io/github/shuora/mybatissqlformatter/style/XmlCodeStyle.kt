package io.github.shuora.mybatissqlformatter.style

/**
 * Immutable, IDE-free snapshot of the XML code style values the formatter reads.
 *
 * Built at the platform boundary from the current `CodeStyleSettings` (Code Style | XML) and
 * passed into the pure formatter; the formatter itself never reads `CodeStyleSettings` or a
 * Project. Fields are added as later formatting tickets need them, and each keeps a default so
 * snapshot construction stays explicit and backward compatible.
 *
 * The snapshot is rebuilt on every formatting run, so a change to any of these values is picked up
 * by the next ReformatCode immediately; nothing is cached across runs (ADR-0018, ADR-0023 §3).
 */
data class XmlCodeStyle(
    /** Indent size in spaces, copied from Code Style | XML → Indent. */
    val indentSize: Int = 4,

    /** `true` when Code Style | XML → Use tab character is enabled; the indent unit is a tab. */
    val useTab: Boolean = false,

    /** Tab size copied from Code Style | XML → Tab size; carried for snapshot fidelity. */
    val tabSize: Int = 4,
) {
    /**
     * One XML indent unit as output bytes: a single tab when [useTab] is enabled, otherwise
     * [indentSize] spaces. The SQL Layer appends this unit to the parent element's indentation to
     * derive the Base Column (ADR-0023 §3); the shift copies this unit verbatim for every line of
     * the reformatted SQL segment, it does not recompute per-line indentation.
     */
    fun indentUnit(): String =
        if (useTab) "\t" else " ".repeat(indentSize.coerceAtLeast(0))
}
