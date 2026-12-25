package thysttv

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.serialization.json.*
import java.nio.file.Path

/** One protected channel or category. A rule typed by name has no [id]. */
internal data class SpoilerRule(
    val category: Boolean, val id: String, val name: String, val login: String = "", val expiresAt: Long? = null,
) {
    fun matches(item: HelixItem): Boolean {
        val itemId = if (category) item.gameId else item.broadcasterId
        if (id.isNotEmpty() && itemId.isNotEmpty()) return id == itemId
        if (category) return name.equals(item.gameName.trim(), ignoreCase = true) && name.isNotBlank()
        return listOf(login, name).any { it.isNotBlank() && it.equals(item.login, ignoreCase = true) } ||
            (item.kind == HelixKind.STREAM || item.kind == HelixKind.CHANNEL) && name.isNotBlank() && name.equals(item.title.trim(), ignoreCase = true)
    }
    fun same(other: SpoilerRule) = category == other.category &&
        if (id.isNotEmpty() && other.id.isNotEmpty()) id == other.id else name.equals(other.name, ignoreCase = true)
    fun active(now: Long) = expiresAt == null || expiresAt > now
}

internal data class SpoilerRules(
    val rules: List<SpoilerRule> = emptyList(),
    val hideTitles: Boolean = true,
    val hideThumbnails: Boolean = true,
) {
    fun active(now: Long) = if (rules.all { it.active(now) }) this else copy(rules = rules.filter { it.active(now) })
    /** Adding a channel or category again replaces its rule, which changes the time limit. */
    fun with(rule: SpoilerRule) = copy(rules = (listOf(rule) + rules.filterNot { it.same(rule) }).take(MAX))
    fun without(rule: SpoilerRule) = copy(rules = rules - rule)

    companion object { const val MAX = 500 }
}

internal class SpoilerRulesStore(private val file: Path = LocalData.path("spoiler-rules-v1.json")) {
    fun load(now: Long = System.currentTimeMillis()): SpoilerRules {
        val root = LocalData.json(file, 256 * 1024, FORMAT) ?: return SpoilerRules()
        fun flag(key: String) = (root[key] as? JsonPrimitive)?.booleanOrNull ?: true
        return SpoilerRules((root["rules"] as? JsonArray).orEmpty().mapNotNull(::read).take(SpoilerRules.MAX), flag("titles"), flag("thumbnails")).active(now)
    }

    fun save(rules: SpoilerRules): Boolean = LocalData.write(file, buildJsonObject {
        put("format", FORMAT)
        put("titles", rules.hideTitles)
        put("thumbnails", rules.hideThumbnails)
        putJsonArray("rules") {
            for (rule in rules.rules) addJsonObject {
                put("kind", if (rule.category) "category" else "channel")
                put("id", rule.id); put("name", rule.name); put("login", rule.login)
                rule.expiresAt?.let { put("expiresAt", it) }
            }
        }
    }.toString().toByteArray())

    private fun read(element: JsonElement): SpoilerRule? {
        val row = element as? JsonObject ?: return null
        fun text(key: String) = (row[key] as? JsonPrimitive)?.takeIf { it.isString }?.content.orEmpty().take(120).filterNot(Char::isISOControl)
        val kind = text("kind").takeIf { it == "category" || it == "channel" } ?: return null
        val rule = SpoilerRule(kind == "category", text("id").filter(Char::isDigit), text("name"), text("login"),
            (row["expiresAt"] as? JsonPrimitive)?.longOrNull)
        return rule.takeIf { it.id.isNotEmpty() || it.name.isNotBlank() }
    }

    private companion object { const val FORMAT = "thysttv-spoiler-rules/1" }
}

/** What to hide for one item. [covered] stays true after the viewer reveals it, so it can be hidden again. */
internal data class SpoilerView(val covered: Boolean = false, val title: Boolean = false, val thumbnail: Boolean = false) {
    val hidden get() = title || thumbnail
}

@Stable
internal class SpoilerShield(private val store: SpoilerRulesStore? = null, private val clock: () -> Long = System::currentTimeMillis) {
    var rules by mutableStateOf(store?.load() ?: SpoilerRules())
        private set
    private var revealed by mutableStateOf(emptySet<String>())

    fun update(next: SpoilerRules) {
        val current = next.active(clock())
        if (current == rules) return
        rules = current
        if (store?.save(current) == false) System.err.println("[thysttv] Could not save Spoiler Shield")
    }

    fun view(item: HelixItem, everywhere: Boolean): SpoilerView {
        if (item.kind == HelixKind.GAME) return SpoilerView()
        val now = clock()
        if (!everywhere && rules.rules.none { it.active(now) && it.matches(item) }) return SpoilerView()
        val shown = key(item) in revealed
        return SpoilerView(true, !shown && rules.hideTitles, !shown && rules.hideThumbnails)
    }

    fun ruleFor(item: HelixItem, category: Boolean) = rules.rules.firstOrNull { it.category == category && it.active(clock()) && it.matches(item) }

    fun toggleReveal(item: HelixItem) { key(item).let { revealed = if (it in revealed) revealed - it else revealed + it } }

