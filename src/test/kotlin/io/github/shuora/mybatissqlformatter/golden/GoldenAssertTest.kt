package io.github.shuora.mybatissqlformatter.golden

import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Infrastructure test for the golden harness itself: on mismatch the assertion failure must report
 * the first mismatch offset and a unified diff with hunk header, removed and added lines.
 */
class GoldenAssertTest {

    @Test
    fun `failure message reports mismatch offset and unified diff markers`() {
        val expected = "line one\nline two\nline three\nline four\n"
        val actual = "line one\nline TWO\nline three\nline four extra\n"

        val diff = UnifiedDiff.diff(expected, actual)
        assertTrue("diff should contain a hunk header", diff.contains("@@"))
        assertTrue("diff should mark a removed expected line", diff.contains("-line two"))
        assertTrue("diff should mark an added actual line", diff.contains("+line TWO"))
        assertTrue("diff should mark the added trailing line", diff.contains("+line four extra"))

        val case = GoldenCase("harness-unit", expected, expected)
        var message: String? = null
        try {
            GoldenAssert.assertEqualsGolden(case, actual)
        } catch (e: AssertionError) {
            message = e.message
        }
        assertNotNull("mismatch should fail the assertion", message)
        assertTrue("message should report the first mismatch offset", message!!.contains("first mismatch offset: 14"))
        assertTrue("message should carry the unified diff", message.contains("@@ -"))
    }
}
