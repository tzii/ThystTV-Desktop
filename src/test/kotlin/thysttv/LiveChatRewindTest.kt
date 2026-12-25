package thysttv

import java.time.Instant
import kotlin.test.*

class LiveChatRewindTest {
    private var mono = 100_000L
    private var wallNow = 1_700_000_000_000L

    private fun line(
        id: String,
        text: String = id,
        userId: String = "u1",
        ts: Instant? = Instant.ofEpochMilli(wallNow),
        removed: Boolean = false,
    ) = TwitchChatLine(id, userId, "alice", text, ts, null, null, removed = removed)

    private fun state(vararg lines: TwitchChatLine, online: Boolean = true, stopped: Boolean = false, status: String = if (online) "Connected" else "Reconnecting…") =
        TwitchChatState(status, lines.toList(), online = online, stopped = stopped)

    @Test fun replaysMessagesAtExactRewoundTimestampAndSnapsBackOnGoLive() {
        val rewind = LiveChatRewind(clock = { mono }, wall = { wallNow })
        rewind.sync(LiveWindow(100_000, 104_000, 100_000))
        val m1 = line("m1")
        rewind.ingest(state(m1), keepRemoved = false)

        mono += 20_000; wallNow += 20_000
        rewind.sync(LiveWindow(100_000, 124_000, 120_000))
        val m2 = line("m2")
        rewind.ingest(state(m1, m2), keepRemoved = false)

        mono += 20_000; wallNow += 20_000
        rewind.sync(LiveWindow(100_000, 144_000, 140_000))
        val m3 = line("m3")
        val live = state(m1, m2, m3)
        rewind.ingest(live, keepRemoved = false)

        assertEquals(listOf("m1", "m2", "m3"), rewind.snapshot(live, LiveWindow(100_000, 144_000, 140_000)).lines.map { it.id })

        val rewound = LiveWindow(100_000, 144_000, 114_000)
        rewind.sync(rewound)
        assertEquals(listOf("m1"), rewind.snapshot(live, rewound).lines.map { it.id })

        mono += 10_000; wallNow += 10_000
        val advancing = LiveWindow(100_000, 154_000, 124_000)
        rewind.sync(advancing)
        assertEquals(listOf("m1", "m2"), rewind.snapshot(live, advancing).lines.map { it.id })

        val backLive = LiveWindow(100_000, 154_000, 150_000)
        rewind.sync(backLive)
        assertSame(live, rewind.snapshot(live, backLive))
    }

    @Test fun pausedStreamDoesNotSawtoothBetweenHlsSegments() {
        val rewind = LiveChatRewind(clock = { mono }, wall = { wallNow })
        rewind.sync(LiveWindow(0, 4_000, 0))
        val m1 = line("m1")
        rewind.ingest(state(m1), keepRemoved = false)

        mono += 1_000; wallNow += 1_000
        rewind.sync(LiveWindow(0, 5_000, 1_000))
        val m2 = line("m2")
        rewind.ingest(state(m1, m2), keepRemoved = false)

        mono += 30_000; wallNow += 30_000
        val paused1 = LiveWindow(0, 35_000, 500)
        rewind.sync(paused1)
        val live = state(m1, m2)
        assertEquals(listOf("m1"), rewind.snapshot(live, paused1).lines.map { it.id })

        mono += 1_500; wallNow += 1_500
        rewind.sync(paused1)
        assertEquals(listOf("m1"), rewind.snapshot(live, paused1).lines.map { it.id })

        mono += 500; wallNow += 500
        val paused2 = LiveWindow(0, 37_000, 500)
        rewind.sync(paused2)
        assertEquals(listOf("m1"), rewind.snapshot(live, paused2).lines.map { it.id })
    }

