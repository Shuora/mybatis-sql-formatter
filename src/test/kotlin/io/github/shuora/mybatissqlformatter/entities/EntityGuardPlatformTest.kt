package io.github.shuora.mybatissqlformatter.entities

import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Computable
import com.intellij.openapi.vfs.VirtualFile
import io.github.shuora.mybatissqlformatter.MapperXmlFormatter
import io.github.shuora.mybatissqlformatter.entry.DefaultCodeStyleSnapshotProvider
import io.github.shuora.mybatissqlformatter.failure.FailureCategory
import io.github.shuora.mybatissqlformatter.failure.FailureSink
import io.github.shuora.mybatissqlformatter.platform.MybatisPlatformTestBase
import io.github.shuora.mybatissqlformatter.sql.BatchedSqlIslandEngine
import io.github.shuora.mybatissqlformatter.sql.PureSqlStatementFormatter
import io.github.shuora.mybatissqlformatter.sql.SqlIslandOutcome
import io.github.shuora.mybatissqlformatter.sql.TempSqlDocumentFormatter
import io.github.shuora.mybatissqlformatter.sql.TempSqlSqlIslandEngine
import io.github.shuora.mybatissqlformatter.style.SqlCodeStyle
import io.github.shuora.mybatissqlformatter.style.XmlCodeStyle
import io.github.shuora.mybatissqlformatter.test.TestDataPaths
import io.github.shuora.mybatissqlformatter.xml.PlatformXmlFragmentHost
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path

/**
 * IU platform leg for issue #52 (spec #49 §5): the Entity Guard round-trips a real SQL island
 * against the platform SQL formatter under the dialects the issue matrix names.
 *
 * The island mirrors the 639-row Oracle shape: one `<>` comparison (`&lt;&gt;`), one `>=`
 * (`&gt;=`), one `<=` (`&lt;=`) and one MyBatis placeholder. On every available dialect the real
 * detached `.sql` document must:
 *
 *  * receive decoded operators (the Guard runs before the engine seam);
 *  * anchor back without a `TOKEN_COUNT_MISMATCH` / `Backfill anchor failed` report;
 *  * keep the original entity spellings in the rebuilt island;
 *  * stay byte-for-byte stable on a second pass.
 *
 * Dialect comes from the IDEA `SqlDialectMappings` project default through
 * [DefaultCodeStyleSnapshotProvider]; the Guard itself reads no dialect name and adds no setting.
 * Dialects the test platform does not bundle are skipped on this leg; their token-count
 * invariance is covered by the fake-engine matrix in [EntityGuardPureTest]. On IC (no Database
 * Tools) every leg degrades to the SQL-absent pass-through and the assertions are skipped.
 */
class EntityGuardPlatformTest : MybatisPlatformTestBase() {

    private data class Report(val category: FailureCategory, val detail: String?)

    fun testEntityGuard_roundTripsRealEngineAcrossDialectMatrix() {
        if (!TempSqlDocumentFormatter.isSqlSupportPresent()) return

        myFixture.configureByText("EntityGuardMapper.xml", MAPPER_WITH_SELECT)
        val mapperFile = myFixture.file.virtualFile
        val bridge = SqlDialectBridge(project)
        val skipped = mutableListOf<String>()
        val legResults = mutableListOf<String>()

        try {
            for ((label, fragment) in MATRIX) {
                val mapped = if (label == "Generic") {
                    bridge.clearDefault()
                    true
                } else {
                    bridge.setDefaultMatching(fragment)
                }
                if (!mapped) {
                    skipped += label
                    legResults += "$label\tSKIPPED\tdialect-not-bundled"
                    continue
                }

                val snapshot = DefaultCodeStyleSnapshotProvider.snapshots(project, mapperFile).sql
                if (label != "Generic") {
                    assertTrue("snapshot dialect must reflect $label", snapshot.dialect.contains(fragment, ignoreCase = true))
                } else {
                    assertEquals(SqlCodeStyle.DEFAULT_DIALECT, snapshot.dialect)
                }

                val outcomes = mutableListOf<SqlIslandOutcome>()
                val reports = mutableListOf<Report>()
                val sink = FailureSink { category, detail -> reports += Report(category, detail) }
                val formatter = PureSqlStatementFormatter(ProbeEngine(project, outcomes), sink)

                val output = runInWriteCommand { formatter.formatBody(ISLAND, snapshot) }
                val second = runInWriteCommand { formatter.formatBody(output, snapshot) }

                assertTrue("[$label] expected one engine outcome per pass, got ${outcomes.size}", outcomes.size == 2)
                assertTrue("[$label] the real engine must format the island", outcomes.all { it is SqlIslandOutcome.Available })
                val available = outcomes.last() as SqlIslandOutcome.Available
                assertTrue("[$label] formatted text must carry decoded operators", available.formattedText.contains("<>"))
                assertTrue("[$label] formatted text must carry decoded '>='", available.formattedText.contains(">="))
                assertTrue("[$label] formatted text must carry decoded '<='", available.formattedText.contains("<="))
                assertTrue(
                    "[$label] no anchor failure may be reported: ${reports.map { it.detail }}",
                    reports.none { it.category == FailureCategory.BACKFILL_MISMATCH },
                )
                assertTrue("[$label] output restores '&lt;&gt;'", output.contains("&lt;&gt;"))
                assertTrue("[$label] output restores '&gt;='", output.contains("&gt;="))
                assertTrue("[$label] output restores '&lt;='", output.contains("&lt;="))
                assertTrue("[$label] placeholder survives verbatim", output.contains("#{min}"))
                assertEquals("[$label] second pass must be byte-for-byte stable", output, second)
                legResults += "$label\tOK\tsnapshot=${snapshot.dialect}"
            }
        } finally {
            bridge.restore()
            val dir = Path.of(REPORT_DIR).toAbsolutePath()
            Files.createDirectories(dir)
            Files.writeString(
                dir.resolve("matrix.tsv"),
                legResults.joinToString("\n", postfix = "\n"),
                StandardCharsets.UTF_8,
            )
        }

        // The two dialects the issue calls out by name must be present on the IU test platform;
        // other missing dialects are delegated to the fake-engine matrix.
        assertTrue("Oracle dialect must be available on the IU platform", "Oracle" !in skipped)
    }

