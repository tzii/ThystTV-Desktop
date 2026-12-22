package thysttv

import java.nio.file.Files
import kotlin.test.*

class ChatRulesTest {
    private fun line(id: String, text: String, login: String = "someone", notice: Boolean = false) =
        TwitchChatLine(id, "1", login, text, null, null, null, login = login, notice = notice)

    @Test fun wordsAreWholeWords() {
        val finder = WordFinder(listOf("cat", "good game", "win*", "*ing", "c++", "лес", "草", "a.b"))
        for (text in listOf("a cat!", "CAT", "that was a Good Game", "winners", "wins", "running", "learn c++ now", "в ЛЕС", "大草原", "a.b")) assertTrue(finder.finds(text), text)
        for (text in listOf("concat", "cats", "goodgame", "unwind", "ingot", "лесом", "axb", "")) assertFalse(finder.finds(text), text)
        assertFalse(WordFinder(emptyList()).finds("cat"))
        val pieces = WordFinder(listOf("a**b*c", "x*yy*yz"))
        for (text in listOf("abc", "a_b_c", "aabbcc", "xyyyz", "x yy abbc")) assertTrue(pieces.finds(text), text)
        for (text in listOf("ab c", "acb", "abcd", "xyyz")) assertFalse(pieces.finds(text), text)
    }

    @Test fun manyStarsInARuleStayQuick() {
        val finder = WordFinder(listOf("a*a*a*a*a*a*b", "*a*a*a*c*"))
        val time = kotlin.time.measureTime { assertFalse(finder.finds("a".repeat(500))) }
        assertTrue(time.inWholeMilliseconds < 1_000, "$time")
    }

    @Test fun messagesAreHiddenOrStandOut() {
        val sieve = ChatSieve(ChatRules(people = listOf("troll"), words = listOf("spoiler"), marked = listOf("giveaway")))
        val lines = listOf(line("1", "hello"), line("2", "hello", "Troll"), line("3", "SPOILER: he wins"), line("4", "Giveaway now"), line("5", "spoiler giveaway"), line("6", "a spoiler from Twitch", notice = true))
        assertEquals(listOf("1", "4", "6"), sieve.shown(lines).map { it.id })
        assertEquals(listOf("4"), lines.filter(sieve::marks).map { it.id })
        // The same message can change, such as when a moderator takes it away.
        assertEquals(emptyList(), sieve.shown(listOf(line("1", "spoiler"))))
        assertSame(lines, ChatSieve(ChatRules()).shown(lines))
        val calm = lines.take(1)
        assertSame(calm, ChatSieve(ChatRules(words = listOf("spoiler"))).shown(calm))
    }

    @Test fun anAnswerDoesNotShowWhatIsHidden() {
        val sieve = ChatSieve(ChatRules(people = listOf("troll"), marked = listOf("hi")))
        val answers = listOf(line("1", "hi").copy(reply = ChatQuote("troll", "Troll", "bait", "0", "0")), line("2", "hi").copy(reply = ChatQuote("bob", "Bob", "hello", "0", "0")))
        val shown = sieve.shown(answers)
        assertEquals(listOf("" to "", "Bob" to "hello"), shown.map { it.reply!!.author to it.reply!!.text })
        assertEquals("0", shown[0].reply?.thread)
        assertTrue(shown.all(sieve::marks))
        // Nothing is made anew, so nothing is drawn again.
        assertSame(shown[0], sieve.shown(answers)[0])
    }

    @Test fun whatIsTypedIsCleaned() {
        assertEquals(listOf("some_one"), ChatRules.cleaned(listOf(" @Some_One ", "some_one", "not a name", ""), person = true))
        assertEquals(listOf("two words"), ChatRules.cleaned(listOf("  two \n  words", "Two Words", "***").drop(1) + "two  words", person = false).map { it.lowercase() })
        assertEquals(ChatRules.MOST, ChatRules.cleaned(List(500) { "w$it" }, person = false).size)
        val hidden = ChatRules().toggle("Someone")
        assertTrue(hidden.hides("SOMEONE"))
        assertTrue(hidden.toggle("someone").empty)
    }

    @Test fun rulesAreKept() {
        val file = Files.createTempDirectory("rules").resolve("rules.json")
        val rules = ChatRules(listOf("a"), listOf("two words", "\"q\""), listOf("草"))
        ChatRulesStore(file).change(rules)
        assertEquals(rules, ChatRulesStore(file).rules)
        Files.writeString(file, "{broken")
        assertTrue(ChatRulesStore(file).rules.empty)
    }
}