    @Test fun fallbackWindowAndLateSegmentStallDoNotSpoilOrFreezeReplay() {
        val rewind = LiveChatRewind(clock = { mono }, wall = { wallNow })
        rewind.sync(LiveWindow(0, 4_000, 0))
        val m1 = line("m1")
        rewind.ingest(state(m1), keepRemoved = false)

        mono += 60_000; wallNow += 60_000
        rewind.sync(LiveWindow(0, 64_000, 60_000))
        val m2 = line("m2")
        val live = state(m1, m2)
        rewind.ingest(live, keepRemoved = false)

        // Rewind 50s back.
        val rewound = LiveWindow(0, 64_000, 14_000)
        rewind.sync(rewound)
        assertTrue(rewind.isRewound(rewound))
        assertEquals(listOf("m1"), rewind.snapshot(live, rewound).lines.map { it.id })

        // Invalid fallback window (e.g., cache-state missing near an ad): must stay rewound at m1!
        val fallback = LiveWindow(14_000, 14_000, 14_000, valid = false)
        rewind.sync(fallback)
        assertTrue(rewind.isRewound(fallback))
        assertEquals(listOf("m1"), rewind.snapshot(live, fallback).lines.map { it.id })

        // Delivery stall: 10s pass, then a late segment advances end by only 2s -> minOf keeps original anchor!
        mono += 10_000; wallNow += 10_000
        val afterStall = LiveWindow(0, 66_000, 15_000)
        rewind.sync(afterStall)
        assertEquals(listOf("m1"), rewind.snapshot(live, afterStall).lines.map { it.id })
    }

    @Test fun moderationEventsCoverOldestLineAndMessagesPast300Lines() {
        val rewind = LiveChatRewind(clock = { mono }, wall = { wallNow })
        rewind.sync(LiveWindow(0, 4_000, 0))
        val rolling = ArrayDeque<TwitchChatLine>()
        for (i in 1..350) {
            mono += 1_000; wallNow += 1_000
            if (rolling.size == 300) rolling.removeFirst()
            rolling.addLast(line("m$i", userId = if (i == 2 || i == 340) "baduser" else "good"))
            rewind.sync(LiveWindow(0, 4_000L + i * 1_000L, i * 1_000L))
            rewind.ingest(TwitchChatState("Connected", rolling.toList(), online = true), keepRemoved = false)
        }

        // Delete the oldest line (m1) and ban baduser (m2 was past the 300-line IRC window!).
        rewind.enqueueModeration(ChatModerationEvent.DeleteMessage("m1"))
        rewind.enqueueModeration(ChatModerationEvent.ClearUser("baduser"))
        val live = TwitchChatState("Connected", rolling.filter { it.userId != "baduser" }, online = true)
        rewind.ingest(live, keepRemoved = false)

        val early = LiveWindow(0, 354_000, 5_000)
        rewind.sync(early)
        assertEquals(listOf("m3", "m4", "m5"), rewind.snapshot(live, early).lines.map { it.id })
    }

    @Test fun prunedOrOverAgeMessagesNeverReturnAsNew() {
        val rewind = LiveChatRewind(clock = { mono }, wall = { wallNow }, maxAgeMillis = 60_000)
        rewind.sync(LiveWindow(0, 64_000, 60_000))
        val ancient = line("ancient", ts = Instant.ofEpochMilli(wallNow - 120_000))
        val recent = line("recent", ts = Instant.ofEpochMilli(wallNow - 5_000))
        val live = state(ancient, recent)
        rewind.ingest(live, keepRemoved = false)
        // Second & third ingests while ancient is still in IRC's 300-line list.
        mono += 1_000; wallNow += 1_000
        rewind.ingest(live, keepRemoved = false)
        mono += 1_000; wallNow += 1_000
        rewind.ingest(live, keepRemoved = false)

        // Advance past recent's maxAge so recent gets pruned while still in live.lines.
        mono += 70_000; wallNow += 70_000
        rewind.ingest(live, keepRemoved = false)
        mono += 1_000; wallNow += 1_000
        rewind.ingest(live, keepRemoved = false)

        val rewound = LiveWindow(0, 136_000, 100_000)
        rewind.sync(rewound)
        assertTrue(rewind.snapshot(live, rewound).lines.isEmpty())
    }

    @Test fun togglingKeepRemovedOffDropsPreviouslyMarkedLinesAndPreservesStoppedState() {
        val rewind = LiveChatRewind(clock = { mono }, wall = { wallNow })
        rewind.sync(LiveWindow(0, 4_000, 0))
        val a = line("a")
        val b = line("b")
        rewind.ingest(state(a, b), keepRemoved = true)
        rewind.enqueueModeration(ChatModerationEvent.DeleteMessage("a"))
        rewind.ingest(state(a.copy(removed = true), b), keepRemoved = true)

        mono += 30_000; wallNow += 30_000
        val rewound = LiveWindow(0, 34_000, 2_000)
        rewind.sync(rewound)
        assertEquals(listOf(true, false), rewind.snapshot(state(a.copy(removed = true), b), rewound).lines.map { it.removed })

        // Turning Removed messages off drops 'a' immediately.
        rewind.resetConnection(keepRemoved = false)
        assertEquals(listOf("b"), rewind.snapshot(state(b), rewound).lines.map { it.id })

        // Connection stopped error is preserved in replay so Retry stays available.
        val stopped = state(b, online = false, stopped = true, status = "Connection lost.")
        val shown = rewind.snapshot(stopped, rewound)
        assertTrue(shown.stopped)
        assertEquals("Connection lost.", shown.status)
        assertEquals(listOf("b"), shown.lines.map { it.id })
    }