    /**
     * Real Oracle leg over the #53 988-line fixture: its unique `<>` island is the spec's 639-token
     * shape. The whole dense Mapper must anchor without a `Backfill anchor failed` report, keep the
     * entity spellings, and stay byte-for-byte stable on a second pass.
     */
    fun testOracle988Fixture_notEqualsIslandAnchors_noMismatch_idempotent() {
        if (!TempSqlDocumentFormatter.isSqlSupportPresent()) return

        val fixture = TestDataPaths.resolve("fixtures/oracle-mapper-988/input.xml")
        val original = Files.readString(fixture, StandardCharsets.UTF_8)
        myFixture.configureByText("EntityGuardOracle988.xml", original)

        val bridge = SqlDialectBridge(project)
        assertTrue("Oracle dialect must be available on the IU platform", bridge.setDefaultMatching("Oracle"))
        val reports = mutableListOf<Report>()
        try {
            val formatter = MapperXmlFormatter(
                PureSqlStatementFormatter(
                    TempSqlSqlIslandEngine(project),
                    FailureSink { category, detail -> reports += Report(category, detail) },
                ),
                PlatformXmlFragmentHost(project),
            )

            val first = runInWriteCommand { formatter.format(original, XmlCodeStyle(), SqlCodeStyle()) }
            val second = runInWriteCommand { formatter.format(first, XmlCodeStyle(), SqlCodeStyle()) }

            assertTrue("988 Oracle fixture must preserve '&lt;&gt;'", first.contains("&lt;&gt;"))
            assertTrue("988 Oracle fixture must preserve '&gt;='", first.contains("&gt;="))
            assertTrue(
                "988 Oracle fixture must report no anchor failure: ${reports.map { it.detail }}",
                reports.none { it.category == FailureCategory.BACKFILL_MISMATCH },
            )
            assertEquals("988 Oracle fixture second pass must be byte-for-byte stable", first, second)
        } finally {
            bridge.restore()
        }
    }

    private fun <T> runInWriteCommand(block: () -> T): T =
        WriteCommandAction.runWriteCommandAction(project, Computable(block))

    /** Records the platform outcomes so the test can assert the real engine ran and anchored. */
    private class ProbeEngine(
        project: Project,
        val outcomes: MutableList<SqlIslandOutcome>,
    ) : BatchedSqlIslandEngine {
        private val delegate = TempSqlSqlIslandEngine(project)

        override fun formatBatch(sqls: List<String>): List<SqlIslandOutcome> {
            val result = delegate.formatBatch(sqls)
            outcomes += result
            return result
        }
    }

    /** Reflective bridge to `SqlDialectMappings`, mirroring the #15 / #38 test seams. */
    private class SqlDialectBridge(private val project: Project) {
        private val mappingsClass = Class.forName("com.intellij.sql.dialects.SqlDialectMappings")
        private val mappings = mappingsClass.getMethod("getInstance", Project::class.java).invoke(null, project)
        private val langClass = Class.forName("com.intellij.sql.dialects.SqlLanguageDialect")
        private val setMappingMethod = mappingsClass.getMethod("setMapping", VirtualFile::class.java, Any::class.java)
        private val available: List<Any?> =
            mappingsClass.getMethod("getAvailableValues").invoke(mappings) as List<Any?>
        private val previousDefault: Any? = mappingsClass.getMethod("getConfiguredDefaultSqlDialect").invoke(null)

        fun setDefaultMatching(fragment: String): Boolean {
            val found = available.firstOrNull { matches(it, fragment) } ?: return false
            mappingsClass.getMethod("setDefaultSqlDialect", langClass).invoke(null, found)
            return true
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
        const val REPORT_DIR = "build/reports/entity-guard-platform"

        /** label, display-name fragment used to match the bundled dialect. */
        val MATRIX = listOf(
            "Generic" to "Generic",
            "MySQL" to "MySQL",
            "PostgreSQL" to "PostgreSQL",
            "MariaDB" to "MariaDB",
            "SQL Server" to "SQL Server",
            "Sybase" to "Sybase",
            "Oracle" to "Oracle",
            "Oracle NetSuite" to "NetSuite",
        )

        // Mirrors the 639 island shape: `<>` comparison, `>=`, `<=`, one placeholder; no bare
        // `&` operator (Oracle treats `&` as a substitution variable prefix, unrelated to #52).
        const val ISLAND =
            "select max(case when d &lt;&gt; 0 then 1 else 0 end) as flag, count(*) as cnt " +
                "from orders o where o.amount &gt;= #{min} and o.status &lt;= 9 group by o.dispatcher"

        const val MAPPER_WITH_SELECT = """
            <mapper namespace="com.example.EntityGuardMapper">
                <select id="entityGuardProbe" resultType="map">$ISLAND</select>
            </mapper>
        """
    }
}
