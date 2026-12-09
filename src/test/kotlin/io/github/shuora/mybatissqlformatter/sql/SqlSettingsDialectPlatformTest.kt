package io.github.shuora.mybatissqlformatter.sql

import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Computable
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.codeStyle.CodeStyleManager
import com.intellij.psi.codeStyle.CodeStyleSettingsManager
import io.github.shuora.mybatissqlformatter.MapperXmlFormatter
import io.github.shuora.mybatissqlformatter.entry.DefaultCodeStyleSnapshotProvider
import io.github.shuora.mybatissqlformatter.platform.MybatisPlatformTestBase
import io.github.shuora.mybatissqlformatter.style.CommaPosition
import io.github.shuora.mybatissqlformatter.style.KeywordCase
import io.github.shuora.mybatissqlformatter.style.SqlCodeStyle
import io.github.shuora.mybatissqlformatter.style.XmlCodeStyle

/**
 * Platform integration tests for issue #15 (SQL settings and dialect follow-through).
 *
 * Split by platform, matching #6/#14:
 *  * On the default IC platform (no Database Tools plugin), the boundary snapshot degrades to the
 *    defaults — Generic dialect, unchanged keyword case, unspecified comma position — without
 *    throwing, and the production SQL Layer keeps the mapper byte-for-byte untouched.
 *  * On IU (Database Tools present), flipping `KEYWORD_CASE` / `SELECT_EL_COMMA` changes the next
 *    format run's output and matches Reformat Code on a direct `.sql` file under the same style; the
 *    live settings are mapped onto the [SqlCodeStyle] snapshot; the project default dialect is
 *    reflected in the snapshot and in the detached-document formatting; a per-file mapping overrides
 *    the project default; an unconfigured project resolves to Generic.
 *
 * Every platform test extends [MybatisPlatformTestBase] (notes/06-sql.md); methods follow the JUnit3
 * `test*` naming the platform TestCase runner discovers.
 */
class SqlSettingsDialectPlatformTest : MybatisPlatformTestBase() {

    private val xmlStyle = XmlCodeStyle()

    // --- Missing SQL support (runs on the default IC platform; must be green) -------------------

    fun testMissingSqlSupportSnapshotUsesDefaultsAndMapperUntouched() {
        if (TempSqlDocumentFormatter.isSqlSupportPresent()) return

        myFixture.configureByText("UserMapper.xml", MAPPER_WITH_SELECT)
        val mapperFile = myFixture.file.virtualFile
        val snapshots = DefaultCodeStyleSnapshotProvider.snapshots(project, mapperFile)

        org.junit.Assert.assertEquals(SqlCodeStyle.DEFAULT_DIALECT, snapshots.sql.dialect)
        org.junit.Assert.assertEquals(KeywordCase.UNCHANGED, snapshots.sql.keywordCase)
        org.junit.Assert.assertEquals(CommaPosition.UNSPECIFIED, snapshots.sql.commaPosition)

        val output = runInWriteCommand {
            MapperXmlFormatter(PureSqlStatementFormatter(TempSqlSqlIslandEngine(project)))
                .format(MAPPER_WITH_SELECT, xmlStyle, snapshots.sql)
        }

        org.junit.Assert.assertEquals(
            "without SQL support the mapper must pass through untouched, no exception",
            MAPPER_WITH_SELECT,
            output,
        )
    }

    // --- Live SQL Code Style follow-through (runs on IU; skipped on IC) ------------------------

