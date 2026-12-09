package io.github.shuora.mybatissqlformatter.platform

import com.intellij.testFramework.fixtures.BasePlatformTestCase
import io.github.shuora.mybatissqlformatter.test.TestDataPaths
import org.junit.Assert

/**
 * Platform light-fixture skeleton (spec #1, Seam 2): proves the headless test environment can open
 * an XML fixture through the platform fixture and read its Document text. Later integration tests
 * configure XML / SQL code styles here and trigger ReformatCode against this host; this class
 * asserts external behavior only (Document text), not fixture file paths or PSI structure.
 */
class MapperXmlFixtureTest : BasePlatformTestCase() {

    override fun getTestDataPath(): String = "src/test/testData"

    fun testOpensMapperXmlFixtureAndReadsDocumentText() {
        val relativePath = "fixtures/sample-mapper.xml"
        val psiFile = myFixture.configureByFile(relativePath)

        val document = myFixture.getDocument(psiFile)
        Assert.assertNotNull("opened fixture should provide a Document", document)

        val expected = TestDataPaths.resolve(relativePath).toFile().readText(Charsets.UTF_8)
        Assert.assertEquals(expected, document!!.text)
        Assert.assertTrue(
            "Document text should expose the mapper namespace",
            document.text.contains("namespace=\"com.example.mapper.UserMapper\""),
        )
    }
}
