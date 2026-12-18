package thysttv

/** A published, public Twitch recording verified to belong to the same live stream ID. */
internal data class TwitchLiveArchive(val item: HelixItem, val streamId: String, val durationMillis: Long) {
    /** These offsets are against the latest published archive duration, not Twitch live latency. */
    fun covers(backMillis: Long): Boolean = backMillis > 0 && durationMillis >= backMillis

    fun startMillis(backMillis: Long?): Long =
        if (backMillis == null) 0L else (durationMillis - backMillis.coerceAtLeast(1_000L)).coerceAtLeast(0L)
}

private val twitchDurationSyntax = Regex("(?:(\\d{1,3})h)?(?:(\\d{1,2})m)?(?:(\\d{1,2})s)?")

internal fun parseTwitchVodDuration(text: String?): Long? {
    val match = text?.let(twitchDurationSyntax::matchEntire) ?: return null
    val hours = match.groups[1]?.value?.toLong() ?: 0L
    val minutes = match.groups[2]?.value?.toLong() ?: 0L
    val seconds = match.groups[3]?.value?.toLong() ?: 0L
    if (minutes > 59 || seconds > 59) return null
    return ((hours * 3600 + minutes * 60 + seconds) * 1000).takeIf { it in 1..TWITCH_MAX_RESUME_MS }
}
