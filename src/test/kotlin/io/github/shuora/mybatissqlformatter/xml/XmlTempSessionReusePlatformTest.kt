package io.github.shuora.mybatissqlformatter.xml

import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.util.Computable
import io.github.shuora.mybatissqlformatter.platform.MybatisPlatformTestBase

/**
 * Issue #78 (spec #73): `PlatformXmlFragmentHost` reuses one detached XML PSI per host instance
 * (session). External behaviour must equal formatting every fragment on a fresh PSI, and a
 * rejected fragment must not poison later calls.
 */
class XmlTempSessionReusePlatformTest : MybatisPlatformTestBase() {

    fun testReusedSessionMatchesFreshFormatForDistinctFragments() {
        val fragments = listOf(
            "<select id=\"findOne\">SELECT 1</select>",
            "<resultMap id=\"m\" type=\"User\"><id property=\"id\" column=\"id\"/></resultMap>",
            "<select id=\"findTwo\"><if test=\"a != null\">AND a = #{a}</if></select>",
        )
        val host = PlatformXmlFragmentHost(project)
        for (fragment in fragments) {
            val fresh = WriteCommandAction.runWriteCommandAction(project, Computable {
                TempXmlFragmentFormatter.format(project, fragment).innerText
            })
            assertEquals("first reused call must match fresh formatting", fresh, host.formatFragment(fragment))
            assertEquals("second reused call must match fresh formatting", fresh, host.formatFragment(fragment))
        }
    }

    fun testRejectedFragmentDegradesToNullAndNextCallStillFormats() {
        val host = PlatformXmlFragmentHost(project)
        val good = "<select id=\"findOne\">SELECT 1</select>"
        assertNotNull(host.formatFragment(good))

        assertNull(
            "DOCTYPE fragment is rejected by validation; the host stays fail-safe",
            host.formatFragment("<!DOCTYPE root><select id=\"bad\">SELECT 1</select>"),
        )

        val fresh = WriteCommandAction.runWriteCommandAction(project, Computable {
            TempXmlFragmentFormatter.format(project, good).innerText
        })
        assertEquals("session recovers on the next call", fresh, host.formatFragment(good))
    }
}