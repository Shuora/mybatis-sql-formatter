package io.github.shuora.mybatissqlformatter.failure

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure JUnit tests for the failure seam dedup rules (issue #29, ADR-0014): same file + same
 * category once; different category or different file may surface again; detail rides only the
 * first notice; state is in-memory and resets through [DedupingFailureReporter.clear].
 *
 * No Project, PSI or notification API appears here: the reporter seam is IDE-free by contract
 * (ADR-0004), and the platform notification binding is covered by the entry-level platform tests.
 */
class DedupingFailureReporterTest {

    private val fileA = "file:///Users/me/UserMapper.xml"
    private val fileB = "file:///Users/me/OrderMapper.xml"

    @Test
    fun `same file and same category reports once and suppresses the repeat`() {
        val recording = RecordingFailureReporter()
        val reporter = DedupingFailureReporter(recording)

        val first = reporter.report(fileA, FailureCategory.SQL_PARSE_FAILED, "first detail")
        val second = reporter.report(fileA, FailureCategory.SQL_PARSE_FAILED, "repeat detail")

        assertTrue("first notice is forwarded", first)
        assertFalse("repeat of the same pair is suppressed", second)
        assertEquals("delegate sees one report", 1, recording.reportCount)
        assertEquals("repeat detail must not replace the first detail", "first detail", recording.reports[0].detail)
    }

    @Test
    fun `same file but a different failure category reports again`() {
        val recording = RecordingFailureReporter()
        val reporter = DedupingFailureReporter(recording)

        reporter.report(fileA, FailureCategory.SQL_UNAVAILABLE, "sql unavailable")
        val second = reporter.report(fileA, FailureCategory.BACKFILL_MISMATCH, "anchor mismatch")

        assertTrue("a different category is a fresh first notice", second)
        assertEquals(2, recording.reportCount)
        assertEquals(FailureCategory.SQL_UNAVAILABLE, recording.reports[0].category)
        assertEquals(FailureCategory.BACKFILL_MISMATCH, recording.reports[1].category)
    }

    @Test
    fun `same category but a different file reports again`() {
        val recording = RecordingFailureReporter()
        val reporter = DedupingFailureReporter(recording)

        reporter.report(fileA, FailureCategory.XML_FRAGMENT_FAILED, "a")
        val second = reporter.report(fileB, FailureCategory.XML_FRAGMENT_FAILED, "b")

        assertTrue("another file is a fresh first notice", second)
        assertEquals(2, recording.reportCount)
    }

    @Test
    fun `null detail is forwarded and kept null`() {
        val recording = RecordingFailureReporter()
        val reporter = DedupingFailureReporter(recording)

        reporter.report(fileA, FailureCategory.MALFORMED_DOCUMENT, null)

        assertEquals(1, recording.reportCount)
        assertNull(recording.reports[0].detail)
    }

    @Test
    fun `clear resets the dedup set so the pair can be reported again`() {
        val recording = RecordingFailureReporter()
        val reporter = DedupingFailureReporter(recording)

        reporter.report(fileA, FailureCategory.INTERNAL_ERROR, "first")
        reporter.clear()
        val afterReset = reporter.report(fileA, FailureCategory.INTERNAL_ERROR, "second")

        assertTrue("after clear the pair is new again", afterReset)
        assertEquals(2, recording.reportCount)
    }

    @Test
    fun `null delegate degrades without throwing`() {
        val reporter = DedupingFailureReporter(null)

        assertTrue(reporter.report(fileA, FailureCategory.SQL_PARSE_FAILED, "degraded silently"))
        assertTrue("repeat is still recognized as a repeat", !reporter.report(fileA, FailureCategory.SQL_PARSE_FAILED, "again"))
    }
}
