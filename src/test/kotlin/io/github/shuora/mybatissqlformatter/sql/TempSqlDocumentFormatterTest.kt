package io.github.shuora.mybatissqlformatter.sql

import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Computable
import com.intellij.psi.PsiFile
import com.intellij.psi.codeStyle.CodeStyleManager
import com.intellij.psi.codeStyle.CodeStyleSettingsManager
import io.github.shuora.mybatissqlformatter.platform.MybatisPlatformTestBase
import io.github.shuora.mybatissqlformatter.sql.TempSqlDocumentFormatter.Result.Available
import io.github.shuora.mybatissqlformatter.sql.TempSqlDocumentFormatter.Result.Unavailable
import org.junit.Assert
import java.nio.file.Files
import java.nio.file.Path

/**
 * Spike evidence for issue #6: formats the same raw SQL island (a) inside a real `.sql` fixture and
 * (b) through [TempSqlDocumentFormatter]'s detached in-memory `.sql` document, then compares the
 * formatted text character-for-character for Generic, MySQL and PostgreSQL dialects, and verifies
 * that keyword-case and comma-position settings are reflected in the temp document.
 *
 * The formatter comparisons require SQL support (`Language.findLanguageByID("SQL")`); on the default
 * IC platform, where the Database Tools plugin is absent, those tests return early instead of
 * failing. The missing-support behavior itself is exercised on every platform and must not throw.
 *
 * Both sides run inside a `WriteCommandAction`: `CodeStyleManager.reformat` opens a PSI transaction
 * that the platform rejects outside a command (see the XML spike research and the formatter's KDoc).
 */
class TempSqlDocumentFormatterTest : MybatisPlatformTestBase() {

    companion object {
        private const val RAW_SQL =
            "select id, user_name, email from users where deleted = false order by id desc"

        private const val MULTI_COLUMN_SQL =
            "select first_name, last_name, email, phone from customers where country = 'CN' order by last_name, first_name"

        private const val REPORT_DIR = "build/reports/spike-temp-sql"

        // SqlCodeStyleConst constants (intellij.database.sql.common.impl; accessed reflectively on IU).
        private const val CASE_TO_LOWER = 1
        private const val CASE_TO_UPPER = 2
        private const val EL_COMMA_FIRST = 1
        private const val EL_COMMA_LAST = 2
    }

    // --- Missing support: must be decidable and must not throw -----------------------------

    fun testMissingSqlSupportReportsDecidableReasonAndDoesNotThrow() {
        val present = TempSqlDocumentFormatter.isSqlSupportPresent()
        // Use the open project: on a SQL-missing platform this exercises the SQL_LANGUAGE_MISSING
        // path (language check precedes the project check in the formatter), not PROJECT_REQUIRED.
        val result = TempSqlDocumentFormatter.format(project, RAW_SQL)

        when (result) {
            is Unavailable -> {
                Assert.assertFalse("detail must explain why", result.detail.isBlank())
                if (!present) {
                    Assert.assertEquals(
                        "missing SQL support must report SQL_LANGUAGE_MISSING",
                        TempSqlDocumentFormatter.Reason.SQL_LANGUAGE_MISSING,
                        result.reason,
                    )
                }
            }
            is Available -> Assert.assertTrue("available result should carry SQL text", result.formattedText.isNotEmpty())
        }
    }

    // --- Dialect fidelity: detached `.sql` vs direct `.sql` formatting ---------------------

    fun testGenericDialectMatchesDirectSqlFile() = compareDialect(
        DialectTarget("generic", "Generic", "Generic"),
    )

    fun testMySqlDialectMatchesDirectSqlFile() = compareDialect(
        DialectTarget("mysql", "MySQL", "Mysql"),
    )

    fun testPostgreSqlDialectMatchesDirectSqlFile() = compareDialect(
        DialectTarget("postgres", "PostgreSQL", "Pg"),
    )

    // --- Style fidelity: keyword case and comma position follow current Code Style | SQL ---

