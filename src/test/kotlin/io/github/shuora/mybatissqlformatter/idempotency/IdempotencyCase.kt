package io.github.shuora.mybatissqlformatter.idempotency

import io.github.shuora.mybatissqlformatter.golden.GoldenCase
import io.github.shuora.mybatissqlformatter.test.CaseAssertionSupport
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path

/**
 * Coverage category of one idempotency case (issue #28, release gate: `format(format(input)) == format(input)`).
 *
 * The category labels drive the coverage matrix in the test report; they do not route formatting.
 * A case may carry several categories (e.g. the full-mapper fixture exercises a Pure SQL island,
 * a CDATA part, a `<selectKey>` and several dynamic containers at once).
 */
enum class IdempotencyCategory(val label: String) {
    XML_ONLY("xml-only"),
    PURE_SQL_ISLAND("pure-sql-island"),
    DYNAMIC_IF("dynamic-if"),
    DYNAMIC_WHERE("dynamic-where"),
    DYNAMIC_FOREACH("dynamic-foreach"),
    DYNAMIC_TRIM("dynamic-trim"),
    DYNAMIC_SET("dynamic-set"),
    DYNAMIC_CHOOSE("dynamic-choose"),
    DYNAMIC_INCLUDE("dynamic-include"),
    SELECT_KEY("selectKey"),
    CDATA("cdata"),
    ENTITY_DOCTYPE("entity-doctype"),
    SQL_FRAGMENT_SUCCESS("sql-fragment-success"),
    SQL_FRAGMENT_FALLBACK("sql-fragment-fallback"),
    SELECTION("selection"),
    CRLF("crlf"),
    NON_MAPPER("non-mapper"),
    PLACEHOLDER("placeholder"),
    OTHER("other"),
}

/** Where the case bytes came from: a checked-in golden dir, an integration fixture, or a synthetic test input. */
enum class IdempotencySource { GOLDEN, FIXTURE, SYNTHETIC }

/**
 * One idempotency lock case. [expected] is the checked-in golden reference when present; the
 * idempotency assertion itself only compares the second pass against the first pass, never against
 * [expected] (golden fidelity is owned by `golden/GoldenFormatTest` and the dynamic platform test).
 *
 * [platformOnly] mirrors [GoldenCase.PLATFORM_ONLY_MARKER]: the case's expected reference was
 * produced by the real SQL + XML platform chain, so the pure-JUnit seam skips it; the platform test
 * exercises it on both IC (degraded, SQL absent) and IU (Database Tools present).
 */
data class IdempotencyCase(
    val name: String,
    val categories: Set<IdempotencyCategory>,
    val input: String,
    val expected: String?,
    val source: IdempotencySource,
    val platformOnly: Boolean,
) {
    val categoryLabels: List<String> get() = categories.map { it.label }

    companion object {
        /**
         * Selection-path mapper used by the platform second-pass lock: one `resultMap`, one
         * `cache`, a Pure SQL `<select>` and an `<insert>`, mirroring
         * `SelectionFormattingPlatformTest`'s fixture. The selection behavior itself lives behind
         * the editor seam, so this case is [platformOnly] and the pure-JUnit seam never drives it.
         */
        val SELECTION_MAPPER: String = """
            <?xml version="1.0" encoding="UTF-8"?>
            <mapper namespace="com.example.Mapper">
              <resultMap id="userResultMap" type="com.example.User">
                <id property="id" column="id"/>
              </resultMap>

              <cache eviction="LRU" flushInterval="60000" size="512"/>

              <select id="selectById" resultType="map">
                SELECT id, name FROM users WHERE id = #{id}
              </select>

              <insert id="insertUser" parameterType="com.example.User">
                INSERT INTO users (name) VALUES (#{name})
              </insert>
            </mapper>
        """.trimIndent()
    }
}

/**
 * Discovery and classification for the unified idempotency facility. Walks `src/test/testData/golden/<case>/`
 * and the XML files under `src/test/testData/fixtures`, then adds the synthetic CRLF and selection cases.
 * Discovery is IDE-free: it reads plain files and returns plain strings, so the same list drives the
 * pure-JUnit seam and the headless platform test.
 */
object IdempotencyCases {

