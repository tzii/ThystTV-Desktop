package thysttv

import java.nio.file.Files
import kotlin.test.*

class SpoilerRulesTest {
    private val day = 86_400_000L
    private var now = 1_000_000L
    private val stream = HelixItem(HelixKind.STREAM, "1", "Sample Channel", "Racing · Final lap", "35", "sample_channel",
        gameId = "9", gameName = "Racing", live = true)
    private val video = HelixItem(HelixKind.VIDEO, "77", "Who won", "yesterday", "35", "sample_channel")

    @Test fun channelRuleHidesEverythingFromItUntilItExpires() {
        val shield = SpoilerShield(clock = { now })
        assertEquals(SpoilerView(), shield.view(stream, false))
        shield.protect(stream, category = false, days = 1)
        for (item in listOf(stream, video)) assertEquals(SpoilerView(true, true, true), shield.view(item, false))
        assertFalse(shield.view(video.copy(broadcasterId = "36", login = "sample_channel"), false).covered, "The ID decides when both are known")
        now += day + 1
        assertFalse(shield.view(video, false).covered)
    }

    @Test fun revealingOneItemLeavesTheRestHidden() {
        val shield = SpoilerShield(clock = { now })
        shield.protect(video, category = false, days = null)
        shield.toggleReveal(video)
        assertEquals(SpoilerView(true, false, false), shield.view(video, false))
        assertTrue(shield.view(stream, false).hidden)
        shield.protect(video, category = false, days = 3)
        assertTrue(shield.view(video, false).hidden, "Protecting again hides it again")
        assertEquals(1, shield.rules.rules.size, "The same channel keeps one rule")
        assertEquals(now + 3 * day, shield.rules.rules.single().expiresAt)
    }

    @Test fun categoryAndTypedNamesMatchWithoutAnId() {
        val shield = SpoilerShield(clock = { now })
        shield.update(SpoilerRules(listOf(SpoilerRule(true, "", "racing"))))
        assertTrue(shield.view(stream, false).hidden)
        assertFalse(shield.view(video, false).covered, "A video without a known category")
        shield.update(SpoilerRules(listOf(SpoilerRule(false, "", "sample channel"))))
        assertTrue(shield.view(stream, false).hidden, "A display name")
        shield.update(SpoilerRules(listOf(SpoilerRule(false, "", "SAMPLE_CHANNEL"))))
        assertTrue(shield.view(video, false).hidden, "A login")
    }

    @Test fun titlesAndPreviewsAreSeparateAndGamesAreNeverHidden() {
        val shield = SpoilerShield(clock = { now })
        shield.update(SpoilerRules(hideThumbnails = false))
        assertEquals(SpoilerView(true, true, false), shield.view(video, true))
        assertFalse(shield.view(HelixItem(HelixKind.GAME, "9", "Racing"), true).covered)
    }

    @Test fun rulesSurviveARestartAndBadFilesAreIgnored() {
        val dir = Files.createTempDirectory("thysttv-spoilers")
        try {
            val file = dir.resolve("rules.json")
            val store = SpoilerRulesStore(file)
            val keep = SpoilerRule(false, "35", "Sample Channel", "sample_channel", now + day)
            assertTrue(store.save(SpoilerRules(listOf(keep, SpoilerRule(true, "9", "Racing", expiresAt = now - 1)), hideTitles = false)))
            assertEquals(SpoilerRules(listOf(keep), hideTitles = false), store.load(now))
            Files.writeString(file, """{"format":"thysttv-spoiler-rules/1","rules":[{"kind":"channel"},5,{"kind":"other","name":"x"},{"kind":"category","name":"Chess"}]}""")
            assertEquals(listOf("Chess"), store.load(now).rules.map { it.name })
            Files.writeString(file, "{")
            assertEquals(SpoilerRules(), store.load(now))
        } finally { dir.toFile().deleteRecursively() }
    }

    @Test fun remainingTimeRoundsUp() {
        assertEquals("1 hour", timeLeft(1))
        assertEquals("24 hours", timeLeft(day))
        assertEquals("7 days", timeLeft(7 * day - 5))
    }
}
