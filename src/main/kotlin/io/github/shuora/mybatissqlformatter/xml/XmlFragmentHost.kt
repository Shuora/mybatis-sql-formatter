package io.github.shuora.mybatissqlformatter.xml

/**
 * Boundary seam that isolates the platform XML formatter from the IDE-free formatter seam
 * (ADR-0004 §2, ADR-0009 §"XML Layer boundary").
 *
 * The pure [io.github.shuora.mybatissqlformatter.MapperXmlFormatter] never references a Project,
 * PSI file, `CodeStyleSettings` or the platform formatter itself. The platform-backed
 * implementation lives at the entry boundary and adapts [TempXmlFragmentFormatter]; pure JUnit
 * tests inject a recording or scripted implementation so the XML Layer composition (prolog
 * preservation, token-anchored backfill, reassembly, fail-safe degradation) is testable without
 * the platform lifecycle.
 */
fun interface XmlFragmentHost {

    /**
     * Formats one balanced, well-formed Mapper XML fragment (the region between the root
     * `<mapper>` open tag and its close tag) under the current `Code Style | XML` settings.
     *
     * @return the formatted inner fragment text, or `null` when platform XML formatting is
     *   unavailable or failed. A `null` result means the caller keeps the original fragment
     *   unchanged; there is no partial-write path (ADR-0006 §5).
     */
    fun formatFragment(fragment: String): String?
}
