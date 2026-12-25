package thysttv

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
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
import kotlinx.coroutines.delay
import java.net.URI
import java.text.NumberFormat
import java.time.Instant
import java.util.Locale

/** Rows of a list and where it goes on, if it does. */
internal class CatalogRows(val items: List<HelixItem>, val next: String? = null)

/** Something to choose from a menu. [code] is Twitch's name for it. */
internal interface BrowseChoice { val label: String }
internal enum class StreamOrder(private val text: String, val code: String) : BrowseChoice {
    Most(word("Most viewers"), "VIEWER_COUNT"), Fewest(word("Fewest viewers"), "VIEWER_COUNT_ASC"), Recent(word("Recently started"), "RECENT");

    override val label get() = tr(text)
}
internal enum class VideoOrder(private val text: String, val code: String) : BrowseChoice {
    Newest(word("Newest first"), "TIME"), Oldest(word("Oldest first"), "TIME_ASC"), Views(word("Most viewed"), "VIEWS");

    override val label get() = tr(text)
}
internal enum class VideoType(private val text: String, val code: String?) : BrowseChoice {
    All(word("All videos"), null), Broadcasts(word("Past broadcasts"), "ARCHIVE"), Highlights(word("Highlights"), "HIGHLIGHT"), Uploads(word("Uploads"), "UPLOAD");

    override val label get() = tr(text)
}
internal enum class ClipPeriod(private val text: String, val code: String) : BrowseChoice {
    Day(word("Top of the day"), "LAST_DAY"), Week(word("Top of the week"), "LAST_WEEK"), Month(word("Top of the month"), "LAST_MONTH"), All(word("Top of all time"), "ALL_TIME");

    override val label get() = tr(text)
}
internal enum class ChannelOrder(private val text: String) : BrowseChoice {
    Followed(word("Recently followed")), Name(word("Name")), LastLive(word("Last live"));

    override val label get() = tr(text)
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

/** Twitch's language codes with their names in the app's language. */
internal val streamLanguages: Map<String, String> get() = languageNames(spokenLanguage)
private val languageCodes = "AR ASL BG CA CS DA DE EL EN ES FI FR HI HU ID IT JA KO MS NL NO PL PT RO RU SK SV TH TL TR UK VI ZH ZH_HK OTHER".split(' ')
private val languageNames = java.util.concurrent.ConcurrentHashMap<AppLanguage, Map<String, String>>()
private fun languageNames(language: AppLanguage): Map<String, String> = languageNames.getOrPut(language) {
    languageCodes.associateWith { code ->
        when (code) {
            "ASL" -> tr("American Sign Language")
            "ZH_HK" -> tr("Cantonese")
            "OTHER" -> tr("Other")
            else -> Locale.of(code.lowercase()).getDisplayLanguage(textLocale).replaceFirstChar { it.titlecase(textLocale) }
        }
    }.toList().sortedWith(compareBy(java.text.Collator.getInstance(textLocale)) { if (it.first == "OTHER") "\uFFFF" else it.second }).toMap()
}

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
    return if (expiresAt <= now) tr("deleted by Twitch") else if (days == 0L) tr("less than a day left") else if (days == 1L) tr("1 day left") else tr("{0} days left", days)
}

internal val LocalClockMillis = staticCompositionLocalOf<() -> Long> { System::currentTimeMillis }

/** How long a stream has been running, like 3 h 5 min. Null while its start isn't known. */
@Composable
internal fun uptime(startedAt: Long?): String? {
    if (startedAt == null) return null
    val clock = LocalClockMillis.current
    val minutes by produceState((clock() - startedAt) / 60_000, startedAt, clock) {
        while (true) {
            val passed = clock() - startedAt
            value = passed / 60_000
            delay(60_000 - passed.mod(60_000L))
        }
    }
    val shown = minutes.coerceAtLeast(0)
    return if (shown < 60) tr("{0} min", shown) else tr("{0} h {1} min", shown / 60, shown % 60)
}

private val searchTabs = listOf(TwitchSection.Search, TwitchSection.SearchStreams, TwitchSection.SearchVideos, TwitchSection.SearchGames)
private val gameTabs = listOf(TwitchSection.Streams, TwitchSection.GameVideos, TwitchSection.GameClips)
private val channelTabs = listOf(TwitchSection.Videos, TwitchSection.Clips, TwitchSection.Similar, TwitchSection.About)
/** Pages about the same thing, shown next to each other. */
internal val TwitchSection.tabs: List<TwitchSection> get() =
    listOf(searchTabs, gameTabs, channelTabs, listOf(TwitchSection.Games, TwitchSection.MyGames)).find { this in it }.orEmpty()

