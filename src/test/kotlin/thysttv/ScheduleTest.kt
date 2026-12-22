package thysttv

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.Density
import androidx.compose.ui.use
import kotlinx.coroutines.runBlocking
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import java.time.ZoneId
import kotlin.test.*

class ScheduleTest {
    private val now = Instant.parse("2026-12-23T12:00:00Z").toEpochMilli()
    private val hour = 3_600_000L
    private fun planned(id: String, startsAt: Long, title: String = "A secret title", login: String = "anna") = PlannedStream(id,
        HelixItem(HelixKind.CHANNEL, "12", login.replaceFirstChar { it.uppercase() }, title, "12", login, url = "https://www.twitch.tv/$login", gameId = "7", gameName = "Chess"), startsAt, startsAt + 2 * hour)

    @Test fun readsThePlansOfThisWeekAndTheNext() = runBlocking {
        var asked = ""
        fun part(id: String, start: String, end: String?, more: String = "") =
            """{"id":"$id","startAt":"$start","endAt":${end?.let { "\"$it\"" }},"title":"Title $id","categories":[{"id":"7","name":"Chess"}],"isCancelled":false$more}"""
        val gql = TwitchGql { body ->
            asked = body
            HelixReply(200, """{"data":{"users":[
                {"id":"12","login":"anna","displayName":"Anna","channel":{"schedule":{"interruption":null,
                    "a":[${part("over", "2026-12-23T08:00:00Z", "2026-12-23T10:00:00Z")},${part("running", "2026-12-23T11:00:00Z", "2026-12-23T13:00:00Z")},
                        ${part("off", "2026-12-24T08:00:00Z", null).replace("false", "true")},${part("open", "2026-12-24T09:00:00Z", null)}],
                    "b":[${part("open", "2026-12-24T09:00:00Z", null)}],"c":[${part("next", "2026-12-30T09:00:00Z", null)}]}}},
                {"id":"13","login":"ben","displayName":"","channel":{"schedule":{"interruption":{"startAt":"2026-12-23T00:00:00Z","endAt":"2026-12-26T00:00:00Z"},
                    "a":[${part("holiday", "2026-12-24T09:00:00Z", null)}],"b":[${part("back", "2026-12-27T09:00:00Z", null)}]}}},
                {"id":"14","login":"cleo","displayName":"Cleo","channel":{"schedule":null}}, null]}}""")
        }
        val found = gql.schedule(listOf("12", "13", "14", "x"), now)
        assertEquals(listOf("running", "open", "back", "next"), found.map { it.id })
        assertEquals("ben", found[2].channel.title)
        assertEquals("Title open" to "Chess", found[1].channel.let { it.subtitle to it.gameName })
        assertTrue("2026-12-22T12:00:00Z" in asked && "2026-12-23T12:00:00Z" in asked && "2026-12-30T12:00:00Z" in asked && "\"x\"" !in asked)
    }

    @Test fun remindsAFewMinutesBeforeUnlessThePlanChanged() = runBlocking {
        val waiting = listOf(planned("due", now + 4 * 60_000), planned("moved", now + 60_000), planned("cancelled", now), planned("missed", now - hour), planned("later", now + hour))
        val asked = mutableListOf<List<String>>()
        val look = Reminders.look(waiting, now) { asked += it; listOf(planned("due", now + 4 * 60_000), planned("moved", now + 5 * hour)) }
        assertEquals(listOf("due"), look.tell.map { it.id })
        assertEquals(listOf("moved" to now + 5 * hour, "later" to now + hour), look.left.map { it.id to it.startsAt })
        assertEquals(listOf(listOf("12")), asked, "One question for all that are due")
        assertEquals(listOf("due", "moved", "cancelled"), Reminders.look(waiting, now) { null }.tell.map { it.id }, "Without an answer what was known counts")
    }

    @Test fun aPartialAnswerIsNoCancellationAndNoSignOut() = runBlocking {
        val partial = """{"errors":[{"message":"service timeout"}],"data":{"users":[{"id":"12","login":"anna","displayName":"Anna","channel":{"schedule":null}}],"video":{"comments":null}}}"""
        val gql = TwitchGql { HelixReply(200, partial) }
        assertEquals(emptyList(), gql.schedule(listOf("12"), now))
        assertFailsWith<HelixException> { gql.schedule(listOf("12"), now, whole = true) }
        assertEquals(emptyList(), gql.comments("42", 0).lines)
        assertFailsWith<HelixException> { gql.comments("42", 0, whole = true) }
        assertNull(assertFailsWith<HelixException> { TwitchGql { HelixReply(401) }.schedule(listOf("12"), now) }.status)
    }

    @Test fun theNoticeKeepsHiddenTitles() {
        val one = listOf(planned("a", now))
        assertTrue(Reminders.text(one) { false }.let { (title, text) -> title.startsWith("Anna starts at ") && text == "A secret title" })
        assertEquals("Chess", Reminders.text(one) { true }.second)
        assertEquals("2 streams start soon", Reminders.text(one + planned("b", now)) { false }.first)
    }

    @Test fun remindersAreKeptAndDamagedOnesDropped() {
        val file = Files.createTempFile("shelf", ".json")
        try {
            val shelf = TwitchShelf().toggleReminder(planned("a", now)).toggleReminder(planned("b", now + hour))
            assertTrue(TwitchShelfStore(file).save(shelf))
            assertEquals(shelf, TwitchShelfStore(file).load())
            Files.writeString(file, Files.readString(file).replace("\"id\":\"a\"", "\"id\":\"\""))
            assertEquals(listOf("b"), TwitchShelfStore(file).load().reminders.map { it.id })
            assertTrue(shelf.toggleReminder(planned("a", 1)).toggleReminder(planned("b", 1)).reminders.isEmpty())
        } finally { Files.delete(file) }
    }

    @Test fun daysAreThoseOfThisPc() {
        val late = planned("late", Instant.parse("2026-12-23T23:30:00Z").toEpochMilli())
        assertEquals("2026-12-24", byDay(listOf(late), ZoneId.of("Europe/Rome")).single().first.toString())
        assertEquals("2026-12-23", byDay(listOf(late), ZoneId.of("UTC")).single().first.toString())
    }

    @OptIn(ExperimentalComposeUiApi::class)
    @Test fun thePageHidesTitlesWhenAsked() {
        val streams = listOf(planned("a", now - hour), planned("b", now + 4 * hour, "Road to 2000", "ben"), planned("c", now + 26 * hour, "Christmas special", "cleo"), planned("d", now + 100 * hour, "", "dora"))
        fun draw(hide: Boolean) = ImageComposeScene(900, 480, Density(1f)) {
            CompositionLocalProvider(LocalClockMillis provides { now }) {
                SchedulePage(streams, listOf(streams[1]), { hide }, {}, {}, Modifier.fillMaxSize().background(LocalLook.current.page))
            }
        }.use { it.render().encodeToData()!!.bytes }
        val shown = draw(false)
        System.getenv("THYSTTV_REVIEW")?.let { Files.write(Path.of(it, "schedule.png"), shown) }
        assertFalse(shown.contentEquals(draw(true)))
    }
}