    fun testKeywordCaseAndCommaPositionAreReflectedInTempDocument() {
        if (!sqlPresent()) return
        val settingsClass = try {
            Class.forName("com.intellij.sql.formatter.settings.SqlCodeStyleSettings")
        } catch (e: Throwable) {
            return
        }

        val baseSettings = CodeStyleSettingsManager.getSettings(project)
        val getCustomSettings = baseSettings.javaClass.getMethod("getCustomSettings", Class::class.java)
        val sqlSettings = getCustomSettings.invoke(baseSettings, settingsClass)

        val keywordField = settingsClass.getField("KEYWORD_CASE")
        val commaField = settingsClass.getField("SELECT_EL_COMMA")
        val keepItemsField = try {
            settingsClass.getField("SELECT_KEEP_N_ITEMS_IN_LINE")
        } catch (e: Throwable) {
            null
        }

        val previousKeyword = keywordField.getInt(sqlSettings)
        val previousComma = commaField.getInt(sqlSettings)
        val previousKeepItems = keepItemsField?.getInt(sqlSettings)
        try {
            // Upper keywords, comma after the last element, one select item per line to expose comma placement.
            keywordField.setInt(sqlSettings, CASE_TO_UPPER)
            commaField.setInt(sqlSettings, EL_COMMA_LAST)
            keepItemsField?.setInt(sqlSettings, 1)
            val realUpper = reformatRealFile(MULTI_COLUMN_SQL)
            val tempUpper = formatTempDocument(MULTI_COLUMN_SQL)
            writeReport("style-upper-comma-last", realUpper, tempUpper.formattedText, "n/a", tempUpper.dialectName)
            Assert.assertEquals(
                "temp document does not match direct .sql formatting under upper-keyword/comma-last style",
                realUpper,
                tempUpper.formattedText,
            )

            // Lower keywords, comma before the first element.
            keywordField.setInt(sqlSettings, CASE_TO_LOWER)
            commaField.setInt(sqlSettings, EL_COMMA_FIRST)
            val realLower = reformatRealFile(MULTI_COLUMN_SQL)
            val tempLower = formatTempDocument(MULTI_COLUMN_SQL)
            writeReport("style-lower-comma-first", realLower, tempLower.formattedText, "n/a", tempLower.dialectName)
            Assert.assertEquals(
                "temp document does not match direct .sql formatting under lower-keyword/comma-first style",
                realLower,
                tempLower.formattedText,
            )

            Assert.assertNotEquals(
                "keyword case / comma position flip must be reflected in the temp document",
                tempUpper.formattedText,
                tempLower.formattedText,
            )
        } finally {
            keywordField.setInt(sqlSettings, previousKeyword)
            commaField.setInt(sqlSettings, previousComma)
            keepItemsField?.let { field ->
                previousKeepItems?.let { field.setInt(sqlSettings, it) }
            }
        }
    }

    // --- Helpers --------------------------------------------------------------------------

    private data class DialectTarget(val id: String, val displayNameFragment: String, val classNameFragment: String)

    private fun sqlPresent(): Boolean = TempSqlDocumentFormatter.isSqlSupportPresent()

    private fun compareDialect(target: DialectTarget) {
        if (!sqlPresent()) return
        val bridge = try {
            SqlDialectBridge(project)
        } catch (e: Throwable) {
            return
        }
        try {
            if (!bridge.setDefaultMatching(target.displayNameFragment, target.classNameFragment)) return

            val realFile = myFixture.configureByText("compare-${target.id}.sql", RAW_SQL)
            WriteCommandAction.runWriteCommandAction(project) {
                CodeStyleManager.getInstance(project).reformat(realFile)
            }
            val realDialect = SqlDialectBridge.dialectNameOfFile(realFile)

            val temp = formatTempDocument(RAW_SQL)
            writeReport(target.id, realFile.text, temp.formattedText, realDialect, temp.dialectName)

            // Headless fixture caveat (see docs/research/spike-temp-sql.md): the real fixture `.sql`
            // resolves the Generic default, while the detached temp document inherits the configured
            // default dialect. The acceptance criterion here is character-for-character formatted
            // text; dialect names are recorded in the report rather than asserted equal.
            Assert.assertEquals(
                "temp .sql output differs from direct .sql formatting (${target.id}, realDialect=$realDialect, tempDialect=${temp.dialectName})",
                realFile.text,
                temp.formattedText,
            )
        } finally {
            bridge.restore()
        }
    }

    private fun reformatRealFile(sql: String): String {
        val realFile = myFixture.configureByText("style.sql", sql)
        WriteCommandAction.runWriteCommandAction(project) {
            CodeStyleManager.getInstance(project).reformat(realFile)
        }
        return realFile.text
    }