    /** Release-gate categories that must each have at least one discovered case. */
    val REQUIRED_CATEGORIES: Set<IdempotencyCategory> = setOf(
        IdempotencyCategory.XML_ONLY,
        IdempotencyCategory.PURE_SQL_ISLAND,
        IdempotencyCategory.DYNAMIC_IF,
        IdempotencyCategory.DYNAMIC_WHERE,
        IdempotencyCategory.DYNAMIC_FOREACH,
        IdempotencyCategory.DYNAMIC_TRIM,
        IdempotencyCategory.DYNAMIC_SET,
        IdempotencyCategory.DYNAMIC_CHOOSE,
        IdempotencyCategory.SELECT_KEY,
        IdempotencyCategory.CDATA,
        IdempotencyCategory.ENTITY_DOCTYPE,
        IdempotencyCategory.SQL_FRAGMENT_SUCCESS,
        IdempotencyCategory.SQL_FRAGMENT_FALLBACK,
        IdempotencyCategory.SELECTION,
        IdempotencyCategory.CRLF,
        IdempotencyCategory.NON_MAPPER,
        IdempotencyCategory.PLACEHOLDER,
    )

    fun discover(goldenRoot: Path, fixturesDir: Path): List<IdempotencyCase> {
        val cases = mutableListOf<IdempotencyCase>()

        if (Files.isDirectory(goldenRoot)) {
            Files.list(goldenRoot).use { stream ->
                stream.filter { Files.isDirectory(it) }.sorted().forEach { dir ->
                    val input = CaseAssertionSupport.readRequiredText(dir, "input.xml", "idempotency case")
                    val expected = if (Files.exists(dir.resolve("expected.xml"))) {
                        CaseAssertionSupport.readRequiredText(dir, "expected.xml", "idempotency case")
                    } else {
                        null
                    }
                    val platformOnly = Files.exists(dir.resolve(GoldenCase.PLATFORM_ONLY_MARKER))
                    val name = dir.fileName.toString()
                    cases += IdempotencyCase(
                        name = name,
                        categories = classifyGolden(name),
                        input = input,
                        expected = expected,
                        source = IdempotencySource.GOLDEN,
                        platformOnly = platformOnly,
                    )
                }
            }
        }

        if (Files.isDirectory(fixturesDir)) {
            Files.list(fixturesDir).use { stream ->
                stream.filter { Files.isRegularFile(it) && it.fileName.toString().endsWith(".xml") }
                    .sorted().forEach { file ->
                        val input = Files.readString(file, StandardCharsets.UTF_8)
                        cases += IdempotencyCase(
                            name = "fixture/${file.fileName}",
                            categories = classifyFixture(file.fileName.toString()),
                            input = input,
                            expected = null,
                            source = IdempotencySource.FIXTURE,
                            platformOnly = false,
                        )
                    }
            }
        }

        // Synthetic CRLF case: a representative mapper with every line ending turned into CRLF.
        // The idempotency claim is `f(f(x)) == f(x)`; whatever line ending the first pass settles
        // on, the second pass must reproduce it byte-for-byte.
        val representative = cases.firstOrNull { it.source == IdempotencySource.FIXTURE }
            ?: error("no integration fixture available for the synthetic CRLF idempotency case")
        cases += IdempotencyCase(
            name = "synthetic/crlf-representative-mapper",
            categories = setOf(IdempotencyCategory.CRLF, IdempotencyCategory.PURE_SQL_ISLAND),
            input = toCrlf(representative.input),
            expected = null,
            source = IdempotencySource.SYNTHETIC,
            platformOnly = false,
        )

        // Selection (Minimal Complete Element) second-pass lock: editor-seam behavior, platform only.
        cases += IdempotencyCase(
            name = "synthetic/selection-minimal-complete-element",
            categories = setOf(IdempotencyCategory.SELECTION),
            input = IdempotencyCase.SELECTION_MAPPER,
            expected = null,
            source = IdempotencySource.SYNTHETIC,
            platformOnly = true,
        )

        return cases.sortedBy { it.name }
    }

    /** Cases the pure-JUnit seam may drive: platform-chain-only goldens are skipped, not failed. */
    fun pureSeamCases(goldenRoot: Path, fixturesDir: Path): List<IdempotencyCase> =
        discover(goldenRoot, fixturesDir).filterNot { it.platformOnly }

