package thysttv

import androidx.compose.foundation.layout.*
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/** Controls that concern the channel rather than the picture: other live channels, following, saving, clips and spoilers. */
@Composable
internal fun ChannelControls(account: TwitchAccountState, play: TwitchPlay, settings: DesktopSettings, onPage: () -> Unit, onTwitchChat: () -> Unit) {
    val item = play.item
    if (play.live || play.returnLive != null) LiveSwitcher(account, item, settings)
    if (item.broadcasterId.isNotBlank()) {
        val following = account.shelf.isFollowing(item)
        Choice(if (following) "Following ✓" else "Follow", false, if (following) "Stop following on this PC" else "Follow on this PC") { account.toggleFollow(item) }
        if (item.login.isNotBlank()) Choice("Channel page", false, "Close the player and open this channel’s videos, clips and details", onPage)
    }
    if (item.kind == HelixKind.VIDEO && play.returnLive == null || play.clip)
        Choice(if (account.shelf.isSaved(item)) "Saved ✓" else "Save", false) { account.toggleSaved(item) }
    val recording = if (play.live) account.downloads.all.firstOrNull { it.live && it.active && it.item.login == item.login } else null
    if (recording != null) Choice("Stop recording", true) { account.downloads.stop(recording) }
    else Choice(if (play.live) "Record" else "Download", false, if (play.live) "Record this stream" else "Download this video") { account.downloading = item }
    if (play.live) {
        var listing by remember { mutableStateOf(false) }
        Choice("Viewers", false, "See who is in the chat") { listing = true }
        if (listing) ViewerListDialog(item.login) { listing = false }
        if (item.login.isNotBlank()) Choice("Twitch chat", false, "Open Twitch’s own chat, for voting and Channel Points", onTwitchChat)
    }
    val session = account.session
    if (play.live && session != null && CLIP_SCOPE in session.scopes && item.broadcasterId.isNotBlank()) {
        var clipping by remember { mutableStateOf(false) }
        Choice("Clip", false, "Create a clip") { clipping = true }
        if (clipping) ClipDialog(session, item) { clipping = false }
    }
    var spoilers by remember { mutableStateOf(false) }
    Box {
        val view = account.shield.view(item, settings.spoilerShield)
        Choice("Spoilers", view.covered, "Spoiler choices for this channel") { spoilers = true }
        SpoilerMenu(account.shield, item, view, spoilers) { spoilers = false }
    }
}

/** Change channel without leaving the player. */
@Composable
private fun LiveSwitcher(account: TwitchAccountState, current: HelixItem, settings: DesktopSettings) {
    var open by remember { mutableStateOf(false) }
    Box {
        Choice("Channels", false, "Switch to another live channel") { account.refreshLive(); open = true }
        DropdownMenu(open, { open = false }, Modifier.widthIn(min = 260.dp, max = 340.dp).heightIn(max = 420.dp)) {
            val rows = account.liveNow.filter { it.broadcasterId != current.broadcasterId }
            Text(when {
                account.loadingLive && rows.isEmpty() -> "Loading live channels…"
                rows.isEmpty() -> "No other channels are live right now."
                account.livePopular -> "Popular now"
                else -> "Live channels you follow"
            }, Modifier.padding(horizontal = 12.dp, vertical = 8.dp), fontSize = 12.sp)
            for (item in rows) DropdownMenuItem({
                Column {
                    Text(item.title, fontSize = 14.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    val viewers = item.viewers?.takeUnless { account.shield.view(item, settings.spoilerShield).title }?.let { "$it viewers" }
                    Text(listOfNotNull(item.gameName.ifBlank { null }, viewers).joinToString(" · "), color = LocalLook.current.quiet, fontSize = 12.sp,
                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }, { open = false; account.play(item) })
        }
    }
}
