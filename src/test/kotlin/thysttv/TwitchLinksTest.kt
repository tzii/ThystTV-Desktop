package thysttv

import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TwitchLinksTest {
    private fun withShelf(test: (TwitchLinkShelf, Path) -> Unit) {
        val dir = Files.createTempDirectory("thysttv-links-test-")
        try {
            val file = dir.resolve("links.txt")
            test(TwitchLinkShelf(file), file)
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test fun channelAndVideoAreCanonicalWithoutTokensOrTime() {
        for (input in listOf(" @Twitch_1 ", "twitch_1", "https://TWITCH.tv/Twitch_1/",
            "https://m.twitch.tv/Twitch_1?token=private#access_token=secret")) {
            assertEquals("https://www.twitch.tv/twitch_1", TwitchLink.parse(input)?.url)
        }
        assertEquals("https://www.twitch.tv/videos/2960758990",
            TwitchLink.parse("https://www.twitch.tv/videos/2960758990/?t=02m04s#secret")?.url)
    }

    @Test fun addressesWorkWithoutTheScheme() {
        assertEquals("https://www.twitch.tv/chess", TwitchLink.parse(" twitch.tv/Chess ")?.url)
        assertEquals("https://www.twitch.tv/videos/72", TwitchLink.parse("www.twitch.tv/videos/72?t=5s")?.url)
        assertEquals("https://clips.twitch.tv/Ab_12-z", TwitchLink.parse("clips.twitch.tv/Ab_12-z")?.url)
        for (input in listOf("eviltwitch.tv/chess", "twitch.tv.evil.test/chess", "twitch.tv/", "twitch.tv:443/chess", "evil.test/twitch.tv/chess"))
            assertNull(TwitchLink.parse(input), input)
    }

    @Test fun bothClipFormatsPreserveCaseAndIgnoreUntrustedChannelLabel() {
        for (input in listOf("https://www.twitch.tv/unrelated/clip/Ab_12-z?referrer=other",
            "https://clips.twitch.tv/Ab_12-z/#private")) {
            val clip = assertNotNull(TwitchLink.parse(input))
            assertEquals("https://clips.twitch.tv/Ab_12-z", clip.url)
            assertFalse(clip.label.contains("unrelated"))
        }
    }

    @Test fun unsafeOrUnsupportedAddressesAreRejected() {
        listOf("", "https://www.twitch.tv", "https://twitch.tv.evil.test/channel",
            "https://eviltwitch.tv/channel", "https://twitch.tv./channel", "https://clips.twitch.tv.evil.test/slug",
            "https://www.twitch.tv@evil.test/channel", "https://evil.test@www.twitch.tv/channel",
            "https://@twitch.tv/channel", "https://twitch.tv:443/channel", "https://twitch.tv:/channel",
            "https://twitch.tv:80/channel", "http://www.twitch.tv/channel", "file:///videos/72",
            "javascript:alert(1)", "//twitch.tv/channel", "https://twitch.tv/a%2Fb", "https://twitch.tv/%61",
            "https://www.twitch.tv/../name", "https://www.twitch.tv//name", "https://www.twitch.tv/a//",
            "https://www.twitch.tv/videos/abc", "https://www.twitch.tv/clip/a/b", "https://twitch.tv/login",
            "https://clips.twitch.tv/embed?clip=bad", "https://www.twitch.tv/redirect?url=https://evil.test",
            "hello\nother", "x".repeat(26)).forEach { assertNull(TwitchLink.parse(it), it) }
    }

    @Test fun roundTripDeduplicatesAndPersistsOnlyCanonicalLinks() = withShelf { shelf, path ->
        assertEquals(emptyList(), shelf.load())
        val first = assertNotNull(TwitchLink.parse("https://www.twitch.tv/Example?token=private"))
        val second = assertNotNull(TwitchLink.parse("https://clips.twitch.tv/SomeClip#secret"))
        assertTrue(shelf.save(listOf(first, second, first)))
        assertEquals(listOf(first.url, second.url), Files.readAllLines(path))
        assertEquals(listOf(first.url, second.url), TwitchLinkShelf(path).load()?.map { it.url })
        assertTrue(shelf.save(emptyList()))
        assertEquals(emptyList(), shelf.load())
    }

    @Test fun loadedRowsAreValidatedAndOversizedDataRefused() = withShelf { shelf, path ->
        val invalid = "https://evil.test/name\nhttps://twitch.tv/name?token=secret\nhttps://www.twitch.tv/name"
        Files.writeString(path, invalid)
        assertNull(shelf.load())
        assertFalse(shelf.save(emptyList()))
        assertEquals(invalid, Files.readString(path))
        Files.writeString(path, "https://www.twitch.tv/name")
        val tooMany = (0..TwitchLinkShelf.LIMIT).map { assertNotNull(TwitchLink.parse("channel$it")) }
        assertFalse(shelf.save(tooMany))
        assertEquals(1, shelf.load()?.size)
        Files.writeString(path, "x".repeat(32_768))
        assertNull(shelf.load())
    }

    @Test fun linksLeadToTheSameThingOnTwitch() {
        fun item(kind: HelixKind, id: String = "123", login: String = "someone") = HelixItem(kind, id, "Title", login = login)
        assertEquals("https://www.twitch.tv/someone", linkTo(item(HelixKind.STREAM), 90_000))
        assertEquals("https://www.twitch.tv/someone", linkTo(item(HelixKind.CHANNEL)))
        assertEquals("https://www.twitch.tv/videos/123", linkTo(item(HelixKind.VIDEO)))
        assertEquals("https://www.twitch.tv/videos/123", linkTo(item(HelixKind.VIDEO), 900))
        assertEquals("https://www.twitch.tv/videos/123?t=3723s", linkTo(item(HelixKind.VIDEO), 3_723_900))
        assertEquals("https://clips.twitch.tv/NiceClip", linkTo(item(HelixKind.CLIP, "NiceClip"), 5_000))
        assertEquals(null, linkTo(item(HelixKind.GAME)))
        assertEquals(null, linkTo(item(HelixKind.STREAM, login = "")))
    }
}
