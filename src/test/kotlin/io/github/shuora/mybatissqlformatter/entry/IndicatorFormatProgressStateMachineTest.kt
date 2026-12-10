package io.github.shuora.mybatissqlformatter.entry

import com.intellij.openapi.progress.util.ProgressIndicatorBase
import io.github.shuora.mybatissqlformatter.platform.MybatisPlatformTestBase
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue

/**
 * State-machine coverage for issue #41, defect 2: [IndicatorFormatProgress.update] must leave the
 * indeterminate state before it writes a fraction.
 *
 * The production task indicator (`BackgroundableProcessIndicator` from `Task.Backgroundable`) starts
 * indeterminate. Writing a fraction in that state violates the platform progress contract: the
 * platform logs an `IllegalStateException` attachment ("Please call setIndeterminate(false) before
 * you start progress", captured in `docs/research/evidence/mbc-gui-e2e/idea-log-excerpt.txt` lines
 * 94-104, trace `IndicatorFormatProgress.update:29`). The adapter has to transition to determinate
 * on the first fraction report; cancel checkpoints, phase reporting and the non-positive-total guard
 * are unchanged.
 *
 * The recording indicator mirrors the platform rule: `setFraction` throws while indeterminate, so the
 * call order (transition before fraction) is asserted explicitly rather than inferred from the final
 * fraction value.
 */
class IndicatorFormatProgressStateMachineTest : MybatisPlatformTestBase() {

    private class RecordingIndicator : ProgressIndicatorBase() {
        val events = mutableListOf<String>()

        init {
            // A backgroundable task indicator starts indeterminate; mirror that starting state.
            super.setIndeterminate(true)
        }

        override fun setIndeterminate(indeterminate: Boolean) {
            events += "setIndeterminate($indeterminate)"
            super.setIndeterminate(indeterminate)
        }

        override fun setFraction(fraction: Double) {
            events += "setFraction($fraction)"
            if (isIndeterminate()) {
                throw IllegalStateException("Cannot set fraction on indeterminate progress indicator")
            }
            super.setFraction(fraction)
        }

        override fun setText2(text2: String?) {
            events += "setText2($text2)"
            super.setText2(text2)
        }
    }

    fun testFirstReportTransitionsToDeterminateBeforeFraction() {
        val indicator = RecordingIndicator()
        val progress = IndicatorFormatProgress(indicator)

        progress.update(1, 2)

        assertFalse("indicator must be determinate after the first progress report", indicator.isIndeterminate)
        assertEquals(0.5, indicator.fraction, 1e-9)
        assertEquals("1 / 2", indicator.text2)
        assertEquals(
            "determinate transition must precede the fraction write",
            listOf("setIndeterminate(false)", "setFraction(0.5)", "setText2(1 / 2)"),
            indicator.events,
        )
    }

    fun testSecondUpdateStaysDeterminateWithoutRepeatingTransition() {
        val indicator = RecordingIndicator()
        val progress = IndicatorFormatProgress(indicator)

        progress.update(1, 2)
        progress.update(2, 2)

        assertFalse(indicator.isIndeterminate)
        assertEquals(1.0, indicator.fraction, 1e-9)
        assertEquals("2 / 2", indicator.text2)
        assertEquals(
            listOf(
                "setIndeterminate(false)", "setFraction(0.5)", "setText2(1 / 2)",
                "setFraction(1.0)", "setText2(2 / 2)",
            ),
            indicator.events,
        )
    }

    fun testNonPositiveTotalLeavesIndicatorUntouched() {
        val indicator = RecordingIndicator()
        val progress = IndicatorFormatProgress(indicator)

        progress.update(0, 0)
        progress.update(3, -1)

        assertTrue("indicator stays indeterminate when total is not positive", indicator.isIndeterminate)
        assertTrue("no fraction, text2 or transition write when total is not positive", indicator.events.isEmpty())
    }
}
