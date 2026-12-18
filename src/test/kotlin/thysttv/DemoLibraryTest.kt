package thysttv

import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DemoLibraryTest {
    private val vod = DemoLibrary.vod
    private val live = DemoLibrary.live

    private fun withStoreFile(test: (Path) -> Unit) {
        val dir = Files.createTempDirectory("thysttv-library-test-")
        try {
            test(dir.resolve("library.txt"))
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test fun bookmarkChangesAreImmutableAndFilterUnknownIds() {
        val ids = mutableSetOf("not-a-demo", live.id)
        val state = DemoLibraryState(ids, 5_000L)
        ids.clear()
        assertEquals(setOf(live.id), state.bookmarks)
        val both = state.toggleBookmark(vod)
        assertFalse(state.isBookmarked(vod))
        assertTrue(both.isBookmarked(vod))
        assertEquals(state, both.toggleBookmark(vod))
        assertEquals(5_000L, both.resumeFor(vod))
        assertEquals(0L, both.resumeFor(live))
    }

    @Test fun checkpointBoundsAndLiveIsolation() {
        val state = DemoLibraryState().withProgress(vod, 7_000L)
        assertEquals(state, state.withProgress(live, 0L))
        assertEquals(state, state.withProgress(vod, -1L))
        for (valid in listOf(1_000L, 15_000L, 27_999L)) {
            assertEquals(valid, state.withProgress(vod, valid).resumeMillis)
        }
        for (cleared in listOf(0L, 999L, 28_000L, 30_000L, Long.MAX_VALUE)) {
            assertEquals(0L, state.withProgress(vod, cleared).resumeMillis)
        }
    }

    @Test fun savesReloadsAndOverwritesWithoutTempLeaks() = withStoreFile { file ->
        val store = DemoLibraryStore(file)
        val state = DemoLibraryState().toggleBookmark(vod).toggleBookmark(live).withProgress(vod, 19_500L)
        assertEquals(DemoLibraryState(), store.load())
        assertTrue(store.save(state))
        assertEquals(state, DemoLibraryStore(file).load())
        assertTrue(store.save(DemoLibraryState()))
        assertEquals(DemoLibraryState(), DemoLibraryStore(file).load())
        assertEquals(1L, Files.list(file.parent).use { it.count() })
    }

    @Test fun malformedOrOversizedFileCannotBreakLaunch() = withStoreFile { file ->
        val store = DemoLibraryStore(file)
        for (data in listOf("", "not a library", "thysttv-desktop-preview/1\ninvalid\nvod-demo", "x".repeat(4097))) {
            Files.writeString(file, data)
            assertEquals(DemoLibraryState(), store.load())
        }
        Files.writeString(file, "thysttv-desktop-preview/1\n29999\nlive-demo,not-a-demo")
        assertEquals(DemoLibraryState(setOf(live.id)), store.load())
        assertFalse(DemoLibraryStore(file.resolve("bad-parent")).save(DemoLibraryState()))
    }
}
