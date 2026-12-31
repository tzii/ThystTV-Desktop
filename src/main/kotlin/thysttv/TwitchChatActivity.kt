package thysttv

/** A public event seen on the current live chat connection. Never persisted or added to a wallet. */
internal data class TwitchChatActivity(
    val userId: String,
    val room: String,
    val streak: Int? = null,
    val bits: Int? = null,
) {
    companion object {
        private val twitchId = Regex("[1-9][0-9]{0,31}")

        fun from(userId: String?, room: String?, streak: Int? = null, bits: Int? = null): TwitchChatActivity? {
            if (streak == null && bits == null) return null
            if (userId == null || room == null || !twitchId.matches(userId) || !twitchId.matches(room)) return null
            return TwitchChatActivity(userId, room, streak, bits)
        }

        fun recent(lines: List<TwitchChatLine>, viewer: String?, room: String?): TwitchChatActivity? {
            if (viewer.isNullOrBlank() || room.isNullOrBlank()) return null
            var streak: Int? = null
            var bits: Int? = null
            for (line in lines.asReversed()) {
                val event = line.activity ?: continue
                if (line.removed || event.userId != viewer || event.room != room) continue
                streak = streak ?: event.streak
                bits = bits ?: event.bits
                if (streak != null && bits != null) break
            }
            return from(viewer, room, streak, bits)
        }
    }
}

internal fun String?.chatCount(): Int? =
    this?.takeIf { it.isNotEmpty() && it.all { c -> c in '0'..'9' } }?.toIntOrNull()?.takeIf { it > 0 }

internal fun milestoneText(text: String?, viewer: String?, count: Int?): String? = when {
    !text.isNullOrBlank() -> text
    viewer.isNullOrBlank() || count == null -> null
    count == 1 -> tr("{0} shared a watch streak of 1 stream", viewer)
    else -> tr("{0} shared a watch streak of {1} streams", viewer, count)
}

internal fun TwitchChatActivity.description(): String = listOfNotNull(
    streak?.let { if (it == 1) tr("Your last shared streak here · 1 stream") else tr("Your last shared streak here · {0} streams", it) },
    bits?.let { if (it == 1) tr("Your last Cheer here · 1 Bit") else tr("Your last Cheer here · {0} Bits", it) },
).joinToString("  ·  ")
