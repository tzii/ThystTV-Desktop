package thysttv

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.input.key.*
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import java.net.URI
import java.text.NumberFormat
import java.time.Instant
import java.util.Locale

/** Rows of a list and where it goes on, if it does. */
internal class CatalogRows(val items: List<HelixItem>, val next: String? = null)

/** Something to choose from a menu. [code] is Twitch's name for it. */
internal interface BrowseChoice { val label: String }
internal enum class StreamOrder(override val label: String, val code: String) : BrowseChoice {
    Most("Most viewers", "VIEWER_COUNT"), Fewest("Fewest viewers", "VIEWER_COUNT_ASC"), Recent("Recently started", "RECENT")
}
internal enum class VideoOrder(override val label: String, val code: String) : BrowseChoice {
    Newest("Newest first", "TIME"), Oldest("Oldest first", "TIME_ASC"), Views("Most viewed", "VIEWS")
}
internal enum class VideoType(override val label: String, val code: String?) : BrowseChoice {
    All("All videos", null), Broadcasts("Past broadcasts", "ARCHIVE"), Highlights("Highlights", "HIGHLIGHT"), Uploads("Uploads", "UPLOAD")
}
internal enum class ClipPeriod(override val label: String, val code: String) : BrowseChoice {
    Day("Top of the day", "LAST_DAY"), Week("Top of the week", "LAST_WEEK"), Month("Top of the month", "LAST_MONTH"), All("Top of all time", "ALL_TIME")
}
internal enum class ChannelOrder(override val label: String) : BrowseChoice {
    Followed("Recently followed"), Name("Name"), LastLive("Last live")
}

/** How a list is sorted and narrowed down. Each list uses the parts that fit it. */
internal data class BrowseOptions(
    val streams: StreamOrder = StreamOrder.Most,
    val languages: Set<String> = emptySet(),
    val tags: Set<String> = emptySet(),
    val videos: VideoOrder = VideoOrder.Newest,
    val type: VideoType = VideoType.All,
    val clips: ClipPeriod = ClipPeriod.All,
    val channels: ChannelOrder = ChannelOrder.Followed,
)

internal const val MAX_TAGS = 10
/** Twitch takes tags of up to 25 letters and digits. */
internal val streamTag = Regex("[\\p{L}\\p{N}]{1,25}")

/** Twitch's language codes with their English names. */
internal val streamLanguages: Map<String, String> = ("AR ASL BG CA CS DA DE EL EN ES FI FR HI HU ID IT JA KO MS NL NO PL PT RO RU SK SV TH TL TR UK VI ZH ZH_HK OTHER").split(' ')
    .associateWith { code ->
        when (code) {
            "ASL" -> "American Sign Language"
            "ZH_HK" -> "Cantonese"
            "OTHER" -> "Other"
            else -> Locale.of(code.lowercase()).getDisplayLanguage(Locale.ENGLISH)
        }
    }.toList().sortedBy { if (it.first == "OTHER") "~" else it.second }.toMap()

internal class ChannelPanel(val title: String, val text: String, val picture: String, val link: String?)
internal class ChannelAbout(
    val channel: HelixItem, val description: String, val followers: Long?, val created: Instant?, val lastLive: Instant?, val role: String?,
    val links: List<Pair<String, String>>, val panels: List<ChannelPanel>,
    /** Name in addresses and shown name. */
    val team: Pair<String, String>?,
)

internal fun counted(amount: Number): String = NumberFormat.getIntegerInstance().format(amount)

/** How long something lasts or has been running, like 3:05:09 or 12:40. */
internal fun length(millis: Long): String {
    val seconds = millis.coerceAtLeast(0) / 1000
    val rest = "%02d:%02d".format(Locale.ROOT, seconds / 60 % 60, seconds % 60)
    return if (seconds >= 3600) "${seconds / 3600}:$rest" else rest.removePrefix("0")
}

