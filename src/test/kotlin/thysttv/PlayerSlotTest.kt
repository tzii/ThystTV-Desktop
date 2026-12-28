package thysttv

import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.geometry.Size
import kotlinx.coroutines.awaitCancellation
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

@OptIn(ExperimentalComposeUiApi::class)
class PlayerSlotTest {
    private class FakeHandle(val id: Int) {
        var closed = false
            private set
        var updates = 0
            private set

        fun applyPicture(place: PicturePlace) {
            check(!closed) { "MPVHandle has already been closed" }
            updates++
        }

        fun close() {
            closed = true
        }
    }

    @Test
    fun multiviewTeardownThenVodOpenNeverTouchesClosedHandle() {
        val created = mutableListOf<FakeHandle>()
        val slot = PlayerSlot<FakeHandle> { it.close() }
        var showingVod by mutableStateOf(false)
        var volume by mutableStateOf(80)

        val scene = ImageComposeScene(width = 320, height = 180) {
            LaunchedEffect(slot.active, slot.generation) {
                if (!slot.active) return@LaunchedEffect
                val generation = slot.generation
                val prepared = Result.success(FakeHandle(created.size + 1).also { created += it })
                try {
                    if (slot.publish(generation, prepared)) awaitCancellation()
                } finally {
                    slot.finish(generation, prepared)
                }
            }
            val handle = slot.current
            LaunchedEffect(handle, volume) {
                handle?.applyPicture(PicturePlace())
            }
            if (showingVod) {
                val place = PicturePlace.of(PictureFit.Fit, PictureZoom(), 16f / 9f, Size(320f, 180f))
                LaunchedEffect(handle, place) {
                    handle?.applyPicture(place)
                }
            }
        }

        try {
            // 1. Watch a single stream/VOD so the single player is created.
            Snapshot.withMutableSnapshot {
                slot.acquire()
                showingVod = true
            }
            scene.render(1_000_000L)
            scene.render(2_000_000L)
            assertEquals(1, created.size)
            val first = created[0]
            assertFalse(first.closed)
            assertSame(first, slot.current)
            assertTrue(first.updates >= 1)

            // 2. Enter multi-stream view (e.g. saved group or from library): release single player.
            Snapshot.withMutableSnapshot {
                slot.release()
                showingVod = false
            }
            // Immediately cleared before recomposition or effect cancellation runs.
            assertNull(slot.current)
            assertNull(slot.result)
            scene.render(3_000_000L)
            scene.render(4_000_000L)
            assertTrue(first.closed)

            // Changing settings while in multi-view must not touch the closed handle.
            Snapshot.withMutableSnapshot { volume = 60 }
            scene.render(5_000_000L)

            // 3. Leave multi-view and open a VOD immediately.
            // Previously, stale playerResult exposed `first` (closed) to LaunchedEffect(hardware, picture).
            Snapshot.withMutableSnapshot {
                slot.acquire()
                showingVod = true
            }
            scene.render(6_000_000L)
            scene.render(7_000_000L)
            assertEquals(2, created.size)
            val second = created[1]
            assertFalse(second.closed)
            assertSame(second, slot.current)
            assertTrue(second.updates >= 1)
        } finally {
            scene.close()
        }
        assertTrue(created.all { it.closed })
    }

    @Test
    fun lendingToMultiviewSkipsClosingAdoptedHandleAndCreatesFreshOneAfterward() {
        val closed = mutableListOf<Int>()
        val slot = PlayerSlot<FakeHandle> { it.close(); closed += it.id }

        slot.acquire()
        val gen1 = slot.generation
        val adopted = FakeHandle(1)
        assertTrue(slot.publish(gen1, Result.success(adopted)))
        assertSame(adopted, slot.current)

        // Transfer ownership to MultiStream.
        slot.release(lend = adopted)
        assertNull(slot.current)
        assertNull(slot.result)
        slot.finish(gen1, Result.success(adopted))
        assertFalse(adopted.closed, "Lent handle is owned by MultiStream and must not be closed by PlayerSlot")
        assertTrue(closed.isEmpty())

        // After leaving MultiStream, acquiring must build a new generation and fresh handle.
        slot.acquire()
        val gen2 = slot.generation
        assertTrue(gen2 > gen1)
        val fresh = FakeHandle(2)
        assertTrue(slot.publish(gen2, Result.success(fresh)))
        assertSame(fresh, slot.current)

        slot.release()
        slot.finish(gen2, Result.success(fresh))
        assertTrue(fresh.closed)
        assertEquals(listOf(2), closed)
    }

    @Test
    fun sameFrameReleaseAndAcquireBumpsGenerationAndDisposesStaleCreation() {
        val closed = mutableListOf<Int>()
        val slot = PlayerSlot<FakeHandle> { it.close(); closed += it.id }

        slot.acquire()
        val gen1 = slot.generation
        val slow = FakeHandle(1)

        // Release and immediately re-acquire before slow finishes constructing.
        slot.release()
        slot.acquire()
        val gen2 = slot.generation
        assertTrue(gen2 > gen1)

        // Stale publish from gen1 is rejected and closed by finish().
        assertFalse(slot.publish(gen1, Result.success(slow)))
        assertNull(slot.current)
        slot.finish(gen1, Result.success(slow))
        assertTrue(slow.closed)
        assertEquals(listOf(1), closed)

        // gen2 publishes cleanly.
        val fresh = FakeHandle(2)
        assertTrue(slot.publish(gen2, Result.success(fresh)))
        assertSame(fresh, slot.current)
    }
}