    private fun formatTempDocument(sql: String): Available {
        val result = WriteCommandAction.runWriteCommandAction(
            project,
            Computable { TempSqlDocumentFormatter.format(project, sql) },
        )
        Assert.assertTrue(
            "temp SQL formatting should be available on a SQL-supporting platform, but was: $result",
            result is Available,
        )
        return result as Available
    }

    private fun writeReport(id: String, realText: String, tempText: String, realDialect: String, tempDialect: String) {
        val dir = Path.of(REPORT_DIR).toAbsolutePath()
        Files.createDirectories(dir)
        val report = buildString {
            appendLine("# Spike temp-SQL report: $id")
            appendLine("realDialect=$realDialect tempDialect=$tempDialect")
            appendLine()
            appendLine("## Real `.sql` file after reformat")
            appendLine(realText)
            appendLine("## Temp detached `.sql` document after reformat")
            appendLine(tempText)
            appendLine("## Line-level diff (real vs temp)")
            appendLine(diffLines(realText, tempText))
        }
        Files.writeString(dir.resolve("$id.txt"), report)
    }

    private fun diffLines(before: String, after: String): String {
        val beforeLines = before.split("\n")
        val afterLines = after.split("\n")
        val max = maxOf(beforeLines.size, afterLines.size)
        return buildString {
            for (i in 0 until max) {
                val b = beforeLines.getOrNull(i)
                val a = afterLines.getOrNull(i)
                when {
                    b == a -> appendLine("= $b")
                    b == null -> appendLine("+ $a")
                    a == null -> appendLine("- $b")
                    else -> appendLine("- $b\n+ $a")
                }
            }
        }
    }

    /**
     * Reflective bridge to `com.intellij.sql.dialects.SqlDialectMappings` (project SQL Dialects
     * settings). Kept out of production code, which must not link `com.intellij.database`; test
     * code runs only where the Database plugin is present.
     */
    private class SqlDialectBridge(project: Project) {
        private val mappingsClass = Class.forName("com.intellij.sql.dialects.SqlDialectMappings")
        private val mappings = mappingsClass.getMethod("getInstance", Project::class.java).invoke(null, project)
        private val langClass = Class.forName("com.intellij.sql.dialects.SqlLanguageDialect")
        private val available: List<Any?> =
            mappingsClass.getMethod("getAvailableValues").invoke(mappings) as List<Any?>
        private val previousDefault: Any? = mappingsClass.getMethod("getConfiguredDefaultSqlDialect").invoke(null)

        /** `true` when the matching dialect was found and became the configured default. */
        fun setDefaultMatching(displayNameFragment: String, classNameFragment: String): Boolean {
            val found = available.firstOrNull { matches(it, displayNameFragment, classNameFragment) } ?: return false
            mappingsClass.getMethod("setDefaultSqlDialect", langClass).invoke(null, found)
            return true
        }

        fun restore() {
            mappingsClass.getMethod("setDefaultSqlDialect", langClass).invoke(null, previousDefault)
        }

        private fun matches(dialect: Any?, displayNameFragment: String, classNameFragment: String): Boolean {
            val name = displayName(dialect).orEmpty()
            return name.contains(displayNameFragment, ignoreCase = true) ||
                dialect?.javaClass?.simpleName?.contains(classNameFragment, ignoreCase = true) == true
        }

        companion object {
            fun dialectNameOfFile(file: PsiFile): String {
                return try {
                    val sqlFileClass = Class.forName("com.intellij.sql.psi.SqlFile")
                    if (!sqlFileClass.isInstance(file)) return GENERIC
                    val dialect = sqlFileClass.getMethod("getSqlLanguage").invoke(file)
                    displayName(dialect) ?: GENERIC
                } catch (e: Throwable) {
                    GENERIC
                }
            }

            private fun displayName(dialect: Any?): String? {
                return try {
                    val databaseDialect = dialect?.javaClass?.getMethod("getDatabaseDialect")?.invoke(dialect)
                    databaseDialect?.javaClass?.getMethod("getDisplayName")?.invoke(databaseDialect) as? String
                } catch (e: Throwable) {
                    null
                }
            }

            private const val GENERIC = "Generic"
        }
    }
}
