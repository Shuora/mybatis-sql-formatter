package io.github.shuora.mybatissqlformatter.xml

import com.intellij.lang.xml.XMLLanguage
import com.intellij.psi.PsiFileFactory
import com.intellij.psi.xml.XmlFile
import io.github.shuora.mybatissqlformatter.platform.MybatisPlatformTestBase

/**
 * Spike smoke test: verifies the Platform test fixture wires up and that a detached XML
 * PSI file can be created through [PsiFileFactory]. The real comparison fixtures live in
 * [TempXmlFragmentFormatTest].
 */
class TempXmlSmokeTest : MybatisPlatformTestBase() {

    fun testFactoryCreatesDetachedXmlFile() {
        val factory = PsiFileFactory.getInstance(project)
        val file = factory.createFileFromText(
            "fragment.xml",
            XMLLanguage.INSTANCE,
            "<root><a id=\"1\"/></root>",
        )
        assertNotNull(file)
        val xmlFile = file as XmlFile
        assertEquals("root", xmlFile.rootTag?.name)
    }
}
