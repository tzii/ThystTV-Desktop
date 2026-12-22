package thysttv

import androidx.compose.ui.graphics.toComposeImageBitmap
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlin.test.*

class AvatarsTest {
    private val picture = java.awt.image.BufferedImage(1, 1, java.awt.image.BufferedImage.TYPE_INT_ARGB).toComposeImageBitmap()

    @Test fun namesAreLookedUpTogetherOnceAndAFailureIsTriedAgain() = runBlocking<Unit> {
        val asked = mutableListOf<List<String>>()
        val fetched = mutableListOf<String>()
        var offline = true
        val avatars = Avatars(this, { asked += it; if (offline) error("offline"); it.filter { name -> name != "gone" }.associateWith { name -> "https://$name" } }) { fetched += it; picture }
        assertNull(avatars.load("a"))
        offline = false
        val found = listOf("a", "b", "gone", "a").map { async { avatars.load(it) } }.awaitAll()
        assertEquals(listOf(true, true, false, true), found.map { it != null })
        assertNotNull(avatars.load("b"))
        assertNull(avatars.load("gone"))
        assertEquals(listOf(listOf("a"), listOf("a", "b", "gone")), asked)
        assertNotNull(avatars.peek("a"))
        assertEquals(listOf("https://a", "https://b"), fetched.sorted(), "Asking twice at once fetches once")
    }

    @Test fun onlyRealLoginsAreSentAndOnlyTwitchPicturesAreUsed() = runBlocking<Unit> {
        var sent = ""
        val gql = TwitchGql { sent = it; HelixReply(200, """{"data":{"users":[null,{"login":"One","profileImageURL":"https://static-cdn.jtvnw.net/one.png"},{"login":"two","profileImageURL":"https://elsewhere.example/two.png"}]}}""") }
        assertEquals(mapOf("one" to "https://static-cdn.jtvnw.net/one.png"), gql.avatars(listOf("one", "two", "日本", "two")))
        assertTrue("[\"one\",\"two\"]" in sent)
    }
}
