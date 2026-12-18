package thysttv

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.openani.mediamp.MediaStatus
import org.openani.mediamp.mpv.MPVHandle
import org.openani.mediamp.mpv.MpvMediampPlayer
import org.openani.mediamp.playUri
import org.junit.Assume.assumeTrue
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Real native transport without a render surface. This does not validate the Windows GPU path. */
class FixturePlaybackTest {
    @Test fun optionalNativeTransportOnBuildHost() {
        // Report an actual skip: an early return would show up as a passing decode test.
        assumeTrue("Set THYSTTV_NATIVE_SMOKE=1 to decode natively", System.getenv("THYSTTV_NATIVE_SMOKE") == "1")
        Fixture.open().use { fixture ->
            runBlocking {
                withContext(Dispatchers.Main) {
                    MpvMediampPlayer.prepareLibraries()
                    val player = MpvMediampPlayer(Any(), coroutineContext) { handle ->
                        handle.option("ao", "null")
                    }
                    try {
                        withTimeout(12_000) {
                            player.playUri(fixture.uriFor("vod.m3u8"), startPositionMillis = 4_000)
                            assertEquals(MediaStatus.Ready, player.state.value.mediaStatus)
                            val position = player.currentPositionMillis.first { it >= 5_000 }
                            assertTrue(position in 5_000..12_000)
                            val handle = player.impl as MPVHandle
                            assertTrue(handle.setPropertyString("volume", "29"))
                            assertEquals(29.0, handle.getPropertyDoubleOrNull("volume"))
                            assertTrue(handle.setPropertyBoolean("mute", true))
                            assertEquals(true, handle.getPropertyBooleanOrNull("mute"))
                            assertTrue(handle.setPropertyBoolean("mute", false))
                            assertEquals(29.0, handle.getPropertyDoubleOrNull("volume"))
                            assertTrue(handle.setPropertyString("vid", "no"))
                            assertEquals("no", handle.getPropertyString("vid"))
                            player.seekTo(12_000)
                            player.currentPositionMillis.first { it >= 12_500 }
                            player.pause()
                            assertTrue(!player.state.value.playWhenReady)
                            val paused = player.currentPositionMillis.value
                            delay(300)
                            assertTrue(player.currentPositionMillis.value <= paused + 250)
                        }
                    } finally {
                        player.close()
                    }
                }
            }
        }
    }
}