/** Twitch deletes recordings after one to eight weeks. */
internal fun keptFor(expiresAt: Long, now: Long = System.currentTimeMillis()): String {
    val days = (expiresAt - now) / 86_400_000
    return if (expiresAt <= now) "deleted by Twitch" else if (days == 0L) "less than a day left" else if (days == 1L) "1 day left" else "$days days left"
}

/** How long a stream has been running, like 3 h 5 min. Null while its start isn't known. */
@Composable
internal fun uptime(startedAt: Long?): String? {
    if (startedAt == null) return null
    val minutes by produceState((System.currentTimeMillis() - startedAt) / 60_000, startedAt) {
        while (true) {
            val passed = System.currentTimeMillis() - startedAt
            value = passed / 60_000
            delay(60_000 - passed.mod(60_000L))
        }
    }
    val shown = minutes.coerceAtLeast(0)
    return if (shown < 60) "$shown min" else "${shown / 60} h ${shown % 60} min"
}

private val searchTabs = listOf(TwitchSection.Search, TwitchSection.SearchStreams, TwitchSection.SearchVideos, TwitchSection.SearchGames)
private val gameTabs = listOf(TwitchSection.Streams, TwitchSection.GameVideos, TwitchSection.GameClips)
private val channelTabs = listOf(TwitchSection.Videos, TwitchSection.Clips, TwitchSection.About)
/** Pages about the same thing, shown next to each other. */
internal val TwitchSection.tabs: List<TwitchSection> get() =
    listOf(searchTabs, gameTabs, channelTabs, listOf(TwitchSection.Games, TwitchSection.MyGames)).find { this in it }.orEmpty()

/** Tabs, sorting and filters of the page shown. */
@Composable
internal fun BrowseBar(account: TwitchAccountState) {
    val page = account.page
    val options = page.options
    var filtering by remember(page) { mutableStateOf(false) }
    if (filtering) FilterDialog(account) { filtering = false }
    fun use(next: BrowseOptions) = account.arrange(next)
    val filters = if (page.section == TwitchSection.Popular) account.shelf.filters else emptyList()
    if (page.section.tabs.isEmpty() && page.section != TwitchSection.Popular && page.section != TwitchSection.Channels) return
    FlowRow(Modifier.fillMaxWidth().padding(bottom = 12.dp), horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        page.section.tabs.forEach { LibraryAction(it.tab, it == page.section) { account.show(it) } }
        if (page.section.tabs.isNotEmpty() && page.section !in searchTabs) Spacer(Modifier.width(10.dp))
        when (page.section) {
            TwitchSection.Popular, TwitchSection.Streams -> Picker(StreamOrder.entries, options.streams) { use(options.copy(streams = it)) }
            TwitchSection.Videos, TwitchSection.GameVideos -> {
                Picker(VideoType.entries, options.type) { use(options.copy(type = it)) }
                Picker(VideoOrder.entries, options.videos) { use(options.copy(videos = it)) }
            }
            TwitchSection.Clips, TwitchSection.GameClips -> Picker(ClipPeriod.entries, options.clips) { use(options.copy(clips = it)) }
            TwitchSection.Channels -> Picker(ChannelOrder.entries, options.channels) { use(options.copy(channels = it)) }
            else -> {}
        }
        if (page.section in setOf(TwitchSection.Popular, TwitchSection.Streams, TwitchSection.GameVideos, TwitchSection.GameClips)) {
            val active = options.languages.size + options.tags.size
            LibraryAction(if (active == 0) "Filter" else "Filter  $active", active > 0) { filtering = true }
        }
        filters.forEach { filter -> LibraryAction(filter.name, filter.page == page) { account.load(filter.page) } }
    }
}

@Composable
private fun <T : BrowseChoice> Picker(choices: List<T>, chosen: T, choose: (T) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box {
        LibraryAction("${chosen.label}  ▾", false) { open = true }
        DropdownMenu(open, { open = false }) {
            choices.forEach { choice ->
                DropdownMenuItem({ Text(choice.label, fontWeight = if (choice == chosen) FontWeight.Bold else null) }, { open = false; if (choice != chosen) choose(choice) })
            }
        }
    }
}