    fun testKeywordCaseAndCommaPositionFlipChangesOutputAndMatchesDirectSql() {
        if (!sqlPresent()) return
        myFixture.configureByText("UserMapper.xml", MAPPER_WITH_SELECT)
        val mapperFile = myFixture.file.virtualFile

        val settingsBridge = SqlCodeStyleBridge(project)
        try {
            // Upper keywords, trailing comma, one select item per line to expose comma placement.
            settingsBridge.setKeywordCase(CASE_TO_UPPER)
            settingsBridge.setCommaPosition(EL_COMMA_LAST)
            settingsBridge.setKeepItemsInLine(1)

            val snapshotUpper = DefaultCodeStyleSnapshotProvider.snapshots(project, mapperFile).sql
            org.junit.Assert.assertEquals(KeywordCase.UPPER, snapshotUpper.keywordCase)
            org.junit.Assert.assertEquals(CommaPosition.AFTER, snapshotUpper.commaPosition)

            val referenceUpper = reformatDirectSql(MULTI_COLUMN_SQL)
            val bodyUpper = formatBody(MULTI_COLUMN_SQL, snapshotUpper)
            assertInteriorEqual("upper-comma-last", referenceUpper, bodyUpper)

            val secondUpper = formatBody(MULTI_COLUMN_SQL, snapshotUpper)
            org.junit.Assert.assertEquals("second format run must be byte-for-byte stable", bodyUpper, secondUpper)

            // Lower keywords, leading comma.
            settingsBridge.setKeywordCase(CASE_TO_LOWER)
            settingsBridge.setCommaPosition(EL_COMMA_FIRST)

            val snapshotLower = DefaultCodeStyleSnapshotProvider.snapshots(project, mapperFile).sql
            org.junit.Assert.assertEquals(KeywordCase.LOWER, snapshotLower.keywordCase)
            org.junit.Assert.assertEquals(CommaPosition.BEFORE, snapshotLower.commaPosition)

            val referenceLower = reformatDirectSql(MULTI_COLUMN_SQL)
            val bodyLower = formatBody(MULTI_COLUMN_SQL, snapshotLower)
            assertInteriorEqual("lower-comma-first", referenceLower, bodyLower)

            org.junit.Assert.assertNotEquals(
                "keyword case / comma position flip must change the island output",
                bodyUpper.trim(),
                bodyLower.trim(),
            )
        } finally {
            settingsBridge.restore()
        }
    }

    fun testProtectedSpansSurviveKeywordCaseFlip() {
        if (!sqlPresent()) return
        myFixture.configureByText("UserMapper.xml", MAPPER_WITH_SELECT)
        val mapperFile = myFixture.file.virtualFile

        val settingsBridge = SqlCodeStyleBridge(project)
        try {
            settingsBridge.setKeywordCase(CASE_TO_UPPER)
            settingsBridge.setCommaPosition(EL_COMMA_LAST)
            settingsBridge.setKeepItemsInLine(1)

            val snapshot = DefaultCodeStyleSnapshotProvider.snapshots(project, mapperFile).sql
            val body = formatBody(PLACEHOLDER_AND_LITERAL_SQL, snapshot)

            org.junit.Assert.assertTrue("placeholder must survive verbatim", body.contains("#{id}"))
            org.junit.Assert.assertTrue("string literal must survive verbatim", body.contains("'ACTIVE'"))
        } finally {
            settingsBridge.restore()
        }
    }

    // --- Dialect follow-through (runs on IU; skipped on IC) ------------------------------------

    fun testProjectDefaultDialectReflectedInSnapshotAndMatchesDirectSqlPerDialect() {
        if (!sqlPresent()) return
        myFixture.configureByText("UserMapper.xml", MAPPER_WITH_SELECT)
        val mapperFile = myFixture.file.virtualFile

        val bridge = SqlDialectBridge(project)
        try {
            org.junit.Assert.assertTrue("MySQL dialect must be available in the test platform", bridge.setDefaultMatching("MySQL"))
            val mysqlSnapshot = DefaultCodeStyleSnapshotProvider.snapshots(project, mapperFile).sql
            assertDialectMatches("MySQL", mysqlSnapshot.dialect)
            assertInteriorEqual("mysql", reformatDirectSql(RAW_SQL), formatBody(RAW_SQL, mysqlSnapshot))

            org.junit.Assert.assertTrue(bridge.setDefaultMatching("PostgreSQL"))
            val pgSnapshot = DefaultCodeStyleSnapshotProvider.snapshots(project, mapperFile).sql
            assertDialectMatches("PostgreSQL", pgSnapshot.dialect)
            assertInteriorEqual("postgresql", reformatDirectSql(RAW_SQL), formatBody(RAW_SQL, pgSnapshot))

            org.junit.Assert.assertNotEquals(
                "changing the dialect between runs must change the snapshot",
                mysqlSnapshot.dialect,
                pgSnapshot.dialect,
            )
        } finally {
            bridge.restore()
        }
    }

