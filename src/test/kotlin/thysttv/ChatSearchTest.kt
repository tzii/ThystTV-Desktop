package thysttv

import kotlinx.coroutines.runBlocking
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.*

class ChatSearchTest {
    private fun line(second: Int, text: String, login: String = "bob") = TwitchChatLine("m$second", "1", login, text, null, null, null, replayPositionMs = second * 1_000L, login = login)
    /** One message every ten seconds, in pages of 25 that start a little before what was asked for, as Twitch's do. */
    private val chat = List(360) { line(it * 10, if (it % 100 == 0) "Hello $it" else "x") }
    private val pages = AtomicInteger()
    private var broken = 0L..-1L

    private fun page(offset: Long?, cursor: String?): VodCommentPage {
        pages.incrementAndGet()
        val from = cursor?.toInt() ?: (offset!! / 10 - 3).toInt().coerceAtLeast(0)
        if (chat[from].replayPositionMs!! in broken) throw HelixException("gone")
        return VodCommentPage(chat.drop(from).take(25), (from + 25).takeIf { it < chat.size }?.toString())
    }

    @Test fun readsAllOfItOnce() = runBlocking {
        val search = ChatSearch(page = ::page)
        val finder = search.Finder(" hello ", ChatSieve(ChatRules()))
        assertEquals(emptyList(), finder.find(Long.MAX_VALUE))
        search.load(3_600_000)
        assertEquals(listOf(0L, 1_000_000L, 2_000_000L, 3_000_000L), finder.find(Long.MAX_VALUE).map { it.replayPositionMs })
        assertEquals(2, finder.find(1_000_000).size)
        assertEquals(chat.size, search.Finder("bob", ChatSieve(ChatRules())).find(Long.MAX_VALUE).size)
        assertEquals(1f, search.progress.value.done)
        assertFalse(search.progress.value.gaps)
        val asked = pages.get()
        search.load(3_600_000)
        assertEquals(asked, pages.get())
    }

    @Test fun saysWhenAPartIsMissing() = runBlocking {
        broken = 700_000L..1_100_000L
        val search = ChatSearch(1, ::page)
        search.load(3_600_000)
        assertTrue(search.progress.value.gaps)
        assertEquals(listOf(0L, 2_000_000L, 3_000_000L), search.Finder("hello", ChatSieve(ChatRules())).find(Long.MAX_VALUE).map { it.replayPositionMs })
        broken = 0L..-1L
        search.load(3_600_000)
        assertFalse(search.progress.value.gaps)
        assertEquals(chat.size, search.Finder("bob", ChatSieve(ChatRules())).find(Long.MAX_VALUE).size)
    }

    @Test fun hiddenPeopleStayHidden() {
        val search = ChatSearch(listOf(line(1, "hello", "troll"), line(2, "HELLO"), line(3, "bye", "hello_kitty")))
        val found = search.Finder("hello", ChatSieve(ChatRules(people = listOf("troll")))).find(Long.MAX_VALUE)
        assertEquals(listOf("m2", "m3"), found.map { it.id })
    }
}