/** Earlier searches. */
@Composable
internal fun RecentSearches(account: TwitchAccountState) {
    var open by remember { mutableStateOf(false) }
    if (account.shelf.searches.isEmpty()) return
    Box {
        LibraryAction("Recent  ▾", false) { open = true }
        DropdownMenu(open, { open = false }, Modifier.heightIn(max = 420.dp)) {
            account.shelf.searches.forEach { text -> DropdownMenuItem({ Text(text) }, { open = false; account.query = text; account.search() }) }
            HorizontalDivider()
            DropdownMenuItem({ Text("Clear recent searches") }, { open = false; account.clearSearches() })
        }
    }
}

/** Twitch doesn't tell upper and lower case apart in tags. */
internal fun Set<String>.withTag(tag: String) =
    if (streamTag.matches(tag) && size < MAX_TAGS && none { it.equals(tag, true) }) this + tag else this

/** Tags and languages. Videos and clips of a category can only be narrowed down by language. */
@Composable
internal fun FilterDialog(account: TwitchAccountState, findTags: suspend (String) -> List<String> = { TwitchGql().searchTags(it) }, onClose: () -> Unit) {
    val page = account.page
    val streams = page.section == TwitchSection.Popular || page.section == TwitchSection.Streams
    var languages by remember { mutableStateOf(page.options.languages) }
    var tags by remember { mutableStateOf(page.options.tags) }
    var typed by remember { mutableStateOf("") }
    var found by remember { mutableStateOf(emptyList<String>()) }
    LaunchedEffect(typed) {
        found = emptyList()
        if (!streamTag.matches(typed)) return@LaunchedEffect
        delay(350)
        found = try { findTags(typed) } catch (_: HelixException) { emptyList() }
    }
    fun add(tag: String) {
        tags = tags.withTag(tag)
        typed = ""
    }
    /** What is still being typed counts too. */
    fun chosen() = page.options.copy(languages = languages, tags = tags.withTag(typed))
    val saved = account.shelf.filters.find { it.page == page.copy(options = chosen()) }
    AlertDialog(onClose, title = { Text(if (streams) "Filter streams" else "Filter by language") }, text = {
        Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            if (streams) {
                OutlinedTextField(typed, { typed = it.filter(Char::isLetterOrDigit).take(25) }, Modifier.fillMaxWidth().keepTyping().onPreviewKeyEvent {
                    if (it.type == KeyEventType.KeyDown && (it.key == Key.Enter || it.key == Key.NumPadEnter) && typed.isNotEmpty()) { add(typed); true } else false
                }, singleLine = true, placeholder = { Text("Add a tag, such as Speedrun") })
                if (tags.isNotEmpty() || found.isNotEmpty()) FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    tags.forEach { tag -> LibraryAction("$tag  ✕", true) { tags = tags - tag } }
                    found.filter { tag -> tags.none { it.equals(tag, true) } }.forEach { tag -> LibraryAction(tag, false) { add(tag) } }
                }
                if (tags.size > 1) Text("Streams with all of these tags are shown.", color = LocalLook.current.quiet, fontSize = 12.sp)
            }
            Text("Languages", fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                streamLanguages.forEach { (code, name) ->
                    LibraryAction(name, code in languages) { languages = if (code in languages) languages - code else languages + code }
                }
            }
            if (streams) {
                if (saved != null) LibraryAction("Delete the saved filter “${saved.name}”", false) { account.forget(saved) }
                else if (chosen().let { it.languages.isNotEmpty() || it.tags.isNotEmpty() })
                    LibraryAction("Save this filter", false) { account.keepFilter(chosen()) }
            }
        }
    }, confirmButton = { TextButton({ onClose(); account.arrange(chosen()) }) { Text("Show") } }, dismissButton = {
        Row {
            if (languages.isNotEmpty() || tags.isNotEmpty() || typed.isNotEmpty()) TextButton({ languages = emptySet(); tags = emptySet(); typed = "" }) { Text("Clear all") }
            TextButton(onClose) { Text("Cancel") }
        }
    })
}