    fun testPerFileMappingOverridesProjectDefaultDialect() {
        if (!sqlPresent()) return
        myFixture.configureByText("UserMapper.xml", MAPPER_WITH_SELECT)
        val mapperFile = myFixture.file.virtualFile

        val bridge = SqlDialectBridge(project)
        try {
            org.junit.Assert.assertTrue(bridge.setDefaultMatching("PostgreSQL"))
            org.junit.Assert.assertTrue(bridge.setMapping(mapperFile, "MySQL"))

            val snapshot = DefaultCodeStyleSnapshotProvider.snapshots(project, mapperFile).sql
            assertDialectMatches("MySQL", snapshot.dialect)
        } finally {
            bridge.clearMapping(mapperFile)
            bridge.restore()
        }
    }

    fun testUnconfiguredProjectResolvesGenericDialect() {
        if (!sqlPresent()) return
        myFixture.configureByText("UserMapper.xml", MAPPER_WITH_SELECT)
        val mapperFile = myFixture.file.virtualFile

        val bridge = SqlDialectBridge(project)
        try {
            bridge.clearDefault()
            val snapshot = DefaultCodeStyleSnapshotProvider.snapshots(project, mapperFile).sql
            org.junit.Assert.assertEquals(SqlCodeStyle.DEFAULT_DIALECT, snapshot.dialect)
        } finally {
            bridge.restore()
        }
    }

    // --- Helpers -------------------------------------------------------------------------------

    private fun sqlPresent(): Boolean = TempSqlDocumentFormatter.isSqlSupportPresent()

    private fun formatBody(sql: String, style: SqlCodeStyle): String = runInWriteCommand {
        PureSqlStatementFormatter(TempSqlSqlIslandEngine(project)).formatBody(sql, style)
    }

    private fun <T> runInWriteCommand(block: () -> T): T =
        WriteCommandAction.runWriteCommandAction(project, Computable(block))

    private fun reformatDirectSql(sql: String): String {
        val file = myFixture.configureByText("reference.sql", sql)
        runInWriteCommand { CodeStyleManager.getInstance(project).reformat(file) }
        return file.text
    }

    private fun assertInteriorEqual(id: String, reference: String, actual: String) {
        val ref = reference.trim()
        val act = actual.trim()
        org.junit.Assert.assertEquals(
            "[$id] SQL interior differs from direct .sql formatting\n--- reference (.sql) ---\n$ref\n--- actual ---\n$act",
            ref,
            act,
        )
    }

    private fun assertDialectMatches(expectedFragment: String, actual: String) {
        org.junit.Assert.assertTrue(
            "snapshot dialect '$actual' does not match expected fragment '$expectedFragment'",
            actual.contains(expectedFragment, ignoreCase = true),
        )
    }

    /** Reflective bridge to the SQL Code Style settings; test-only, no `com.intellij.database` import. */
    private class SqlCodeStyleBridge(private val project: Project) {
        private val settingsClass = Class.forName("com.intellij.sql.formatter.settings.SqlCodeStyleSettings")
        private val baseSettings = CodeStyleSettingsManager.getSettings(project)
        private val customSettings = baseSettings.javaClass
            .getMethod("getCustomSettings", Class::class.java)
            .invoke(baseSettings, settingsClass)

        private val keywordField = settingsClass.getField("KEYWORD_CASE")
        private val commaField = settingsClass.getField("SELECT_EL_COMMA")
        private val keepItemsField = try {
            settingsClass.getField("SELECT_KEEP_N_ITEMS_IN_LINE")
        } catch (_: Throwable) {
            null
        }

        private val previousKeyword = keywordField.getInt(customSettings)
        private val previousComma = commaField.getInt(customSettings)
        private val previousKeepItems = keepItemsField?.getInt(customSettings)

