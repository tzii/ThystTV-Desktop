package thysttv

import androidx.compose.foundation.layout.*
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

private val WatchBack = listOf(word("30 seconds") to 30_000L, word("1 minute") to 60_000L, word("3 minutes") to 180_000L, word("5 minutes") to 300_000L)

/** Clean, uniform channel & stream header actions: Follow, Record/Download, and one unified overflow menu. */
@Composable
internal fun PlayerHeaderActions(
    account: TwitchAccountState,
    play: TwitchPlay,
    settings: DesktopSettings,
    onPage: () -> Unit,
    onTwitchChat: () -> Unit,
    /** Goes back by so many milliseconds, or to the start of the stream without a number. */
    onWatchBack: ((Long?) -> Unit)? = null,
    onGoLive: (() -> Unit)? = null,
    onTwitchPlayer: (() -> Unit)? = null,
    onTwitchWebsite: (() -> Unit)? = null,
    /** Opens other streams beside this one. */
    onSeveral: (() -> Unit)? = null,
    onPicture: (() -> Unit)? = null,
    /** Where a recording is, for a link to that moment. */
    position: () -> Long? = { null },
    sharedMillis: Long? = null,
    onShared: () -> Unit = {},
) {
    val item = play.item
    var listingViewers by remember { mutableStateOf(false) }
    var clipping by remember { mutableStateOf(false) }
    var switchingLive by remember { mutableStateOf(false) }
    var goingBack by remember { mutableStateOf(false) }
    var moreOpen by remember { mutableStateOf(false) }
    var spoilers by remember { mutableStateOf(false) }

    if (listingViewers) ViewerListDialog(item.login) { listingViewers = false }
    val session = account.session
    val canClip = play.live && session != null && CLIP_SCOPE in session.scopes && item.broadcasterId.isNotBlank()
    if (clipping && session != null) ClipDialog(session, item) { clipping = false }

    sharedMillis?.let {
        TButton(tr("Continue {0}", clockText(it)), ButtonVariant.Primary, compact = true, onClick = onShared)
    }
    onGoLive?.let {
        TButton(tr("Go live"), ButtonVariant.Danger, compact = true, onClick = it)
    }

    if (item.broadcasterId.isNotBlank()) {
        val following = account.isFollowing(item)
        TButton(
            label = if (following) tr("Following") else tr("Follow"),
            variant = ButtonVariant.Subtle,
            icon = if (following) TIcon.HeartFilled else TIcon.Heart,
            active = false,
            compact = true,
            description = if (account.followsOnTwitch(item)) tr("Unfollow on Twitch ↗") else if (following) tr("Stop following on this PC") else tr("Follow on this PC"),
        ) { account.toggleFollow(item) }
        account.favorite(item)?.let { favorite ->
            val label = if (favorite) tr("Remove from favorites") else tr("Add to favorites")
            THint(label, below = true) { TIconButton(if (favorite) TIcon.StarFilled else TIcon.Star, label, active = favorite, size = 32.dp, iconSize = 16.dp) { account.toggleFavorite(item) } }
        }
    }

    val recording = if (play.live) account.downloads.all.firstOrNull { it.live && it.active && it.item.login == item.login } else null
    if (recording != null) {
        TButton(tr("Stop recording"), ButtonVariant.Danger, icon = TIcon.Record, compact = true) { account.downloads.stop(recording) }
    } else {
        TButton(
            label = if (play.live) tr("Record") else tr("Download"),
            variant = ButtonVariant.Subtle,
            icon = if (play.live) TIcon.Record else TIcon.Downloads,
            compact = true,
            description = if (play.live) tr("Record this stream") else tr("Download this video"),
        ) { account.downloading = item }
    }

    onSeveral?.let { TIconButton(TIcon.Tiles, tr("Watch several streams at once"), size = 32.dp, iconSize = 16.dp, onClick = it) }

    val view = account.shield.view(item, settings.spoilerShield)
    Box {
        TIconButton(
            icon = TIcon.More,
            contentDescription = tr("More channel and stream actions"),
            active = view.covered,
            size = 32.dp,
            iconSize = 16.dp,
        ) { moreOpen = true }
        DropdownMenu(moreOpen, { moreOpen = false }) {
            if (play.live || play.returnLive != null) {
                DropdownMenuItem({ Text(tr("Switch live channel…")) }, { moreOpen = false; account.refreshLive(); switchingLive = true })
            }
            if (item.kind == HelixKind.VIDEO && play.returnLive == null || play.clip) {
                val saved = account.shelf.isSaved(item)
                DropdownMenuItem({ Text(if (saved) tr("Remove from Saved") else tr("Save for later")) }, { moreOpen = false; account.toggleSaved(item) })
            }
            if (item.broadcasterId.isNotBlank() && item.login.isNotBlank()) {
                DropdownMenuItem({ Text(tr("Open channel page")) }, { moreOpen = false; onPage() })
            }
            if (play.live) {
                DropdownMenuItem({ Text(tr("Viewers in chat")) }, { moreOpen = false; listingViewers = true })
                if (item.login.isNotBlank()) DropdownMenuItem({ Text(tr("Open Twitch chat (voting / points)")) }, { moreOpen = false; onTwitchChat() })
            }
            if (canClip) {
                DropdownMenuItem({ Text(tr("Create clip…")) }, { moreOpen = false; clipping = true })
            }
            linkTo(item)?.let { DropdownMenuItem({ Text(tr("Copy link")) }, { moreOpen = false; writeClipboard(linkTo(item, position()) ?: it) }) }
            onPicture?.let { DropdownMenuItem({ Text(tr("Save a picture")) }, { moreOpen = false; it() }) }
            onWatchBack?.let {
                DropdownMenuItem({ Text(tr("Watch the last…")) }, { moreOpen = false; goingBack = true })
                DropdownMenuItem({ Text(tr("Watch from beginning")) }, { moreOpen = false; it(null) })
            }
            onTwitchPlayer?.let { DropdownMenuItem({ Text(tr("Open in Twitch’s player")) }, { moreOpen = false; it() }) }
            onTwitchWebsite?.let {
                DropdownMenuItem({ Text(if (play.live) tr("Continue on Twitch for streaks and Bits") else tr("Continue on twitch.tv")) },
                    { moreOpen = false; it() })
            }
            HorizontalDivider()
            DropdownMenuItem(
                text = { Text(if (view.covered) tr("Spoiler Shield active…") else tr("Spoiler Shield for channel…")) },
                onClick = { moreOpen = false; spoilers = true },
            )
        }
        SpoilerMenu(account.shield, item, view, spoilers) { spoilers = false }
        DropdownMenu(goingBack, { goingBack = false }) {
            for ((label, back) in WatchBack) DropdownMenuItem({ Text(tr(label)) }, { goingBack = false; onWatchBack?.invoke(back) })
        }
        DropdownMenu(switchingLive, { switchingLive = false }, Modifier.widthIn(min = 260.dp, max = 340.dp).heightIn(max = 420.dp)) {
            val rows = account.liveNow.filter { it.broadcasterId != item.broadcasterId }
            Text(
                when {
                    account.loadingLive && rows.isEmpty() -> tr("Loading live channels…")
                    rows.isEmpty() -> tr("No other channels are live right now.")
                    account.livePopular -> tr("Popular now")
                    else -> tr("Live channels you follow")
                },
                Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                color = LocalLook.current.quiet,
                style = ThystType.caption,
            )
            for (liveItem in rows) DropdownMenuItem({
                Column {
                    Text(liveItem.title, style = ThystType.cardTitle, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    val viewers = liveItem.viewers?.takeUnless { account.shield.view(liveItem, settings.spoilerShield).title }?.let { tr("{0} viewers", compactCount(it)) }
                    Text(
                        listOfNotNull(liveItem.gameName.ifBlank { null }, viewers).joinToString(" · "),
                        color = LocalLook.current.quiet,
                        style = ThystType.caption,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }, { switchingLive = false; account.play(liveItem) })
        }
    }
}

/** Controls that concern the channel rather than the picture: primary Follow/Record + clean More menu. */
@Composable
internal fun ChannelControls(account: TwitchAccountState, play: TwitchPlay, settings: DesktopSettings, onPage: () -> Unit, onTwitchChat: () -> Unit) {
    val item = play.item
    var listingViewers by remember { mutableStateOf(false) }
    var clipping by remember { mutableStateOf(false) }
    var moreOpen by remember { mutableStateOf(false) }
    var spoilers by remember { mutableStateOf(false) }

    if (listingViewers) ViewerListDialog(item.login) { listingViewers = false }
    val session = account.session
    val canClip = play.live && session != null && CLIP_SCOPE in session.scopes && item.broadcasterId.isNotBlank()
    if (clipping && session != null) ClipDialog(session, item) { clipping = false }

    if (play.live || play.returnLive != null) LiveSwitcher(account, item, settings)

    if (item.broadcasterId.isNotBlank()) {
        val following = account.isFollowing(item)
        TButton(
            label = if (following) tr("Following") else tr("Follow"),
            variant = ButtonVariant.Subtle,
            icon = if (following) TIcon.HeartFilled else TIcon.Heart,
            active = false,
            compact = true,
            description = if (account.followsOnTwitch(item)) tr("Unfollow on Twitch ↗") else if (following) tr("Stop following on this PC") else tr("Follow on this PC"),
        ) { account.toggleFollow(item) }
    }

    if (item.kind == HelixKind.VIDEO && play.returnLive == null || play.clip) {
        val saved = account.shelf.isSaved(item)
        TButton(
            label = if (saved) tr("Saved") else tr("Save"),
            variant = ButtonVariant.Subtle,
            icon = TIcon.Saved,
            active = saved,
            compact = true,
        ) { account.toggleSaved(item) }
    }

    val recording = if (play.live) account.downloads.all.firstOrNull { it.live && it.active && it.item.login == item.login } else null
    if (recording != null) {
        TButton(tr("Stop recording"), ButtonVariant.Danger, icon = TIcon.Record, compact = true) { account.downloads.stop(recording) }
    } else {
        TButton(
            label = if (play.live) tr("Record") else tr("Download"),
            variant = ButtonVariant.Subtle,
            icon = if (play.live) TIcon.Record else TIcon.Downloads,
            compact = true,
            description = if (play.live) tr("Record this stream") else tr("Download this video"),
        ) { account.downloading = item }
    }

    val view = account.shield.view(item, settings.spoilerShield)
    Box {
        TButton(
            label = tr("Channel"),
            variant = ButtonVariant.Ghost,
            icon = TIcon.More,
            active = view.covered,
            compact = true,
            description = tr("More channel actions"),
        ) { moreOpen = true }
        DropdownMenu(moreOpen, { moreOpen = false }) {
            if (item.broadcasterId.isNotBlank() && item.login.isNotBlank()) {
                DropdownMenuItem({ Text(tr("Open channel page")) }, { moreOpen = false; onPage() })
            }
            if (play.live) {
                DropdownMenuItem({ Text(tr("Viewers in chat")) }, { moreOpen = false; listingViewers = true })
                if (item.login.isNotBlank()) DropdownMenuItem({ Text(tr("Open Twitch chat (voting / points)")) }, { moreOpen = false; onTwitchChat() })
            }
            if (canClip) {
                DropdownMenuItem({ Text(tr("Create clip…")) }, { moreOpen = false; clipping = true })
            }
            HorizontalDivider()
            DropdownMenuItem(
                text = { Text(if (view.covered) tr("Spoiler Shield active…") else tr("Spoiler Shield for channel…")) },
                onClick = { moreOpen = false; spoilers = true },
            )
        }
        SpoilerMenu(account.shield, item, view, spoilers) { spoilers = false }
    }
}

/** Change channel without leaving the player. */
@Composable
private fun LiveSwitcher(account: TwitchAccountState, current: HelixItem, settings: DesktopSettings) {
    var open by remember { mutableStateOf(false) }
    Box {
        TButton(tr("Channels"), ButtonVariant.Subtle, icon = TIcon.Channels, trailingIcon = TIcon.ChevronDown, compact = true, description = tr("Switch to another live channel")) {
            account.refreshLive()
            open = true
        }
        DropdownMenu(open, { open = false }, Modifier.widthIn(min = 260.dp, max = 340.dp).heightIn(max = 420.dp)) {
            val rows = account.liveNow.filter { it.broadcasterId != current.broadcasterId }
            Text(
                when {
                    account.loadingLive && rows.isEmpty() -> tr("Loading live channels…")
                    rows.isEmpty() -> tr("No other channels are live right now.")
                    account.livePopular -> tr("Popular now")
                    else -> tr("Live channels you follow")
                },
                Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                color = LocalLook.current.quiet,
                style = ThystType.caption,
            )
            for (item in rows) DropdownMenuItem({
                Column {
                    Text(item.title, style = ThystType.cardTitle, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    val viewers = item.viewers?.takeUnless { account.shield.view(item, settings.spoilerShield).title }?.let { tr("{0} viewers", compactCount(it)) }
                    Text(
                        listOfNotNull(item.gameName.ifBlank { null }, viewers).joinToString(" · "),
                        color = LocalLook.current.quiet,
                        style = ThystType.caption,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }, { open = false; account.play(item) })
        }
    }
}
