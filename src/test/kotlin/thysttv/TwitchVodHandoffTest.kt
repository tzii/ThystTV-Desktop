package thysttv

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class TwitchVodHandoffTest {
    @Test fun canonicalTimestampLinkRoundTripsForBothPlayerRanges() {
        val point = assertNotNull(TwitchVodHandoff.fromPosition("8765432109876543210", 74_512))
        assertEquals(74_000, point.positionMillis)
        assertEquals("https://www.twitch.tv/videos/8765432109876543210?t=74s", point.url)
        assertEquals(point.url, TwitchVodHandoff.parseLink(point.url)?.url)
        assertEquals(0, TwitchVodHandoff.parseLink("https://twitch.tv/videos/123?t=0")?.positionMillis)
        assertEquals(3_723_000, TwitchVodHandoff.parseLink("HTTPS://M.TWITCH.TV/videos/123/?t=1h02m03s&token=private#more")?.positionMillis)
        assertEquals("https://www.twitch.tv/videos/123?t=3723s",
            TwitchVodHandoff.parseLink("HTTPS://M.TWITCH.TV/videos/123/?t=1h02m03s&token=private#more")?.url)
    }

    @Test fun noTimestampIsNotAnExplicitZeroAndUnsafeLinksAreRefused() {
        listOf("", "twitch.tv/videos/123?t=1s", "http://www.twitch.tv/videos/123?t=1s",
            "https://user@twitch.tv/videos/123?t=1", "https://twitch.tv.evil.test/videos/123?t=1s",
            "https://twitch.tv:443/videos/123?t=1", "https://twitch.tv/videos/123",
            "https://twitch.tv/videos/123?t=", "https://twitch.tv/videos/123?t=42ss",
            "https://twitch.tv/videos/123?t=1%20m", "https://twitch.tv/videos/123?t=-2",
            "https://twitch.tv/videos/123?t=1s&t=2s", "https://twitch.tv/videos/123?t=604801",
            "https://twitch.tv/videos/123?t=99999999999999999999", "https://twitch.tv/videos/%31?t=1s",
            "https://clips.twitch.tv/videos/123?t=1s", "https://www.twitch.tv/videos/0123?t=1s",
            "https://twitch.tv/videos/123?t=10\n").forEach { input ->
            assertNull(TwitchVodHandoff.parseLink(input), input)
        }
    }

    @Test fun codeIsScopedAcrossDifferentClientAppsButNotAccounts() {
        val point = assertNotNull(TwitchVodHandoff.fromPosition("123", 18_000L))
        val code = assertNotNull(point.accountCode("1587295970"))
        assertFalse(code.contains(":1587295970:"))
        assertEquals(point.url, TwitchVodHandoff.parseForAccount("1587295970", code)?.url)
        assertNull(TwitchVodHandoff.parseForAccount("1587295971", code))
        assertNull(TwitchVodHandoff.parseForAccount("guest", code))
        assertNull(TwitchVodHandoff.parseForAccount("1587295970", code.replace(":123:", ":321:")))
        assertNull(TwitchVodHandoff.parseForAccount("1587295970", code + "0"))
        assertNull(point.accountCode("guest"))
    }

    @Test fun positionsAreBoundedBeforeFormattingOrDecoding() {
        assertNull(TwitchVodHandoff.fromPosition("98765432109876543210", 2_000))
        assertNull(TwitchVodHandoff.fromPosition("123", -1))
        assertNull(TwitchVodHandoff.fromPosition("123", TwitchVodHandoff.MAX_MS + 1))
        val point = assertNotNull(TwitchVodHandoff.fromPosition("123", TwitchVodHandoff.MAX_MS))
        assertEquals(point.url, TwitchVodHandoff.parseLink(point.url)?.url)
        assertEquals(point.url, TwitchVodHandoff.parseForAccount("23", point.accountCode("23")!!)?.url)
    }
}
