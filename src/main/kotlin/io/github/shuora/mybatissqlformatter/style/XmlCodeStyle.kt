package io.github.shuora.mybatissqlformatter.style

/**
 * Immutable, IDE-free snapshot of the XML code style values the formatter reads.
 *
 * Built at the platform boundary from the current `CodeStyleSettings` (Code Style | XML) and
 * passed into the pure formatter; the formatter itself never reads `CodeStyleSettings` or a
 * Project. Fields are added as later formatting tickets need them, and each keeps a default so
 * snapshot construction stays explicit and backward compatible.
 */
data class XmlCodeStyle(
    /** Indent size in spaces, copied from Code Style | XML. */
    val indentSize: Int = 4,
)
