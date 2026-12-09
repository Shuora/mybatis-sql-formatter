package io.github.shuora.mybatissqlformatter.settings

import io.github.shuora.mybatissqlformatter.style.SqlCodeStyle
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Pure JUnit4 priority tests for issue #15: the dialect resolves per-file mapping → ancestor
 * directory mapping → project default dialect → `Generic`. The platform mappings are hidden behind
 * the IDE-free [SqlDialectMappingSource] narrow interface, so the priority chain is exercised with a
 * fake source without a Project, PSI or reflective Database plugin type.
 */
class SqlDialectResolverTest {

    private class FakeSource(
        private val perFile: String? = null,
        private val ancestor: String? = null,
        private val projectDefault: String? = null,
    ) : SqlDialectMappingSource {
        override fun perFileDialectName(): String? = perFile
        override fun ancestorDialectName(): String? = ancestor
        override fun projectDefaultDialectName(): String? = projectDefault
    }

    @Test
    fun `per-file mapping wins over ancestor and project default`() {
        val source = FakeSource(perFile = "MySQL", ancestor = "PostgreSQL", projectDefault = "Oracle")
        assertEquals("MySQL", SqlDialectResolver.resolve(source))
    }

    @Test
    fun `ancestor directory mapping wins over project default when no per-file mapping`() {
        val source = FakeSource(ancestor = "PostgreSQL", projectDefault = "Oracle")
        assertEquals("PostgreSQL", SqlDialectResolver.resolve(source))
    }

    @Test
    fun `project default dialect wins when no file or ancestor mapping`() {
        val source = FakeSource(projectDefault = "Oracle")
        assertEquals("Oracle", SqlDialectResolver.resolve(source))
    }

    @Test
    fun `unresolved configuration falls back to Generic`() {
        assertEquals(SqlCodeStyle.DEFAULT_DIALECT, SqlDialectResolver.resolve(FakeSource()))
    }

    @Test
    fun `blank mapping names are treated as unset and fall through the chain`() {
        val source = FakeSource(perFile = "   ", ancestor = "", projectDefault = "\t")
        assertEquals(SqlCodeStyle.DEFAULT_DIALECT, SqlDialectResolver.resolve(source))

        val ancestorOnly = FakeSource(perFile = " ", ancestor = "MySQL", projectDefault = "PostgreSQL")
        assertEquals("MySQL", SqlDialectResolver.resolve(ancestorOnly))

        val defaultOnly = FakeSource(perFile = null, ancestor = "  ", projectDefault = "PostgreSQL")
        assertEquals("PostgreSQL", SqlDialectResolver.resolve(defaultOnly))
    }
}