    @Test fun ircRoomsUseUniqueNoticeIdsAcrossRestarts() {
        val first = IrcRoom("chan", keepRemoved = true)
        val second = IrcRoom("chan", keepRemoved = true)
        first.apply(parseIrc(":tmi.twitch.tv CLEARCHAT #chan")!!)
        second.apply(parseIrc(":tmi.twitch.tv CLEARCHAT #chan")!!)
        assertNotEquals(first.snapshot().single().id, second.snapshot().single().id)
    }

    @Test fun replayChatArrivalsStayVisibleWhenReplayingPreviouslySeenLines() {
        var now = 0L
        val liveArrivals = ChatArrivals { now }
        val m1 = line("m1")
        liveArrivals.see(listOf(m1))
        now += 15_000
        assertTrue(liveArrivals.gone("m1"))

        val replayArrivals = ChatArrivals { now }
        replayArrivals.see(listOf(m1), resetOnRewind = true)
        assertFalse(replayArrivals.gone("m1"), "Freshly replayed message must not start faded out")
        // Seeking earlier removes m1 from replayArrivals so revisiting it later shows it freshly again.
        now += 15_000
        assertTrue(replayArrivals.gone("m1"))
        replayArrivals.see(emptyList(), resetOnRewind = true)
        replayArrivals.see(listOf(m1), resetOnRewind = true)
        assertFalse(replayArrivals.gone("m1"))
    }

    @Test fun initialRecentMessagesAndEarlyRewindNotice() {
        val rewind = LiveChatRewind(clock = { mono }, wall = { wallNow })
        rewind.sync(LiveWindow(0, 64_000, 60_000))
        val old1 = line("old1", ts = Instant.ofEpochMilli(wallNow - 20_000))
        val old2 = line("old2", ts = Instant.ofEpochMilli(wallNow - 10_000))
        val live = state(old1, old2)
        rewind.ingest(live, keepRemoved = false)

        val mid = LiveWindow(0, 64_000, 45_000)
        rewind.sync(mid)
        assertEquals(listOf("old1"), rewind.snapshot(live, mid).lines.map { it.id })

        val tooEarly = LiveWindow(0, 64_000, 10_000)
        rewind.sync(tooEarly)
        val shown = rewind.snapshot(live, tooEarly)
        assertTrue(shown.lines.isEmpty())
        assertFalse(shown.online)
        assertEquals(tr("No chat was saved for this part of the stream."), shown.status)
    }

    @Test fun theDelayAlsoCountsWhileRewound() {
        var delay = 0L
        val rewind = LiveChatRewind(clock = { mono }, wall = { wallNow }, delay = { delay })
        var live = state()
        for (n in 1..4) {
            rewind.sync(LiveWindow(0, n * 10_000L, n * 10_000L - 4_000))
            live = state(*(1..n).map { line("m$it") }.toTypedArray())
            rewind.ingest(live, keepRemoved = false)
            mono += 10_000; wallNow += 10_000
        }
        val back = LiveWindow(0, 50_000, 26_500)
        rewind.sync(back)
        assertEquals(listOf("m1", "m2", "m3"), rewind.snapshot(live, back).lines.map { it.id })
        delay = 10_000
        assertEquals(listOf("m1", "m2"), rewind.snapshot(live, back).lines.map { it.id })
    }

    @Test fun aSmallStepBackDoesNotSwitchBackAndForth() {
        val rewind = LiveChatRewind(clock = { mono }, wall = { wallNow })
        val window = LiveWindow(0, 100_000, 90_500, wentBack = true)
        repeat(5) {
            rewind.sync(window)
            assertTrue(rewind.isRewound(window))
            mono += 500
        }
        val caughtUp = LiveWindow(0, 102_000, 94_000)
        rewind.sync(caughtUp)
        assertFalse(rewind.isRewound(caughtUp))
    }
}
