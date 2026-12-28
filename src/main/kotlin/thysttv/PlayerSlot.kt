package thysttv

import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

/**
 * Owns the single native player across transitions to multi-stream view or the tray.
 * Releasing clears the exposed player immediately so no effect or surface can touch a closed handle,
 * and increments [generation] so re-acquiring always creates a fresh instance even within the same frame.
 */
@Stable
internal class PlayerSlot<P>(private val close: (P) -> Unit) {
    var active by mutableStateOf(false)
        private set
    var generation by mutableIntStateOf(0)
        private set
    var result by mutableStateOf<Result<P>?>(null)
        private set
    private val lent = mutableListOf<P>()

    val current: P? get() = if (active) result?.getOrNull() else null

    /** Ensures a single player is created (or kept if already active). */
    fun acquire() {
        if (!active) {
            result = null
            generation++
            active = true
        }
    }

    /** Detaches the current player immediately. If [lend] is given, ownership passes to the caller instead of closing it. */
    fun release(lend: P? = null) {
        if (lend != null && lent.none { it === lend }) lent += lend
        result = null
        if (active) {
            active = false
            generation++
        }
    }

    /** Publishes a created player for [forGeneration]. Returns false when the slot has moved on. */
    fun publish(forGeneration: Int, prepared: Result<P>): Boolean {
        if (!active || generation != forGeneration) return false
        result = prepared
        return true
    }

    /** Clears [prepared] if still exposed and closes it unless ownership was transferred via [release]. */
    fun finish(forGeneration: Int, prepared: Result<P>) {
        if (generation == forGeneration) result = null
        val instance = prepared.getOrNull() ?: return
        val index = lent.indexOfFirst { it === instance }
        if (index >= 0) {
            lent.removeAt(index)
            return
        }
        try {
            close(instance)
        } catch (_: RuntimeException) {}
    }
}
