package io.github.shuora.mybatissqlformatter.failure

/**
 * Finite, closed set of user-reportable failure classes (issue #29, ADR-0014).
 *
 * The failure seam collapses every lower-level degradation reason (the `reason` strings carried
 * by `SqlIslandOutcome.Unavailable`, the `BackfillResult.Failure.reason` enum, host exceptions
 * and session safety-net catches) onto one of these stable categories. Dedup is keyed on the
 * pair (file key, category): the same category reported again for the same file is suppressed,
 * while a different category may surface once more.
 *
 * A category describes *where* formatting refused to apply, not the underlying throwable: the
 * one-line human explanation and the decidable detail (class + message) travel on the report,
 * the stack trace does not.
 */
sealed class FailureCategory {
    /**
     * SQL formatting cannot run at all in this environment: the SQL language / Database Tools
     * plugin is absent, or an open Project was required but missing. The SQL island is kept
     * byte-for-byte; this is an environment degradation, not a parse fault.
     */
    object SQL_UNAVAILABLE : FailureCategory()

    /**
     * The platform SQL formatter could not parse or reformat the island: PSI creation,
     * `CodeStyleManager.reformat`, or the detached write command failed. The island is kept
     * byte-for-byte.
     */
    object SQL_PARSE_FAILED : FailureCategory()

    /**
     * Token-anchored backfill refused to apply the formatted fragment (token count / kind /
     * text / protected-span mismatch), in either the SQL Layer or the XML Layer. The original
     * region — and therefore the whole Document — is kept; no slice of the formatted fragment
     * is applied.
     */
    object BACKFILL_MISMATCH : FailureCategory()

    /**
     * The Entity Guard could not tokenize the masked island or prepare its anchor spelling table
     * before the platform SQL formatter ran. The original island is kept; a sibling island is
     * still allowed to reform independently.
     */
    object ENTITY_GUARD_FAILED : FailureCategory()

    /**
     * The detached XML fragment host could not produce a formatted fragment: it threw, or it
     * returned no fragment although a host was supplied. The original mapper region is kept.
     */
    object XML_FRAGMENT_FAILED : FailureCategory()

    /**
     * The recognized Mapper document exposed no anchorable `<mapper> ... </mapper>` region
     * (malformed open tag, missing close tag, ...). The original document is kept.
     */
    object MALFORMED_DOCUMENT : FailureCategory()

    /**
     * The statement carries a deferred or unregistered dynamic tag (currently `<bind>`), so the
     * whole statement is skipped by the SQL Layer and kept byte-for-byte instead of being partially
     * carved or reformatted. This is a conservative scope degradation, not a parse or anchor fault:
     * the detail names the tag and its 1-based mapper line.
     */
    object DEFERRED_CONTENT : FailureCategory()

    /**
     * Safety-net failure caught by `FormatSession` outside the typed layer failures above: an
     * unexpected throwable escaped the plan or the deferred write. The Document is left
     * untouched; this category must never be used for a known layer degradation.
     */
    object INTERNAL_ERROR : FailureCategory()
}