/** Compact tabs, sorting, and filters row rendered only when the active section has sub-controls. */
@Composable
internal fun BrowseBar(
    account: TwitchAccountState,
    groups: List<MultiGroup> = emptyList(),
    launchingGroupId: String? = null,
    onLaunchGroup: ((MultiGroup) -> Unit)? = null,
    onMoreGroups: (() -> Unit)? = null,
) {
    val page = account.page
    val options = page.options
    var filtering by remember(page) { mutableStateOf(false) }
    if (filtering) FilterDialog(account) { filtering = false }
    fun use(next: BrowseOptions) = account.arrange(next)
    val filters = if (page.section == TwitchSection.Popular) account.shelf.filters else emptyList()
    val shownGroups = if (page.section == TwitchSection.Following && onLaunchGroup != null) groups else emptyList()
    if (page.section.tabs.isEmpty() && page.section != TwitchSection.Popular && page.section != TwitchSection.Channels && shownGroups.isEmpty()) return
    FlowRow(
        Modifier.fillMaxWidth().padding(bottom = 12.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
        itemVerticalAlignment = Alignment.CenterVertically,
    ) {
        if (page.section.tabs.isNotEmpty()) {
            TSegmentedControl(
                options = page.section.tabs,
                selected = page.section,
                label = { it.tab },
                compact = true,
                onSelect = { account.show(it) },
            )
        }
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
            TButton(
                label = if (active == 0) tr("Filter") else tr("Filter ({0})", active),
                variant = ButtonVariant.Subtle,
                icon = TIcon.Filter,
                active = active > 0,
                compact = true,
            ) { filtering = true }
        }
        filters.forEach { filter ->
            TButton(
                label = filter.name,
                variant = ButtonVariant.Subtle,
                active = filter.page == page,
                compact = true,
            ) { account.load(filter.page) }
        }
        val visibleGroups = shownGroups.take(MultiGroups.MAX_BAR_CHIPS)
        visibleGroups.forEach { group ->
            TButton(
                label = group.name,
                variant = ButtonVariant.Subtle,
                icon = TIcon.Tiles,
                active = launchingGroupId == group.id,
                enabled = launchingGroupId == null,
                compact = true,
                description = tr("Watch {0}", group.name),
            ) { onLaunchGroup?.invoke(group) }
        }
        val extraGroups = shownGroups.size - visibleGroups.size
        if (extraGroups > 0 && onMoreGroups != null) {
            TButton(
                label = tr("Show {0} more", extraGroups),
                variant = ButtonVariant.Ghost,
                compact = true,
                onClick = onMoreGroups,
            )
        }
    }
}

@Composable
private fun <T : BrowseChoice> Picker(choices: List<T>, chosen: T, choose: (T) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box {
        TButton(
            label = chosen.label,
            variant = ButtonVariant.Subtle,
            trailingIcon = TIcon.ChevronDown,
            compact = true,
        ) { open = true }
        DropdownMenu(open, { open = false }) {
            choices.forEach { choice ->
                DropdownMenuItem(
                    text = { Text(choice.label, fontWeight = if (choice == chosen) FontWeight.Bold else null) },
                    onClick = { open = false; if (choice != chosen) choose(choice) },
                )
            }
        }
    }
}

/** Earlier searches dropdown button. */
@Composable
internal fun RecentSearches(account: TwitchAccountState, onSearch: () -> Unit) {
    var open by remember { mutableStateOf(false) }
    if (account.shelf.searches.isEmpty()) return
    Box {
        TIconButton(TIcon.History, tr("Recent searches"), size = 24.dp, iconSize = 14.dp, tint = LocalLook.current.quiet) { open = true }
        DropdownMenu(open, { open = false }, Modifier.heightIn(max = 420.dp)) {
            account.shelf.searches.forEach { text ->
                DropdownMenuItem({ Text(text) }, { open = false; account.query = text; onSearch() })
            }
            HorizontalDivider()
            DropdownMenuItem({ Text(tr("Clear recent searches")) }, { open = false; account.clearSearches() })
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
    AlertDialog(onClose, title = { Text(if (streams) tr("Filter streams") else tr("Filter by language")) }, text = {
        Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            if (streams) {
                OutlinedTextField(typed, { typed = it.filter(Char::isLetterOrDigit).take(25) }, Modifier.fillMaxWidth().keepTyping().onPreviewKeyEvent {
                    if (it.type == KeyEventType.KeyDown && (it.key == Key.Enter || it.key == Key.NumPadEnter) && typed.isNotEmpty()) { add(typed); true } else false
                }, singleLine = true, placeholder = { Text(tr("Add a tag, such as Speedrun")) })
                if (tags.isNotEmpty() || found.isNotEmpty()) FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    tags.forEach { tag -> TButton("$tag ✕", ButtonVariant.Subtle, active = true, compact = true) { tags = tags - tag } }
                    found.filter { tag -> tags.none { it.equals(tag, true) } }.forEach { tag -> TButton(tag, ButtonVariant.Subtle, compact = true) { add(tag) } }
                }
                if (tags.size > 1) Text(tr("Streams with all of these tags are shown."), color = LocalLook.current.quiet, style = ThystType.caption)
            }
            Text(tr("Languages"), style = ThystType.label)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                streamLanguages.forEach { (code, name) ->
                    TButton(name, ButtonVariant.Subtle, active = code in languages, compact = true) {
                        languages = if (code in languages) languages - code else languages + code
                    }
                }
            }
            if (streams) {
                if (saved != null) TButton(tr("Delete saved filter “{0}”", saved.name), ButtonVariant.Ghost, compact = true) { account.forget(saved) }
                else if (chosen().let { it.languages.isNotEmpty() || it.tags.isNotEmpty() })
                    TButton(tr("Save this filter"), ButtonVariant.Subtle, compact = true) { account.keepFilter(chosen()) }
            }
        }
    }, confirmButton = { TextButton({ onClose(); account.arrange(chosen()) }) { Text(tr("Show")) } }, dismissButton = {
        Row {
            if (languages.isNotEmpty() || tags.isNotEmpty() || typed.isNotEmpty()) TextButton({ languages = emptySet(); tags = emptySet(); typed = "" }) { Text(tr("Clear all")) }
            TextButton(onClose) { Text(tr("Cancel")) }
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
    }, modifier, color = LocalLook.current.text, style = ThystType.body)
}

