package thysttv

import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.painter.Painter

/** Finds followed channels that went live since the last look. The first look only learns who is live already. */
internal class LiveNotices(private val clock: () -> Long = { System.nanoTime() / 1_000_000L }) {
    private class Seen(val streamId: String, val at: Long)
    private val seen = HashMap<String, Seen>()
    private var known = emptySet<String>()
    private var looked = false

    /** [followed] are all channels followed on this computer: someone just followed was found live, not told about. */
    fun fresh(live: List<HelixItem>, followed: Set<String> = emptySet()): List<HelixItem> {
        val added = followed - known
        known = followed
        val now = clock()
        val streams = live.filter { it.live && it.broadcasterId.isNotBlank() }.distinctBy { it.broadcasterId }
        // Neither the same broadcast after a network outage nor a stream that drops for a few minutes is news.
        val found = if (!looked) emptyList() else streams.filter { stream ->
            val last = seen[stream.broadcasterId]
            stream.broadcasterId !in added && (last == null || last.streamId != stream.id && now - last.at >= AWAY_MS)
        }
        looked = true
        for (stream in streams) seen[stream.broadcasterId] = Seen(stream.id, now)
        return found
    }

    companion object {
        const val EVERY_MS = 120_000L
        const val AWAY_MS = 15 * 60_000L

        /** Those of [streams] that the viewer wants to be told about. */
        fun wanted(streams: List<HelixItem>, shelf: TwitchShelf, onlyFavorites: Boolean) =
            streams.filter { it.broadcasterId !in shelf.quiet && (!onlyFavorites || it.broadcasterId in shelf.favorites) }

        /** Title and text of the notice. [hidden] is for channels whose titles the Spoiler Shield covers. */
        fun text(streams: List<HelixItem>, hidden: (HelixItem) -> Boolean): Pair<String, String> {
            val only = streams.singleOrNull() ?: return tr("{0} channels are live", streams.size) to streams.joinToString(", ") { it.title }.take(200)
            return tr("{0} is live", only.title) to if (hidden(only)) only.gameName else only.subtitle.take(200)
        }
    }
}

/** The app's mark, drawn rather than bundled, for the window and the notification area. */
internal object AppIcon : Painter() {
    override val intrinsicSize = Size(64f, 64f)
    override fun DrawScope.onDraw() {
        val s = size.minDimension
        val accent = Color(0xFFC1ADFF)
        drawRoundRect(Color(0xFF16171F), cornerRadius = CornerRadius(s * .22f))
        drawLine(accent, Offset(s * .2f, s * .29f), Offset(s * .76f, s * .29f), s * .14f)
        drawLine(accent, Offset(s * .53f, s * .27f), Offset(s * .37f, s * .80f), s * .14f)
        drawCircle(Color(0xFFF5F5FB), s * .08f, Offset(s * .69f, s * .70f))
    }
}
