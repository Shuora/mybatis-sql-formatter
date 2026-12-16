package io.github.shuora.mybatissqlformatter.settings

import io.github.shuora.mybatissqlformatter.style.CommaPosition
import io.github.shuora.mybatissqlformatter.style.KeywordCase
import io.github.shuora.mybatissqlformatter.style.SqlCodeStyle

/**
 * IDE-free mapping from the raw SQL Code Style integers (read reflectively at the platform boundary)
 * to the immutable [SqlCodeStyle] snapshot. Missing or unreadable settings degrade to the snapshot
 * defaults instead of throwing; the mapper holds no Project, PSI or `CodeStyleSettings` reference.
 *
 * Raw constants mirror `com.intellij.sql.formatter.settings.SqlCodeStyleConst` (read reflectively;
 * production code never links that class): keyword case `1 = lower`, `2 = upper`; SELECT list comma
 * `1 = before element`, `2 = after element`. Other values, and `null`, map to the conservative
 * default so an unknown platform value can never relax a formatting rule.
 */
object SqlSettingsSnapshotMapper {

    const val KEYWORD_CASE_LOWER: Int = 1
    const val KEYWORD_CASE_UPPER: Int = 2

    const val COMMA_POSITION_BEFORE: Int = 1
    const val COMMA_POSITION_AFTER: Int = 2

    fun mapKeywordCase(raw: Int?): KeywordCase = when (raw) {
        KEYWORD_CASE_LOWER -> KeywordCase.LOWER
        KEYWORD_CASE_UPPER -> KeywordCase.UPPER
        else -> KeywordCase.UNCHANGED
    }

    fun mapCommaPosition(raw: Int?): CommaPosition = when (raw) {
        COMMA_POSITION_BEFORE -> CommaPosition.BEFORE
        COMMA_POSITION_AFTER -> CommaPosition.AFTER
        else -> CommaPosition.UNSPECIFIED
    }

    /**
     * Builds the snapshot; a blank dialect name is normalized to [SqlCodeStyle.DEFAULT_DIALECT].
     * A missing or non-positive SQL indent unit degrades to [SqlCodeStyle.DEFAULT_INDENT_SIZE],
     * which the SQL Layer reads as "fall back to the XML unit": a zero-width unit would collapse
     * every level of the statement onto one column.
     */
    fun map(
        keywordCaseRaw: Int?,
        commaPositionRaw: Int?,
        dialect: String,
        indentSizeRaw: Int? = null,
    ): SqlCodeStyle =
        SqlCodeStyle(
            dialect = dialect.takeIf { it.isNotBlank() } ?: SqlCodeStyle.DEFAULT_DIALECT,
            keywordCase = mapKeywordCase(keywordCaseRaw),
            commaPosition = mapCommaPosition(commaPositionRaw),
            indentSize = indentSizeRaw?.takeIf { it > 0 } ?: SqlCodeStyle.DEFAULT_INDENT_SIZE,
        )
}
