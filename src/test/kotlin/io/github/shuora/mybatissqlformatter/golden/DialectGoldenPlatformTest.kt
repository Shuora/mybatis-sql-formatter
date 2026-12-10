package io.github.shuora.mybatissqlformatter.golden

import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Computable
import com.intellij.openapi.vfs.VirtualFile
import io.github.shuora.mybatissqlformatter.MapperXmlFormatter
import io.github.shuora.mybatissqlformatter.entry.DefaultCodeStyleSnapshotProvider
import io.github.shuora.mybatissqlformatter.platform.MybatisPlatformTestBase
import io.github.shuora.mybatissqlformatter.sql.PureSqlStatementFormatter
import io.github.shuora.mybatissqlformatter.sql.TempSqlDocumentFormatter
import io.github.shuora.mybatissqlformatter.sql.TempSqlSqlIslandEngine
import io.github.shuora.mybatissqlformatter.style.SqlCodeStyle
import io.github.shuora.mybatissqlformatter.style.XmlCodeStyle
import io.github.shuora.mybatissqlformatter.test.AttributeConservation
import io.github.shuora.mybatissqlformatter.test.TokenInventoryCollector.assertConserved
import io.github.shuora.mybatissqlformatter.test.TokenInventoryCollector.collect
import io.github.shuora.mybatissqlformatter.test.TestDataPaths
import io.github.shuora.mybatissqlformatter.xml.PlatformXmlFragmentHost
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path

/**
 * Platform coverage for issue #38 B4: per-file dialect golden cases under the `golden/dialect-` prefix.
 *
 * The dialect is set through the existing per-file mapping mechanism only (`SqlDialectMappings`
 * reflectively, exactly as [io.github.shuora.mybatissqlformatter.sql.SqlSettingsDialectPlatformTest]);
 * this ticket adds no setting or settings page. Each fixture carries dialect-specific syntax:
 * MySQL backtick identifiers and `LIMIT a, b`, PostgreSQL `::type` cast and `ILIKE`. The checked-in
 * `expected.xml` is the real SQL + XML chain output captured on IU; whether the per-file mapping
 * actually changes the detached island output is recorded factually in
 * `docs/research/dialect-fixture-measurement.md` (no fabricated dialect difference).
 *
 * On IC (SQL absent) the mapping and snapshot-dialect assertions are skipped; the chain degrades to
 * the XML-only composition, inventory stays conserved, and a second pass is stable.
 */
class DialectGoldenPlatformTest : MybatisPlatformTestBase() {

    private val xmlStyle = XmlCodeStyle()

    fun testDialectGolden_perFileMappingRespected_expectedMatchesRealChain_idempotent() {
        for ((case, dialectName) in CASES) {
            val dir = TestDataPaths.resolve("golden/$case")
            val input = Files.readString(dir.resolve("input.xml"), StandardCharsets.UTF_8)
            val file = myFixture.configureByText("$case.xml", input)
            val mapperFile = file.virtualFile

            val present = TempSqlDocumentFormatter.isSqlSupportPresent()
            val bridge = if (present) SqlDialectMappingBridge(project) else null
            try {
                val snapshot = if (present) {
                    assertTrue("test platform must expose $dialectName", bridge!!.setMapping(mapperFile, dialectName))
                    val snap = DefaultCodeStyleSnapshotProvider.snapshots(project, mapperFile)
                    assertDialectMatches(dialectName, snap.sql.dialect)
                    snap.sql
                } else {
                    SqlCodeStyle()
                }

                val output = runInWriteCommand {
                    MapperXmlFormatter(
                        PureSqlStatementFormatter(TempSqlSqlIslandEngine(project)),
                        PlatformXmlFragmentHost(project),
                    ).format(input, xmlStyle, snapshot)
                }
                assertConserved("whole file '$case'", collect(input), collect(output))
                AttributeConservation.assertConserved("whole file '$case'", input, output)

                if (present) {
                    val expectedFile = dir.resolve("expected.xml")
                    if (Files.exists(expectedFile)) {
                        assertEquals(
                            "golden '$case' matches the real platform chain",
                            Files.readString(expectedFile, StandardCharsets.UTF_8),
                            output,
                        )
                    }
                    val second = runInWriteCommand {
                        MapperXmlFormatter(
                            PureSqlStatementFormatter(TempSqlSqlIslandEngine(project)),
                            PlatformXmlFragmentHost(project),
                        ).format(output, xmlStyle, snapshot)
                    }
                    assertEquals("second format pass must be byte-for-byte stable ('$case')", output, second)
                    writeRawReport(case, output, snapshot.dialect)
                } else {
                    val xmlOnly = runInWriteCommand {
                        MapperXmlFormatter(xmlHost = PlatformXmlFragmentHost(project))
                            .format(input, xmlStyle, SqlCodeStyle())
                    }
                    assertEquals("without SQL support the chain equals the XML-only composition", xmlOnly, output)
                    assertConserved("degraded '$case'", collect(input), collect(output))
                }
            } finally {
                bridge?.clearMapping(mapperFile)
                bridge?.restore()
            }
        }
    }

    // --- Helpers -----------------------------------------------------------------------------

    private fun <T> runInWriteCommand(block: () -> T): T =
        WriteCommandAction.runWriteCommandAction(project, Computable(block))

    private fun assertDialectMatches(expectedFragment: String, actual: String) {
        assertTrue(
            "snapshot dialect '$actual' does not match expected fragment '$expectedFragment'",
            actual.contains(expectedFragment, ignoreCase = true),
        )
    }

    private fun writeRawReport(case: String, output: String, snapshotDialect: String) {
        val dir = Path.of(REPORT_DIR).toAbsolutePath()
        Files.createDirectories(dir)
        Files.writeString(dir.resolve("$case.actual.xml"), output, StandardCharsets.UTF_8)
        Files.writeString(
            dir.resolve("$case.meta.txt"),
            "case=$case\nsnapshotDialect=$snapshotDialect\n",
            StandardCharsets.UTF_8,
        )
    }

    /**
     * Reflective bridge to `com.intellij.sql.dialects.SqlDialectMappings`, copied from the #15 test
     * seam: no `com.intellij.database` import in production code, and the reflection lives only in the
     * platform test source.
     */
    private class SqlDialectMappingBridge(private val project: Project) {
        private val mappingsClass = Class.forName("com.intellij.sql.dialects.SqlDialectMappings")
        private val mappings = mappingsClass.getMethod("getInstance", Project::class.java).invoke(null, project)
        private val langClass = Class.forName("com.intellij.sql.dialects.SqlLanguageDialect")
        private val setMappingMethod = mappingsClass.getMethod("setMapping", VirtualFile::class.java, Any::class.java)
        private val available: List<Any?> =
            mappingsClass.getMethod("getAvailableValues").invoke(mappings) as List<Any?>
        private val previousDefault: Any? = mappingsClass.getMethod("getConfiguredDefaultSqlDialect").invoke(null)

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
        const val REPORT_DIR = "build/reports/dialect-golden"
        val CASES = listOf(
            "dialect-mysql-limit-backticks" to "MySQL",
            "dialect-postgresql-cast-ilike" to "PostgreSQL",
        )
    }
}
