package io.github.shuora.mybatissqlformatter.settings

import io.github.shuora.mybatissqlformatter.style.CommaPosition
import io.github.shuora.mybatissqlformatter.style.KeywordCase
import io.github.shuora.mybatissqlformatter.style.SqlCodeStyle
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Pure JUnit4 mapping tests for issue #15 (SQL settings follow): the raw SQL Code Style integers
 * read at the platform boundary are mapped into the immutable [SqlCodeStyle] snapshot by an IDE-free
 * mapper. Missing or unreadable settings degrade to the snapshot defaults; no platform type appears
 * here (ADR-0004).
 */
class SqlSettingsSnapshotMapperTest {

    @Test
    fun `null raw settings map to the default snapshot`() {
        val snapshot = SqlSettingsSnapshotMapper.map(null, null, SqlCodeStyle.DEFAULT_DIALECT)

        assertEquals(SqlCodeStyle.DEFAULT_DIALECT, snapshot.dialect)
        assertEquals(KeywordCase.UNCHANGED, snapshot.keywordCase)
        assertEquals(CommaPosition.UNSPECIFIED, snapshot.commaPosition)
    }

    @Test
    fun `keyword case raw 1 maps to lower and raw 2 maps to upper`() {
        assertEquals(KeywordCase.LOWER, SqlSettingsSnapshotMapper.mapKeywordCase(1))
        assertEquals(KeywordCase.UPPER, SqlSettingsSnapshotMapper.mapKeywordCase(2))
    }

    @Test
    fun `unknown keyword case raw value degrades to unchanged`() {
        assertEquals(KeywordCase.UNCHANGED, SqlSettingsSnapshotMapper.mapKeywordCase(0))
        assertEquals(KeywordCase.UNCHANGED, SqlSettingsSnapshotMapper.mapKeywordCase(7))
        assertEquals(KeywordCase.UNCHANGED, SqlSettingsSnapshotMapper.mapKeywordCase(null))
    }

    @Test
    fun `comma position raw 1 maps to before and raw 2 maps to after`() {
        assertEquals(CommaPosition.BEFORE, SqlSettingsSnapshotMapper.mapCommaPosition(1))
        assertEquals(CommaPosition.AFTER, SqlSettingsSnapshotMapper.mapCommaPosition(2))
    }

    @Test
    fun `unknown comma position raw value degrades to unspecified`() {
        assertEquals(CommaPosition.UNSPECIFIED, SqlSettingsSnapshotMapper.mapCommaPosition(0))
        assertEquals(CommaPosition.UNSPECIFIED, SqlSettingsSnapshotMapper.mapCommaPosition(4))
        assertEquals(CommaPosition.UNSPECIFIED, SqlSettingsSnapshotMapper.mapCommaPosition(null))
    }

    @Test
    fun `resolved dialect name is carried through and blank falls back to generic`() {
        assertEquals("MySQL", SqlSettingsSnapshotMapper.map(2, 2, "MySQL").dialect)
        assertEquals(SqlCodeStyle.DEFAULT_DIALECT, SqlSettingsSnapshotMapper.map(2, 2, "   ").dialect)
        assertEquals(SqlCodeStyle.DEFAULT_DIALECT, SqlSettingsSnapshotMapper.map(2, 2, "").dialect)
    }

    @Test
    fun `mapping combines keyword case, comma position and dialect`() {
        val snapshot = SqlSettingsSnapshotMapper.map(2, 1, "PostgreSQL")

        assertEquals(KeywordCase.UPPER, snapshot.keywordCase)
        assertEquals(CommaPosition.BEFORE, snapshot.commaPosition)
        assertEquals("PostgreSQL", snapshot.dialect)
    }

    @Test
    fun `a positive sql indent unit is carried through`() {
        assertEquals(2, SqlSettingsSnapshotMapper.map(null, null, "MySQL", indentSizeRaw = 2).indentSize)
        assertEquals(4, SqlSettingsSnapshotMapper.map(null, null, "MySQL", indentSizeRaw = 4).indentSize)
    }

    @Test
    fun `a missing or non-positive sql indent unit degrades to the sentinel`() {
        assertEquals(SqlCodeStyle.DEFAULT_INDENT_SIZE, SqlSettingsSnapshotMapper.map(null, null, "MySQL").indentSize)
        assertEquals(SqlCodeStyle.DEFAULT_INDENT_SIZE, SqlSettingsSnapshotMapper.map(null, null, "MySQL", indentSizeRaw = 0).indentSize)
        assertEquals(SqlCodeStyle.DEFAULT_INDENT_SIZE, SqlSettingsSnapshotMapper.map(null, null, "MySQL", indentSizeRaw = -2).indentSize)
    }
}
