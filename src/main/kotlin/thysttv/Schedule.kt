package thysttv

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import kotlinx.serialization.json.*
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/** A stream a channel has announced on Twitch. [channel] carries its title and category like a stream does. */
internal data class PlannedStream(val id: String, val channel: HelixItem, val startsAt: Long, val endsAt: Long?) {
    fun remindable(now: Long) = startsAt - Reminders.EARLY_MS > now
    /** Whether it isn't over yet. Without an end it counts as an hour. */
    fun lasts(now: Long) = (endsAt ?: (startsAt + 3_600_000)) > now

    fun json() = buildJsonObject {
        put("id", id)
        put("channel", helixItemJson(channel))
        put("starts", startsAt)
        endsAt?.let { put("ends", it) }
    }

    companion object {
        /** The file can be edited by hand, so this is checked like an answer of Twitch. */
        fun of(element: JsonElement): PlannedStream? {
            val row = element as? JsonObject ?: return null
            fun time(key: String) = (row[key] as? JsonPrimitive)?.longOrNull?.takeIf { it in 1..MOST_TIME }
            return PlannedStream(
                (row["id"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.takeIf { it.length in 1..MOST_ID } ?: return null,
                row["channel"]?.let(::helixItem)?.takeIf { it.kind == HelixKind.CHANNEL && it.broadcasterId.isNotBlank() } ?: return null,
                time("starts") ?: return null, time("ends"),
            )
        }
        const val MOST_ID = 400
        private const val MOST_TIME = 4_102_444_800_000L
    }
}

/** Tells a few minutes before a planned stream begins. */
internal object Reminders {
    const val EARLY_MS = 5 * 60_000L
    const val EVERY_MS = 20_000L
    /** Later than this it is no news, for example when the PC was off. */
    const val LATE_MS = 30 * 60_000L

    /** What is left to wait for, and what to tell now. */
    class Look(val left: List<PlannedStream>, val tell: List<PlannedStream>)

    /**
     * Plans change, so the channels are asked again before anything is said, all at once: [ask] gives their plans, or
     * null when Twitch doesn't answer. Then what was known counts.
     */
    suspend fun look(waiting: List<PlannedStream>, now: Long, ask: suspend (channelIds: List<String>) -> List<PlannedStream>?): Look {
        val due = waiting.filter { !it.remindable(now) && now <= it.startsAt + LATE_MS }
        val plans = if (due.isEmpty()) null else ask(due.map { it.channel.id }.distinct())
        val left = ArrayList<PlannedStream>()
        val tell = ArrayList<PlannedStream>()
        for (known in waiting) {
            if (known.remindable(now)) { left += known; continue }
            if (known !in due) continue
            val current = if (plans == null) known else plans.find { it.id == known.id } ?: continue
            if (current.remindable(now)) left += current else tell += current
        }
        return Look(left, tell)
    }

    fun text(streams: List<PlannedStream>, hidden: (HelixItem) -> Boolean): Pair<String, String> {
        val only = streams.singleOrNull() ?: return tr("{0} streams start soon", streams.size) to
            streams.joinToString(", ") { "${it.channel.title} ${clock(it.startsAt)}" }.take(200)
        return tr("{0} starts at {1}", only.channel.title, clock(only.startsAt)) to
            if (hidden(only.channel)) only.channel.gameName else only.channel.subtitle.ifBlank { only.channel.gameName }
    }
}

private val hourAndMinute = DateTimeFormatter.ofPattern("HH:mm")
private fun clock(millis: Long) = hourAndMinute.format(Instant.ofEpochMilli(millis).atZone(ZoneId.systemDefault()))

/** Under the days on which they begin, on the clock of this PC. */
internal fun byDay(streams: List<PlannedStream>, zone: ZoneId = ZoneId.systemDefault()): List<Pair<LocalDate, List<PlannedStream>>> =
    streams.sortedBy { it.startsAt }.groupBy { Instant.ofEpochMilli(it.startsAt).atZone(zone).toLocalDate() }.toList()

@Composable
internal fun SchedulePage(
    streams: List<PlannedStream>, reminders: List<PlannedStream>, hidden: (HelixItem) -> Boolean,
    onRemind: (PlannedStream) -> Unit, onChannel: (HelixItem) -> Unit, modifier: Modifier,
) {
    val look = LocalLook.current
    val time = LocalClockMillis.current
    // An open page moves on with the clock.
    val now by produceState(time(), time) { while (true) { delay(15_000); value = time() } }
    val today = Instant.ofEpochMilli(now).atZone(ZoneId.systemDefault()).toLocalDate()
    val coming = streams.filter { it.lasts(now) }
    val days = remember(coming) { byDay(coming) }
    LazyColumn(modifier.fillMaxWidth(), contentPadding = PaddingValues(bottom = 24.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        for ((day, planned) in days) {
            item(day.toString()) {
                Text(when (day) {
                    today -> tr("Today")
                    today.plusDays(1) -> tr("Tomorrow")
                    else -> day.format(shortDay)
                }, Modifier.padding(top = 12.dp, bottom = 4.dp), color = look.text, style = ThystType.title)
            }
            items(planned, key = { "${it.channel.id} ${it.id}" }) { stream ->
                val channel = stream.channel
                Row(
                    Modifier.fillMaxWidth().clip(ThystShape.sm).background(look.card)
                        .clickable(onClickLabel = tr("Open the channel")) { onChannel(channel) }.padding(horizontal = 12.dp, vertical = 9.dp),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Column(Modifier.width(48.dp)) {
                        Text(clock(stream.startsAt), color = look.text, style = ThystType.tabular, maxLines = 1)
                        stream.endsAt?.let { Text(clock(it), color = look.quiet, style = ThystType.caption, maxLines = 1) }
                    }
                    TChannelAvatar(channel.title, login = channel.login)
                    Column(Modifier.weight(1f)) {
                        Text(channel.title, color = look.text, style = ThystType.body, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        val shownTitle = if (hidden(channel)) tr("Title hidden") else channel.subtitle
                        if (shownTitle.isNotBlank() || channel.gameName.isNotBlank()) Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            if (shownTitle.isNotBlank()) Text(shownTitle, Modifier.weight(1f, fill = false), color = look.quiet, style = ThystType.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            if (channel.gameName.isNotBlank()) Text(channel.gameName, color = look.quiet, style = ThystType.caption, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    }
                    if (stream.remindable(now)) {
                        val on = reminders.any { it.id == stream.id }
                        val says = if (on) tr("Don’t remind me") else tr("Remind me 5 minutes before, if ThystTV is running")
                        THint(says) { TIconButton(if (on) TIcon.Bell else TIcon.BellOff, says, active = on, size = 32.dp, iconSize = 16.dp) { onRemind(stream) } }
                    } else if (stream.startsAt <= now) Text(tr("Now"), color = look.quiet, style = ThystType.caption)
                }
            }
        }
    }
}