        fun setKeywordCase(value: Int) = keywordField.setInt(customSettings, value)
        fun setCommaPosition(value: Int) = commaField.setInt(customSettings, value)
        fun setKeepItemsInLine(value: Int) {
            keepItemsField?.setInt(customSettings, value)
        }

        fun restore() {
            keywordField.setInt(customSettings, previousKeyword)
            commaField.setInt(customSettings, previousComma)
            keepItemsField?.let { field -> previousKeepItems?.let { field.setInt(customSettings, it) } }
        }
    }

    /** Reflective bridge to `com.intellij.sql.dialects.SqlDialectMappings`; mirrors #6 test seam. */
    private class SqlDialectBridge(private val project: Project) {
        private val mappingsClass = Class.forName("com.intellij.sql.dialects.SqlDialectMappings")
        private val mappings = mappingsClass.getMethod("getInstance", Project::class.java).invoke(null, project)
        private val langClass = Class.forName("com.intellij.sql.dialects.SqlLanguageDialect")
        // Generic T erases to Object in the reflected `setMapping(VirtualFile, T)` signature.
        private val setMappingMethod = mappingsClass.getMethod("setMapping", VirtualFile::class.java, Any::class.java)
        private val available: List<Any?> =
            mappingsClass.getMethod("getAvailableValues").invoke(mappings) as List<Any?>
        private val previousDefault: Any? = mappingsClass.getMethod("getConfiguredDefaultSqlDialect").invoke(null)

        fun setDefaultMatching(fragment: String): Boolean {
            val found = available.firstOrNull { matches(it, fragment) } ?: return false
            mappingsClass.getMethod("setDefaultSqlDialect", langClass).invoke(null, found)
            return true
        }

        fun setMapping(file: VirtualFile, fragment: String): Boolean {
            val found = available.firstOrNull { matches(it, fragment) } ?: return false
            setMappingMethod.invoke(mappings, file, found)
            return true
        }

        fun clearMapping(file: VirtualFile) {
            try {
                setMappingMethod.invoke(mappings, file, null)
            } catch (_: Throwable) {
            }
        }

        fun clearDefault() {
            try {
                mappingsClass.getMethod("setDefaultSqlDialect", langClass).invoke(null, null)
            } catch (_: Throwable) {
            }
        }

        fun restore() {
            try {
                mappingsClass.getMethod("setDefaultSqlDialect", langClass).invoke(null, previousDefault)
            } catch (_: Throwable) {
            }
        }

        private fun matches(dialect: Any?, fragment: String): Boolean {
            val name = displayName(dialect).orEmpty()
            return name.contains(fragment, ignoreCase = true) ||
                dialect?.javaClass?.simpleName?.contains(fragment, ignoreCase = true) == true
        }

        private fun displayName(dialect: Any?): String? = try {
            val databaseDialect = dialect?.javaClass?.getMethod("getDatabaseDialect")?.invoke(dialect)
            databaseDialect?.javaClass?.getMethod("getDisplayName")?.invoke(databaseDialect) as? String
        } catch (_: Throwable) {
            null
        }
    }

    private companion object {
        const val CASE_TO_LOWER = 1
        const val CASE_TO_UPPER = 2
        const val EL_COMMA_FIRST = 1
        const val EL_COMMA_LAST = 2

        const val RAW_SQL =
            "select id, user_name, email from users where deleted = false order by id desc"

        const val MULTI_COLUMN_SQL =
            "select first_name, last_name, email, phone from customers where country = 'CN' order by last_name, first_name"

        const val PLACEHOLDER_AND_LITERAL_SQL =
            "select id, name, email from users where id = #{id} and status = 'ACTIVE' order by name, id"

        val MAPPER_WITH_SELECT = """
            <mapper namespace="com.example.UserMapper">
                <select id="selectById" resultType="com.example.User">
                    select id, name from users where id = #{id} and status = 'ACTIVE'
                </select>
            </mapper>
        """.trimIndent()
    }
}