private val markdownLink = Regex("""\[([^\[\]]*)]\((https?://[^()\s]+)\)""")

/** Panels are written in Markdown, which is shown as plain text with links. */
internal fun plainPanel(text: String): String = markdownLink.replace(text) { match -> match.groupValues[1].trim().let { if (it.isEmpty() || it == match.groupValues[2]) "" else "$it " } + match.groupValues[2] }
    .lineSequence().joinToString("\n") { it.replace(Regex("^#{1,6}\\s+"), "").replace("**", "").replace("__", "") }.trim()

@Composable
private fun LinkedText(text: String, modifier: Modifier = Modifier) {
    val accent = LocalLook.current.accent
    Text(buildAnnotatedString {
        append(text)
        for ((range, url) in chatLinks(text)) addLink(LinkAnnotation.Url(url, TextLinkStyles(SpanStyle(color = accent, textDecoration = TextDecoration.Underline))) {
            openInBrowser(url)
        }, range.first, range.last + 1)
    }, modifier, color = LocalLook.current.text, fontSize = 14.sp, lineHeight = 20.sp)
}

/** What a channel tells about itself on Twitch. */
@Composable
internal fun AboutPage(about: ChannelAbout, openTeam: (String, String) -> Unit, modifier: Modifier) {
    val look = LocalLook.current
    Column(modifier.verticalScroll(rememberScrollState()).padding(bottom = 22.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
        Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(look.card).padding(18.dp), horizontalArrangement = Arrangement.spacedBy(18.dp)) {
            Picture(about.channel.thumbnail, Modifier.size(92.dp).clip(RoundedCornerShape(46.dp)))
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(listOfNotNull(about.role, about.followers?.let { "${counted(it)} followers" }).joinToString("  ·  "), color = look.text, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
                Text(listOfNotNull(about.created?.let { "On Twitch since ${shownDay(it)}" },
                    if (about.channel.live) "Live now" else about.lastLive?.let { "Last live on ${shownDay(it)}" }).joinToString("  ·  "), color = look.quiet, fontSize = 13.sp)
                if (about.description.isNotEmpty()) SelectionContainer { LinkedText(about.description) }
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    about.team?.let { (name, label) -> LibraryAction("Team: $label", false) { openTeam(name, label) } }
                    about.links.forEach { (title, url) -> LibraryAction("$title ↗", false) { openInBrowser(url) } }
                }
            }
        }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(14.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
            about.panels.forEach { panel ->
                Column(Modifier.width(344.dp).clip(RoundedCornerShape(14.dp)).background(look.card).padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (panel.title.isNotEmpty()) Text(panel.title, color = look.text, fontSize = 16.sp, fontWeight = FontWeight.Bold)
                    val open = panel.link?.let { { openInBrowser(it) } }
                    Picture(panel.picture, if (open == null) Modifier.fillMaxWidth() else Modifier.fillMaxWidth().clickable(onClickLabel = "Open the link", onClick = open),
                        panel.title.ifEmpty { panel.link?.let { URI(it).host } }) {
                        if (open != null) LibraryAction("${panel.link.let { URI(it).host.removePrefix("www.") }} ↗", false, open)
                    }
                    val text = remember(panel) { plainPanel(panel.text) }
                    if (text.isNotEmpty()) SelectionContainer { LinkedText(text) }
                }
            }
        }
    }
}

@Composable
private fun Picture(url: String, modifier: Modifier, label: String? = null, without: @Composable () -> Unit = { Spacer(modifier) }) {
    val picture by produceState<ImageBitmap?>(null, url) { if (url.isNotEmpty()) value = fetchThumbnail(url) }
    picture?.let { Image(it, label, modifier, contentScale = ContentScale.FillWidth) } ?: without()
}
