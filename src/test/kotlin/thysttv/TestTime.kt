package thysttv

import androidx.compose.runtime.snapshots.Snapshot
import kotlinx.coroutines.*

/** Runs with a clock that only moves when nothing is left to do. */
@OptIn(InternalCoroutinesApi::class, ExperimentalCoroutinesApi::class)
internal class TestTime : CoroutineDispatcher(), Delay {
    var now = 0L
    private var order = 0L
    private val due = java.util.PriorityQueue<Triple<Long, Long, Runnable>>(compareBy({ it.first }, { it.second }))
    override fun dispatch(context: kotlin.coroutines.CoroutineContext, block: Runnable) { due += Triple(now, order++, block) }
    override fun scheduleResumeAfterDelay(timeMillis: Long, continuation: CancellableContinuation<Unit>) {
        due += Triple(now + timeMillis, order++, Runnable { with(continuation) { resumeUndispatched(Unit) } })
    }
    override fun invokeOnTimeout(timeMillis: Long, block: Runnable, context: kotlin.coroutines.CoroutineContext): DisposableHandle {
        val entry = Triple(now + timeMillis, order++, block); due += entry
        return DisposableHandle { due -= entry }
    }
    fun pass(millis: Long) {
        val end = now + millis
        Snapshot.sendApplyNotifications()
        while (true) {
            val next = due.peek()?.takeIf { it.first <= end } ?: break
            due.poll(); now = maxOf(now, next.first); next.third.run()
            Snapshot.sendApplyNotifications()
        }
        now = end
    }
}
