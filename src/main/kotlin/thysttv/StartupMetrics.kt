package thysttv

import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import java.awt.EventQueue
import java.lang.management.ManagementFactory
import java.util.concurrent.atomic.AtomicBoolean

internal enum class NavigationOutcome { Rows, Empty, Error }

/** Local, opt-in performance measurements. No dynamic labels, identifiers or telemetry. */
internal object DesktopPerformance {
    private var trace: PerformanceTrace? = null
    private var autoClose = false

    /** Call first in main. Not enabled by either the auto-close option alone or ordinary usage. */
    fun start() {
        if (System.getenv("THYSTTV_PERF") != "1" || trace != null) return
        val mainNanos = System.nanoTime()
        val uptime = ManagementFactory.getRuntimeMXBean()
        trace = PerformanceTrace(mainNanos = mainNanos, jvmUptimeMillis = { uptime.uptime })
        autoClose = System.getenv("THYSTTV_PERF_AUTO_CLOSE") == "1"
    }

    fun beginCatalog(section: TwitchSection): NavigationProbe? = trace?.beginCatalog(section)

    fun firstPaintModifier(
        base: Modifier,
        isShowing: () -> Boolean,
        onBenchmarkClose: () -> Unit,
    ): Modifier {
        val active = trace ?: return base
        return base.measureFirstVisiblePaint(active, isShowing) {
            // Let the rendering pass unwind and close via the normal application lifecycle.
            if (autoClose) EventQueue.invokeLater(onBenchmarkClose)
        }
    }
}

internal fun Modifier.measureFirstVisiblePaint(
    isShowing: () -> Boolean,
    onBenchmarkClose: () -> Unit = {},
): Modifier = DesktopPerformance.firstPaintModifier(this, isShowing, onBenchmarkClose)

internal fun Modifier.measureFirstVisiblePaint(
    trace: PerformanceTrace,
    isShowing: () -> Boolean,
    afterPaint: () -> Unit,
): Modifier {
    val tooEarly = mutableIntStateOf(0)
    return drawWithContent {
        drawContent()
        if (trace.hasFirstPaint) return@drawWithContent
        // Reading it here makes a change draw this again.
        tooEarly.intValue
        when {
            // Later changes may only redraw what is inside, so a drawing before the window shows has to be repeated.
            size.width <= 0 || size.height <= 0 || !isShowing() -> EventQueue.invokeLater { tooEarly.intValue++ }
            trace.recordFirstPaint() -> afterPaint()
        }
    }
}

internal fun Modifier.measureCatalogPaint(probe: NavigationProbe?, outcome: NavigationOutcome): Modifier {
    if (probe == null) return this
    return drawWithContent {
        drawContent()
        if (size.width > 0 && size.height > 0) probe.finish(outcome)
    }
}

internal class PerformanceTrace(
    private val nowNanos: () -> Long = System::nanoTime,
    private val mainNanos: Long = nowNanos(),
    private val jvmUptimeMillis: () -> Long,
    private val sink: (String) -> Unit = System.out::println,
) {
    private val firstPaint = AtomicBoolean()

    val hasFirstPaint: Boolean get() = firstPaint.get()

    init {
        sink("[thysttv-perf] v=1 event=main uptime_ms=${jvmUptimeMillis().coerceAtLeast(0L)}")
    }

    fun recordFirstPaint(): Boolean {
        if (!firstPaint.compareAndSet(false, true)) return false
        val elapsed = elapsedMillis(nowNanos, mainNanos)
        sink("[thysttv-perf] v=1 event=first_paint elapsed_ms=$elapsed uptime_ms=${jvmUptimeMillis().coerceAtLeast(0L)}")
        return true
    }

    fun beginCatalog(section: TwitchSection): NavigationProbe = NavigationProbe(section, nowNanos, sink)
}

internal class NavigationProbe(
    private val section: TwitchSection,
    private val nowNanos: () -> Long,
    private val sink: (String) -> Unit,
) {
    private val started = nowNanos()
    private val recorded = AtomicBoolean()

    fun finish(outcome: NavigationOutcome): Boolean {
        if (!recorded.compareAndSet(false, true)) return false
        val elapsed = elapsedMillis(nowNanos, started)
        sink("[thysttv-perf] v=1 event=catalog section=${section.name} outcome=${outcome.name} elapsed_ms=$elapsed")
        return true
    }
}

private fun elapsedMillis(now: () -> Long, start: Long): Long =
    (now() - start).coerceAtLeast(0L) / 1_000_000L
