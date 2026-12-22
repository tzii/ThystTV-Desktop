package thysttv

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue

class StartupMetricsTest {
    @Test fun startupUsesMonotonicDurationAndRecordsOnlyTheFirstPaint() {
        val lines = mutableListOf<String>()
        var timeNanos = 19_800_000L
        var uptime = 312L
        val trace = PerformanceTrace({ timeNanos }, jvmUptimeMillis = { uptime }, sink = lines::add)
        assertFalse(trace.hasFirstPaint)
        timeNanos += 111_700_000
        uptime += 112
        assertTrue(trace.recordFirstPaint())
        uptime += 10
        assertFalse(trace.recordFirstPaint())
        assertTrue(trace.hasFirstPaint)
        assertEquals(listOf(
            "[thysttv-perf] v=1 event=main uptime_ms=312",
            "[thysttv-perf] v=1 event=first_paint elapsed_ms=111 uptime_ms=424",
        ), lines)
    }

    @Test fun catalogTimingsStartIndependentlyAndUseOnlyFixedLabels() {
        val lines = mutableListOf<String>()
        var timeNanos = 0L
        val trace = PerformanceTrace({ timeNanos }, jvmUptimeMillis = { 0L }, sink = lines::add)
        val superseded = trace.beginCatalog(TwitchSection.Search)
        timeNanos += 20_000_000
        val next = trace.beginCatalog(TwitchSection.Following)
        timeNanos += 200_000_000
        assertTrue(next.finish(NavigationOutcome.Empty))
        assertFalse(next.finish(NavigationOutcome.Rows))
        assertEquals(
            listOf("[thysttv-perf] v=1 event=catalog section=Following outcome=Empty elapsed_ms=200"),
            lines.drop(1)
        )
        // An abandoned request does not emit a result unless its UI actually paints.
        assertFalse(lines.any { "Search" in it })
        val error = trace.beginCatalog(TwitchSection.Videos)
        assertTrue(error.finish(NavigationOutcome.Error))
        assertTrue(lines.last().endsWith("section=Videos outcome=Error elapsed_ms=0"))
        assertTrue(superseded.finish(NavigationOutcome.Rows))
        assertTrue(lines.last().endsWith("section=Search outcome=Rows elapsed_ms=220"))
    }

    @Test fun disabledProbesReturnTheOriginalModifier() {
        val base = Modifier.fillMaxSize()
        assertSame(base, base.measureCatalogPaint(null, NavigationOutcome.Rows))
        assertSame(base, base.measureFirstVisiblePaint({ error("Metrics are not started") }))
    }

    @OptIn(ExperimentalComposeUiApi::class)
    @Test fun firstVisiblePaintIsNotEmittedForHiddenContent() {
        val lines = mutableListOf<String>()
        val trace = PerformanceTrace(jvmUptimeMillis = { 0L }, sink = lines::add)
        var finished = 0
        val scene = ImageComposeScene(320, 240)
        try {
            fun render(showing: Boolean) {
                scene.setContent {
                    Box(Modifier.fillMaxSize().measureFirstVisiblePaint(trace, { showing }) { finished++ })
                }
                scene.render().close()
            }
            render(false)
            assertFalse(trace.hasFirstPaint)
            assertEquals(0, finished)
            render(true)
            render(true)
            assertTrue(trace.hasFirstPaint)
            assertEquals(1, finished)
            assertEquals(2, lines.size)
        } finally {
            scene.close()
        }
    }

    @OptIn(ExperimentalComposeUiApi::class)
    @Test fun aDrawingBeforeTheWindowShowsIsRepeated() {
        val trace = PerformanceTrace(jvmUptimeMillis = { 0L }, sink = {})
        var showing = false
        var finished = 0
        val scene = ImageComposeScene(320, 240)
        try {
            scene.setContent { Box(Modifier.fillMaxSize().measureFirstVisiblePaint(trace, { showing }) { finished++ }) }
            scene.render().close()
            assertFalse(trace.hasFirstPaint)
            // Nothing in the content changes from here on.
            showing = true
            java.awt.EventQueue.invokeAndWait { }
            Snapshot.sendApplyNotifications()
            scene.render().close()
            assertEquals(1, finished)
        } finally {
            scene.close()
        }
    }

    @OptIn(ExperimentalComposeUiApi::class)
    @Test fun catalogResultIsMeasuredAtDrawNotComposition() {
        val lines = mutableListOf<String>()
        val trace = PerformanceTrace(jvmUptimeMillis = { 0L }, sink = lines::add)
        val probe = trace.beginCatalog(TwitchSection.Popular)
        val scene = ImageComposeScene(320, 240)
        try {
            scene.setContent { Box(Modifier.fillMaxSize().measureCatalogPaint(probe, NavigationOutcome.Rows)) }
            assertEquals(1, lines.size)
            scene.render().close()
            scene.render().close()
            assertEquals(2, lines.size)
            assertTrue(lines.last().contains("section=Popular outcome=Rows"))
        } finally {
            scene.close()
        }
    }
}
