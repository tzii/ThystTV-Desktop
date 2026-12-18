package thysttv

import kotlinx.coroutines.runBlocking
import java.io.IOException
import java.net.URI
import kotlin.test.*

class TwitchClipsTest {
    private val session = TwitchSession("client", "secretAccess", "12", "viewer", setOf(CLIP_SCOPE), Long.MAX_VALUE)
    private val found = """{"data":[{"id":"Brave_Clip-1"}]}"""

    @Test fun acceptedClipIsConfirmedAndLinksAreBuiltLocally() = runBlocking {
        val calls = mutableListOf<Pair<URI, Boolean>>()
        val replies = ArrayDeque(listOf(
            HelixReply(202, """{"data":[{"id":"Brave_Clip-1","edit_url":"https://evil.example/edit"}]}"""),
            HelixReply(200, """{"data":[]}"""), HelixReply(503), HelixReply(200, found)))
        val result = TwitchClips({ uri, _, post -> calls += uri to post; replies.removeFirst() }, {}).create(session, "35", " A & B\n ", 90)
        assertEquals(ClipResult.Created("Brave_Clip-1", true), result)
        assertEquals("https://clips.twitch.tv/Brave_Clip-1/edit", (result as ClipResult.Created).editLink)
        assertEquals("https://api.twitch.tv/helix/clips?broadcaster_id=35&duration=60&title=A%20%26%20B" to true, calls.first().let { it.first.toString() to it.second })
        assertEquals(List(3) { "https://api.twitch.tv/helix/clips?id=Brave_Clip-1" to false }, calls.drop(1).map { it.first.toString() to it.second })
    }

    @Test fun unconfirmedClipIsStillReportedAsCreated() = runBlocking {
        var checks = 0
        val clips = TwitchClips({ _, _, post -> if (post) HelixReply(202, found) else { checks++; throw IOException("offline") } }, {})
        assertEquals(ClipResult.Created("Brave_Clip-1", false), clips.create(session, "35", "", 30))
        assertEquals(20, checks)
    }

    @Test fun refusalsExplainThemselvesWithoutServerText() = runBlocking {
        suspend fun refused(status: Int, body: String = "secretAccess") =
            assertIs<ClipResult.Refused>(TwitchClips({ _, _, _ -> HelixReply(status, body) }, {}).create(session, "35", "x", 30)).message
        assertTrue(refused(400, "Title failed AutoMod").contains("title"))
        assertTrue(refused(400, "not clippable").contains("can’t be clipped"))
        val messages = listOf(401, 403, 404, 429, 500, 202).map { refused(it) }
        assertEquals(messages.size, messages.toSet().size)
        assertTrue(messages.none { "secretAccess" in it })
        val lost = TwitchClips({ _, _, _ -> throw IOException("secretAccess") }, {}).create(session, "35", "x", 30)
        assertTrue(assertIs<ClipResult.Refused>(lost).message.contains("before trying again"))
        assertFailsWith<IllegalArgumentException> { TwitchClips({ _, _, _ -> HelixReply(202, found) }, {}).create(session, "35&x=1", "x", 30) }
        Unit
    }
}
