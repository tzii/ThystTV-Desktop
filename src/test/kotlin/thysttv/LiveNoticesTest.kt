package thysttv

import kotlin.test.Test
import kotlin.test.assertEquals

class LiveNoticesTest {
    private var now = 0L
    private val notices = LiveNotices { now }
    private fun stream(channel: String, id: String, live: Boolean = true) =
        HelixItem(HelixKind.STREAM, id, channel, "A secret title", channel, channel, live = live, gameName = "Chess")
    private fun look(vararg streams: HelixItem) = notices.fresh(streams.toList()).map { it.title }

    @Test fun onlyNewBroadcastsAreNews() {
        assertEquals(emptyList(), look(stream("anna", "1")), "Already live at launch")
        assertEquals(listOf("ben"), look(stream("anna", "1"), stream("ben", "2"), stream("cleo", "3", live = false)))
        assertEquals(emptyList(), look(stream("anna", "1"), stream("ben", "2")))

        now += 5 * 60_000
        assertEquals(emptyList(), look(stream("ben", "4")), "Back after a short drop")
        now += 60 * 60_000
        assertEquals(emptyList(), look(stream("ben", "4")), "The same broadcast after an outage")
        now += 60 * 60_000
        assertEquals(listOf("ben"), look(stream("ben", "5")), "A new broadcast")
    }

    @Test fun theFirstLookCountsEvenWhenNobodyIsLive() {
        assertEquals(emptyList(), look())
        assertEquals(listOf("anna"), look(stream("anna", "1")))
    }

    @Test fun followingSomeoneWhoIsLiveIsNotNews() {
        fun look(followed: Set<String>, vararg streams: HelixItem) = notices.fresh(streams.toList(), followed).map { it.title }
        assertEquals(emptyList(), look(setOf("anna"), stream("anna", "1")))
        assertEquals(listOf("cleo"), look(setOf("anna", "ben"), stream("anna", "1"), stream("ben", "2"), stream("cleo", "3")))
        assertEquals(emptyList(), look(setOf("anna", "ben"), stream("ben", "2")))
    }

    @Test fun hiddenTitlesStayHidden() {
        val one = listOf(stream("anna", "1"))
        assertEquals("anna is live" to "A secret title", LiveNotices.text(one) { false })
        assertEquals("anna is live" to "Chess", LiveNotices.text(one) { true })
        assertEquals("2 channels are live" to "anna, ben", LiveNotices.text(one + stream("ben", "2")) { false })
    }

    @Test fun onlyFavoritesAreAnnouncedIfTheViewerWantsThat() {
        val streams = listOf("1", "2", "3").map { HelixItem(HelixKind.STREAM, "s$it", "c$it", broadcasterId = it, login = "c$it", live = true) }
        val shelf = TwitchShelf(quiet = setOf("2"), favorites = setOf("2", "3"))
        assertEquals(listOf("1", "3"), LiveNotices.wanted(streams, shelf, false).map { it.broadcasterId })
        assertEquals(listOf("3"), LiveNotices.wanted(streams, shelf, true).map { it.broadcasterId })
        assertEquals(emptyList(), LiveNotices.wanted(streams, TwitchShelf(), true))
    }
}