    private fun classifyGolden(name: String): Set<IdempotencyCategory> = buildSet {
        when {
            name.startsWith("crlf-") -> {
                add(IdempotencyCategory.CRLF)
                add(IdempotencyCategory.PURE_SQL_ISLAND)
            }
            name.startsWith("dialect-") -> add(IdempotencyCategory.OTHER)
            name == "sql-fragment-column-list" -> add(IdempotencyCategory.SQL_FRAGMENT_SUCCESS)
            name == "sql-fragment-where-fallback" -> add(IdempotencyCategory.SQL_FRAGMENT_FALLBACK)
            name.startsWith("dynamic-cdata") -> add(IdempotencyCategory.CDATA)
            name.startsWith("dynamic-choose") -> add(IdempotencyCategory.DYNAMIC_CHOOSE)
            name.startsWith("dynamic-foreach") -> add(IdempotencyCategory.DYNAMIC_FOREACH)
            name.startsWith("dynamic-where") -> add(IdempotencyCategory.DYNAMIC_WHERE)
            name.startsWith("dynamic-trim") -> add(IdempotencyCategory.DYNAMIC_TRIM)
            name.startsWith("dynamic-set") -> add(IdempotencyCategory.DYNAMIC_SET)
            name.startsWith("dynamic-selectkey") -> add(IdempotencyCategory.SELECT_KEY)
            name.startsWith("dynamic-include") -> add(IdempotencyCategory.DYNAMIC_INCLUDE)
            name == "dynamic-nested-if-where-foreach" -> {
                add(IdempotencyCategory.DYNAMIC_IF)
                add(IdempotencyCategory.DYNAMIC_WHERE)
                add(IdempotencyCategory.DYNAMIC_FOREACH)
            }
            name == "dynamic-ognl-preserved" -> add(IdempotencyCategory.PLACEHOLDER)
            name.startsWith("dynamic-") -> add(IdempotencyCategory.DYNAMIC_IF)
            name == "xml-double-escaped-entity" || name == "xml-entities-preserved" ||
                name == "mapper-doctype-only" -> add(IdempotencyCategory.ENTITY_DOCTYPE)
            name.startsWith("xml-attributes") || name.startsWith("xml-blank-lines") ||
                name.startsWith("xml-comment") || name.startsWith("xml-resultmap") ||
                name == "mapper-both" || name == "mapper-namespace-only" -> add(IdempotencyCategory.XML_ONLY)
            name == "xml-sql-island-preserved" -> add(IdempotencyCategory.PURE_SQL_ISLAND)
            name.startsWith("nonmapper") || name == "passthrough-identity" -> add(IdempotencyCategory.NON_MAPPER)
            name == "placeholders-preserved" -> add(IdempotencyCategory.PLACEHOLDER)
            name == "xml-nested-dynamic-tags" -> add(IdempotencyCategory.DYNAMIC_IF)
            else -> add(IdempotencyCategory.OTHER)
        }
    }

    private fun classifyFixture(fileName: String): Set<IdempotencyCategory> = when (fileName) {
        "sample-mapper.xml" -> setOf(IdempotencyCategory.PURE_SQL_ISLAND)
        "full-mapper.xml" -> setOf(
            IdempotencyCategory.PURE_SQL_ISLAND,
            IdempotencyCategory.CDATA,
            IdempotencyCategory.SELECT_KEY,
            IdempotencyCategory.DYNAMIC_IF,
            IdempotencyCategory.DYNAMIC_WHERE,
            IdempotencyCategory.DYNAMIC_SET,
            IdempotencyCategory.DYNAMIC_TRIM,
            IdempotencyCategory.DYNAMIC_CHOOSE,
        )
        "entities-mapper.xml" -> setOf(
            IdempotencyCategory.ENTITY_DOCTYPE,
            IdempotencyCategory.CDATA,
            IdempotencyCategory.DYNAMIC_IF,
            IdempotencyCategory.DYNAMIC_WHERE,
        )
        else -> setOf(IdempotencyCategory.OTHER)
    }

    private fun toCrlf(text: String): String =
        text.replace("\r\n", "\n").replace("\n", "\r\n")
}
