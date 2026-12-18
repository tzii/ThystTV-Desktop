package thysttv

import kotlin.test.Test
import kotlin.test.assertEquals

class SyntheticChatTimelineTest {
    @Test
    fun jumpToLatestPreservesBurstArrivalsWhenRateChangedWhileAway() {
        val chat = SyntheticChatTimeline(10_000L)
        chat.recordThrough(13, 10_020, 20)
        chat.publish()
        // The user scrolls away, a burst arrives, then the feed drops to 2/s.
        chat.recordThrough(23, 10_220, 20)
        chat.recordThrough(24, 10_720, 500)
        assertEquals(13L, chat.visibleId)
        assertEquals(10_020L, chat.visibleTimeMillis(13))
        assertEquals(24L, chat.publish())
        assertEquals(10_040L, chat.visibleTimeMillis(14))
        assertEquals(10_220L, chat.visibleTimeMillis(23))
        assertEquals(10_720L, chat.visibleTimeMillis(24))
    }

    @Test
    fun wrappedPendingBufferCannotChangeFrozenRows() {
        val chat = SyntheticChatTimeline(10_000L)
        // Simulate more than a full ring of arrivals during a long freeze.
        chat.recordThrough(142, 12_600, 20)
        assertEquals(12L, chat.visibleId)
        assertEquals(10_000L, chat.visibleTimeMillis(12))
        assertEquals(9_500L, chat.visibleTimeMillis(11))
        assertEquals(142L, chat.publish())
        assertEquals(10_220L, chat.visibleTimeMillis(23))
        assertEquals(12_600L, chat.visibleTimeMillis(142))
        assertEquals(142L, chat.publish())
    }
}
