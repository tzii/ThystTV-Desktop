package thysttv

import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.Executors
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class TwitchVodProgressTest {
    private val viewer = session()
    private val video = "29876543210"

    private fun session(user: String = "7777777", client: String = "PublicClientABCDEF",
        login: String = "private_login_name", token: String = "privateAccessToken") = TwitchSession(
        client, token, user, login, setOf("user:read:follows"), Long.MAX_VALUE, "privateRefreshToken")

    private fun withStore(test: (TwitchVodProgressStore, Path) -> Unit) {
        val dir = Files.createTempDirectory("thyst-vod-store")
        try {
            val file = dir.resolve("resume.txt")
            test(TwitchVodProgressStore(file), file)
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test fun pastPositionSurvivesReopenButNotUserOrClientChange() = withStore { store, path ->
        assertEquals(0, store.positionFor(viewer, video))
        assertTrue(store.save(viewer, video, 27_000, 60_000))
        val next = TwitchVodProgressStore(path)
        assertEquals(27_000, next.positionFor(session(login = "renamed", token = "rotated"), video))
        assertEquals(0, next.positionFor(session(user = "8888888"), video))
        assertEquals(0, next.positionFor(session(client = "AnotherClient"), video))
        assertEquals(0, next.positionFor(viewer, "29876543211"))
        val contents = Files.readString(path)
        listOf(viewer.login, viewer.userId, viewer.clientId, viewer.accessToken, viewer.refreshToken!!,
            video, "https://").forEach { assertFalse(contents.contains(it), it) }
        assertTrue(contents.lines()[1].matches(Regex("[0-9a-f]{64}=27000")))
    }

    @Test fun historyChoosesOnlyAvailableRecordingsForThisViewer() = withStore { store, path ->
        val first = HelixItem(HelixKind.VIDEO, video, "One", vodDurationMillis = 90_000)
        val second = first.copy(id = "2", vodDurationMillis = null)
        val third = first.copy(id = "3", expiresAt = 500)
        val history = listOf(first, second, third)
        for (item in history) assertTrue(store.save(viewer, item.id, 40_000, 90_000))
        assertEquals(mapOf(video to 40_000L, "2" to 40_000L), store.unfinished(viewer, history, now = 500))
        assertTrue(store.unfinished(viewer, listOf(first.copy(kind = HelixKind.CLIP), first.copy(live = true),
            first.copy(vodDurationMillis = 41_000), first.copy(id = "bad-id"))).isEmpty())
        assertTrue(store.unfinished(signedOutProgress, history).isEmpty())
        assertTrue(store.unfinished(session(user = "2"), history).isEmpty())
        assertTrue(store.unfinished(session(client = "OtherClient"), history).isEmpty())
        assertTrue(store.clear(viewer, video))
        assertEquals(mapOf("2" to 40_000L), store.unfinished(viewer, history))
        Files.writeString(path, "unreadable")
        assertTrue(store.unfinished(viewer, history).isEmpty())
        assertEquals("unreadable", Files.readString(path))
    }

    @Test fun startupUnknownDurationAndOutOfBoundsDoNotOverwrite() = withStore { store, path ->
        assertTrue(store.save(viewer, video, 37_000, 60_000))
        assertTrue(store.save(viewer, video, 0, 60_000))
        assertTrue(store.save(viewer, video, 2_999, 60_000))
        assertFalse(store.save(viewer, video, 39_000, 0))
        assertFalse(store.save(viewer, video, 61_000, 60_000))
        assertFalse(store.save(viewer, video, -1, 60_000))
        assertEquals(37_000, TwitchVodProgressStore(path).positionFor(viewer, video, 0))
        assertEquals(0, store.positionFor(viewer, video, 38_000))
        assertEquals(37_000, store.positionFor(viewer, video, 60_000))
    }

    @Test fun validBackwardSeekPersistsAndClearIsScoped() = withStore { store, path ->
        val other = session(user = "8888888")
        val secondVideo = "29876543211"
        assertTrue(store.save(viewer, video, 31_000, 60_000))
        assertTrue(store.save(viewer, video, 8_500, 60_000))
        assertEquals(8_500, store.positionFor(viewer, video))
        assertTrue(store.save(other, video, 22_000, 60_000))
        assertTrue(store.save(viewer, secondVideo, 33_000, 60_000))
        assertTrue(store.clear(viewer, video))
        assertTrue(store.clear(viewer, video))
        val next = TwitchVodProgressStore(path)
        assertEquals(0, next.positionFor(viewer, video))
        assertEquals(22_000, next.positionFor(other, video))
        assertEquals(33_000, next.positionFor(viewer, secondVideo))
    }

    @Test fun nearEndIsNotResumableAndClearsPreviousPosition() = withStore { store, _ ->
        assertTrue(store.save(viewer, video, 57_999, 60_000))
        assertEquals(57_999, store.positionFor(viewer, video))
        assertTrue(store.save(viewer, video, 58_000, 60_000))
        assertEquals(0, store.positionFor(viewer, video))
        assertTrue(store.save(viewer, video, 1_789_999, 1_800_000))
        assertEquals(1_789_999, store.positionFor(viewer, video))
        assertTrue(store.save(viewer, video, 1_790_000, 1_800_000))
        assertEquals(0, store.positionFor(viewer, video))
    }

    @Test fun malformedKeysAndBrokenLedgersAreNeverWritten() = withStore { store, path ->
        for (bad in listOf("", "00123", "123&x=secret", "x".repeat(8192), "../23", "23?ts=4")) {
            assertEquals(0, store.positionFor(viewer, bad))
            assertFalse(store.save(viewer, bad, 20_000, 60_000))
            assertFalse(store.clear(viewer, bad))
        }
        assertFalse(store.save(session(user = "guest"), video, 20_000, 60_000))
        assertFalse(Files.exists(path))
        assertTrue(store.save(viewer, video, 20_000, 60_000))
        val valid = Files.readString(path)
        for (bad in listOf("private data", valid + "\n" + valid.lines()[1],
            valid.replace("20000", "+20000"), valid.replace("20000", "9999999999999999999"),
            "x".repeat(65_536))) {
            Files.writeString(path, bad)
            assertEquals(0, store.positionFor(viewer, video))
            assertFalse(store.save(viewer, video, 23_000, 60_000))
            assertFalse(store.clear(viewer, video))
            assertEquals(bad, Files.readString(path))
        }
        // Unless the viewer asks to forget everything.
        assertTrue(store.clearAll())
        assertTrue(store.save(viewer, video, 23_000, 60_000))
        assertEquals(23_000, TwitchVodProgressStore(path).positionFor(viewer, video))
        assertTrue(store.clearAll())
        assertEquals(0, TwitchVodProgressStore(path).positionFor(viewer, video))
    }

    @Test fun tokenRenewalSharesAccountKeyAndBoundedWritesPreserveNewest() = withStore { store, path ->
        for (i in 1..TwitchVodProgressStore.MAX_ENTRIES + 10) {
            assertTrue(store.save(viewer, i.toString(), 20_000, 60_000))
        }
        assertEquals(TwitchVodProgressStore.MAX_ENTRIES + 1, Files.readAllLines(path).size)
        assertEquals(0, store.positionFor(viewer, "10"))
        assertEquals(20_000, store.positionFor(viewer, "11"))
        assertEquals(20_000, store.positionFor(viewer, (TwitchVodProgressStore.MAX_ENTRIES + 10).toString()))
    }

    @Test fun concurrentStoreInstancesDoNotDropAnotherAccountWrite() = withStore { store, path ->
        val pool = Executors.newFixedThreadPool(3)
        try {
            val tasks = (1..18).map { id ->
                pool.submit<Boolean> { TwitchVodProgressStore(path).save(session(user = id.toString()), video, id * 3_000L, 70_000) }
            }
            assertTrue(tasks.all { it.get() })
            (1..18).forEach { id ->
                assertEquals(id * 3_000L, store.positionFor(session(user = id.toString()), video))
            }
        } finally {
            pool.shutdownNow()
        }
    }
}