    fun protect(item: HelixItem, category: Boolean, days: Int?) {
        val expiry = days?.let { clock() + it * 86_400_000L }
        val channelName = if (item.kind == HelixKind.STREAM || item.kind == HelixKind.CHANNEL) item.title else item.login
        // Anything revealed before would otherwise stay visible under the new rule.
        revealed = revealed - key(item)
        update(rules.with(if (category) SpoilerRule(true, item.gameId, item.gameName, expiresAt = expiry)
            else SpoilerRule(false, item.broadcasterId, channelName, item.login, expiry)))
    }

    private fun key(item: HelixItem) = "${item.kind}:${item.id}"
}

internal val ShieldDurations = listOf(word("Until I turn it off") to null, word("For 1 day") to 1, word("For 3 days") to 3, word("For 7 days") to 7)

/** Spoiler choices for one card or player: reveal it, or protect its channel or category for a while. */
@Composable
internal fun SpoilerMenu(shield: SpoilerShield, item: HelixItem, view: SpoilerView, open: Boolean, dismiss: () -> Unit) {
    var choosing by remember(open) { mutableStateOf<Boolean?>(null) }
    DropdownMenu(open, dismiss) {
        val category = choosing
        if (category != null) {
            Text(tr("Hide spoilers from {0}", if (category) item.gameName else item.login), Modifier.padding(horizontal = 12.dp, vertical = 8.dp), style = ThystType.caption)
            for ((label, days) in ShieldDurations) DropdownMenuItem({ Text(tr(label)) }, { shield.protect(item, category, days); dismiss() })
            return@DropdownMenu
        }
        if (view.covered) DropdownMenuItem({ Text(if (view.hidden) tr("Show this one") else tr("Hide this one again")) }, { shield.toggleReveal(item); dismiss() })
        for (kind in listOf(false, true)) {
            val name = if (kind) item.gameName else item.login
            if (name.isBlank()) continue
            val rule = shield.ruleFor(item, kind)
            DropdownMenuItem({ Text(if (rule == null) tr("Hide spoilers from {0}…", name) else tr("Stop hiding spoilers from {0}", name), maxLines = 1, overflow = TextOverflow.Ellipsis) }, {
                if (rule == null) choosing = kind else { shield.update(shield.rules.without(rule)); dismiss() }
            })
        }
    }
}

@Composable
internal fun SpoilerShieldDialog(shield: SpoilerShield, everywhere: Boolean, onEverywhere: (Boolean) -> Unit, onDismiss: () -> Unit) {
    AlertDialog(onDismissRequest = onDismiss, title = { Text(tr("Spoiler Shield")) }, confirmButton = { TextButton(onDismiss) { Text(tr("Done")) } }, text = {
        SpoilerShieldContent(shield, everywhere, onEverywhere)
    })
}

@Composable
internal fun SpoilerShieldContent(shield: SpoilerShield, everywhere: Boolean, onEverywhere: (Boolean) -> Unit, now: Long = System.currentTimeMillis()) {
    val rules = shield.rules
    var name by remember { mutableStateOf("") }
    fun add(category: Boolean) {
        val text = name.trim().removePrefix("@")
        if (text.isNotEmpty()) { shield.update(rules.with(SpoilerRule(category, "", text))); name = "" }
    }
    Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text(tr("Titles and previews stay hidden for what you choose here. Channel and category names stay visible."), style = ThystType.bodySmall)
        SettingSwitch(tr("Hide spoilers everywhere"), everywhere, onEverywhere)
        SettingSwitch(tr("Hide titles"), rules.hideTitles) { shield.update(rules.copy(hideTitles = it)) }
        SettingSwitch(tr("Hide previews"), rules.hideThumbnails) { shield.update(rules.copy(hideThumbnails = it)) }
        HorizontalDivider()
        OutlinedTextField(name, { name = it.take(60) }, Modifier.fillMaxWidth().keepTyping(), singleLine = true, label = { Text(tr("Channel or category name")) })
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            TButton(tr("Add channel"), ButtonVariant.Secondary, compact = true, enabled = name.isNotBlank()) { add(false) }
            TButton(tr("Add category"), ButtonVariant.Secondary, compact = true, enabled = name.isNotBlank()) { add(true) }
        }
        if (rules.rules.isEmpty()) Text(tr("Nothing is hidden yet. Use Spoilers on any stream or video, or add a name here."), style = ThystType.bodySmall, color = LocalLook.current.quiet)
        for (rule in rules.rules) Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(rule.name.ifBlank { rule.login }, style = ThystType.body, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(if (rule.category) tr("Category") else tr("Channel"), style = ThystType.caption, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    rule.expiresAt?.let {
                        Text(tr("{0} left", timeLeft(it - now)), style = ThystType.caption, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
            TextButton({ shield.update(rules.without(rule)) }) { Text(tr("Remove")) }
        }
    }
}

internal fun timeLeft(millis: Long): String {
    val hours = (millis + 3_599_999) / 3_600_000
    return if (hours > 48) tr("{0} days", (hours + 23) / 24) else if (hours == 1L) tr("1 hour") else tr("{0} hours", hours)
}