/** What a channel tells about itself on Twitch. */
@Composable
internal fun AboutPage(about: ChannelAbout, openTeam: (String, String) -> Unit, modifier: Modifier, embedded: Boolean = false) {
    val look = LocalLook.current
    Column(modifier.verticalScroll(rememberScrollState()).padding(bottom = 22.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
        val summaryModifier = if (embedded) Modifier.fillMaxWidth()
        else Modifier.fillMaxWidth().clip(ThystShape.lg).background(look.card).padding(18.dp)
        Row(
            summaryModifier,
            horizontalArrangement = Arrangement.spacedBy(18.dp),
        ) {
            if (!embedded) Picture(about.channel.thumbnail, Modifier.size(84.dp).clip(ThystShape.pill))
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                val highlights = listOfNotNull(about.role, about.followers?.let { tr("{0} followers", counted(it)) })
                if (highlights.isNotEmpty()) {
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        highlights.forEach { Text(it, color = look.text, style = ThystType.title) }
                    }
                }
                val history = listOfNotNull(
                    about.created?.let { tr("On Twitch since {0}", shownDay(it)) },
                    if (about.channel.live) tr("Live now") else about.lastLive?.let { tr("Last live on {0}", shownDay(it)) },
                )
                if (history.isNotEmpty()) {
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        history.forEach { Text(it, color = look.quiet, style = ThystType.bodySmall) }
                    }
                }
                if (about.description.isNotEmpty()) SelectionContainer { LinkedText(about.description) }
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    about.team?.let { (name, label) -> TButton(tr("Team: {0}", label), ButtonVariant.Subtle, compact = true) { openTeam(name, label) } }
                    about.links.forEach { (title, url) -> TButton(title, ButtonVariant.Subtle, trailingIcon = TIcon.ExternalLink, compact = true) { openInBrowser(url) } }
                }
            }
        }
        if (embedded && about.panels.isNotEmpty()) HorizontalDivider(color = look.line)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(18.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
            about.panels.forEach { panel ->
                val panelModifier = if (embedded) Modifier.width(340.dp)
                else Modifier.width(340.dp).clip(ThystShape.lg).background(look.card).padding(14.dp)
                Column(panelModifier, verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (panel.title.isNotEmpty()) Text(panel.title, color = look.text, style = ThystType.title)
                    val open = panel.link?.let { { openInBrowser(it) } }
                    Picture(
                        panel.picture,
                        if (open == null) Modifier.fillMaxWidth() else Modifier.fillMaxWidth().clickable(onClickLabel = tr("Open the link"), onClick = open),
                        panel.title.ifEmpty { panel.link?.let { URI(it).host } },
                    ) {
                        if (open != null) TButton(panel.link.let { URI(it).host.removePrefix("www.") }, ButtonVariant.Subtle, trailingIcon = TIcon.ExternalLink, compact = true, onClick = open)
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
    val loader = LocalThumbnailLoader.current
    val picture by produceState<ImageBitmap?>(loader.peek(url), url, loader) {
        value = loader.peek(url) ?: if (url.isNotEmpty()) loader.load(url) else null
    }
    picture?.let { Image(it, label, modifier, contentScale = ContentScale.FillWidth) } ?: without()
}
