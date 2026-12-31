package thysttv

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.serialization.json.*
import java.nio.file.Path
import java.util.UUID

private val groupIdPattern = Regex("[A-Za-z0-9_-]{1,64}")
private val memberIdPattern = Regex("[0-9]{1,20}")
private val memberLoginPattern = Regex("[a-z0-9_]{1,25}")

/** One channel saved inside a [MultiGroup]. */
internal data class MultiGroupMember(
    val channelId: String = "",
    val login: String,
    val displayName: String = login,
) {
    val label: String get() = displayName.ifBlank { login }

    fun normalized(): MultiGroupMember? {
        val cleanLogin = login.trim().lowercase().takeIf(memberLoginPattern::matches) ?: return null
        val cleanId = channelId.trim().takeIf(memberIdPattern::matches).orEmpty()
        val cleanName = displayName.filterNot(Char::isISOControl).trim().take(64).ifBlank { cleanLogin }
        return MultiGroupMember(cleanId, cleanLogin, cleanName)
    }

    companion object {
        fun of(item: HelixItem): MultiGroupMember? {
            if (item.kind == HelixKind.GAME) return null
            val name = if (item.kind == HelixKind.CHANNEL || item.kind == HelixKind.STREAM) item.title else item.login
            return MultiGroupMember(item.broadcasterId, item.login, name).normalized()
        }

        fun byLogin(raw: String): MultiGroupMember? {
            val cleaned = raw.trim().removePrefix("@")
            return MultiGroupMember("", cleaned, cleaned).normalized()
        }
    }
}

/** A named collection of channels that can be opened together in multi-stream view. */
internal data class MultiGroup(
    val id: String,
    val name: String,
    val members: List<MultiGroupMember>,
) {
    fun normalized(): MultiGroup? {
        val cleanId = id.trim().takeIf(groupIdPattern::matches) ?: return null
        val cleanName = cleanGroupName(name) ?: return null
        val cleanMembers = members.mapNotNull(MultiGroupMember::normalized)
            .distinctBy { it.login }
            .take(MultiGroups.MAX_MEMBERS)
        if (cleanMembers.isEmpty()) return null
        return MultiGroup(cleanId, cleanName, cleanMembers)
    }
}

internal fun cleanGroupName(raw: String): String? =
    raw.filterNot(Char::isISOControl).trim().take(MultiGroups.MAX_NAME).ifEmpty { null }

/** Immutable list of saved multi-stream groups. */
internal data class MultiGroups(val groups: List<MultiGroup> = emptyList()) {
    val full: Boolean get() = groups.size >= MAX_GROUPS

    fun create(name: String, members: List<MultiGroupMember>, id: String = UUID.randomUUID().toString()): MultiGroups {
        val group = MultiGroup(id, name, members).normalized() ?: return this
        val replacing = groups.any { it.id == group.id }
        if (!replacing && full) return this
        val next = if (replacing) groups.map { if (it.id == group.id) group else it } else groups + group
        return copy(groups = next)
    }

    fun rename(id: String, name: String): MultiGroups {
        val cleanName = cleanGroupName(name) ?: return this
        return copy(groups = groups.map { if (it.id == id) it.copy(name = cleanName) else it })
    }

    fun update(id: String, name: String, members: List<MultiGroupMember>): MultiGroups {
        val updated = MultiGroup(id, name, members).normalized() ?: return this
        if (groups.none { it.id == id }) return this
        return copy(groups = groups.map { if (it.id == id) updated else it })
    }

    fun delete(id: String): MultiGroups = copy(groups = groups.filterNot { it.id == id })

    companion object {
        const val MAX_GROUPS = 50
        const val MAX_MEMBERS = 20
        const val MAX_NAME = 60
        const val MAX_BAR_CHIPS = 6
    }
}

/** Stored in its own file (`multi-groups-v1.json`) and included in backup/restore. */
internal class MultiGroupStore(private val file: Path = LocalData.path(FILE_NAME)) {
    fun load(): MultiGroups = LocalData.json(file, MAX_BYTES, FORMAT)?.let(::read) ?: MultiGroups()

    @Synchronized
    fun save(groups: MultiGroups): Boolean = LocalData.write(file, write(groups).toByteArray())

    private fun write(data: MultiGroups) = buildJsonObject {
        put("format", FORMAT)
        putJsonArray("groups") {
            data.groups.forEach { group ->
                addJsonObject {
                    put("id", group.id)
                    put("name", group.name)
                    putJsonArray("members") {
                        group.members.forEach { member ->
                            addJsonObject {
                                if (member.channelId.isNotEmpty()) put("channelId", member.channelId)
                                put("login", member.login)
                                put("displayName", member.displayName)
                            }
                        }
                    }
                }
            }
        }
    }.toString()

    private fun read(root: JsonObject): MultiGroups {
        val parsed = (root["groups"] as? JsonArray).orEmpty().filterIsInstance<JsonObject>().mapNotNull { row ->
            fun JsonObject.str(key: String) = (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content.orEmpty()
            val members = (row["members"] as? JsonArray).orEmpty().filterIsInstance<JsonObject>().mapNotNull { m ->
                MultiGroupMember(m.str("channelId"), m.str("login"), m.str("displayName")).normalized()
            }
            MultiGroup(row.str("id"), row.str("name"), members).normalized()
        }.distinctBy { it.id }.take(MultiGroups.MAX_GROUPS)
        return MultiGroups(parsed)
    }

    companion object {
        const val FILE_NAME = "multi-groups-v1.json"
        private const val FORMAT = "thysttv-multi-groups/1"
        private const val MAX_BYTES = 1 * 1024 * 1024
    }
}

/** Observable saved groups state owned by the main window. */
@Stable
internal class MultiGroupState(private val store: MultiGroupStore? = null) {
    var data by mutableStateOf(store?.load() ?: MultiGroups())
        private set
    val groups: List<MultiGroup> get() = data.groups
    val full: Boolean get() = data.full

    private fun apply(next: MultiGroups) {
        if (next == data) return
        data = next
        store?.let { if (!it.save(next)) System.err.println("[thysttv] Could not save multi-stream groups") }
    }

    fun create(name: String, members: List<MultiGroupMember>) = apply(data.create(name, members))
    fun update(id: String, name: String, members: List<MultiGroupMember>) = apply(data.update(id, name, members))
    fun delete(id: String) = apply(data.delete(id))
}

internal sealed interface GroupLaunchResult {
    data class NoneLive(val group: MultiGroup) : GroupLaunchResult
    data class SingleLive(val group: MultiGroup, val stream: HelixItem) : GroupLaunchResult
    data class MultiLive(val group: MultiGroup, val streams: List<HelixItem>) : GroupLaunchResult
    data class TooManyLive(val group: MultiGroup, val streams: List<HelixItem>) : GroupLaunchResult
}

internal fun classifyGroupLaunch(group: MultiGroup, live: List<HelixItem>): GroupLaunchResult {
    val clean = live.filter { it.live && it.login.isNotBlank() }.distinctBy { it.login.lowercase() }
    return when {
        clean.isEmpty() -> GroupLaunchResult.NoneLive(group)
        clean.size == 1 -> GroupLaunchResult.SingleLive(group, clean.single())
        clean.size <= MULTI_MOST -> GroupLaunchResult.MultiLive(group, clean)
        else -> GroupLaunchResult.TooManyLive(group, clean)
    }
}

/** Looks up which members of [group] are currently live, using channel IDs when known and logins otherwise. */
internal suspend fun resolveLiveGroup(
    group: MultiGroup,
    byIds: suspend (List<String>) -> List<HelixItem>,
    byLogins: suspend (List<String>) -> List<HelixItem>,
): List<HelixItem> {
    val ids = group.members.mapNotNull { it.channelId.ifEmpty { null } }.distinct()
    val logins = group.members.filter { it.channelId.isEmpty() }.map { it.login }.distinct()
    val found = ArrayList<HelixItem>()
    if (ids.isNotEmpty()) found += byIds(ids)
    if (logins.isNotEmpty()) found += byLogins(logins)
    return found.filter { it.live && it.login.isNotBlank() }
        .distinctBy { it.login.lowercase() }
        .sortedByDescending { it.viewers ?: 0 }
}

/** Coordinates checking which group members are live, cancelling stale checks cleanly. */
@Stable
internal class MultiGroupLauncher(
    private val scope: CoroutineScope,
    private val resolve: suspend (MultiGroup) -> List<HelixItem>,
    private val onOpenSingle: (HelixItem) -> Unit,
    private val onOpenMulti: (List<HelixItem>) -> Unit,
    private val canOpen: () -> Boolean = { true },
) {
    var launchingId by mutableStateOf<String?>(null)
        private set
    var notice by mutableStateOf<String?>(null)
        private set
    var pickingLive by mutableStateOf<GroupLaunchResult.TooManyLive?>(null)
        private set
    private var serial = 0L
    private var job: Job? = null

    fun clearNotice() { notice = null }
    fun dismissPickLive() { pickingLive = null }

    fun cancel() {
        serial++
        job?.cancel()
        job = null
        launchingId = null
        pickingLive = null
    }

    fun launch(group: MultiGroup, onOpened: () -> Unit = {}) {
        if (!canOpen()) return
        val run = ++serial
        job?.cancel()
        notice = null
        pickingLive = null
        launchingId = group.id
        job = scope.launch {
            try {
                val live = resolve(group)
                if (serial != run || !canOpen()) return@launch
                when (val result = classifyGroupLaunch(group, live)) {
                    is GroupLaunchResult.NoneLive -> notice = tr("None of the channels in “{0}” are live right now.", group.name)
                    is GroupLaunchResult.SingleLive -> {
                        onOpened()
                        onOpenSingle(result.stream)
                    }
                    is GroupLaunchResult.MultiLive -> {
                        onOpened()
                        onOpenMulti(result.streams)
                    }
                    is GroupLaunchResult.TooManyLive -> pickingLive = result
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (serial == run) {
                    notice = (e as? HelixException)?.message ?: tr("Couldn’t check which channels are live. Try again.")
                }
            } finally {
                if (serial == run) launchingId = null
            }
        }
    }

    fun openSelected(streams: List<HelixItem>) {
        if (!canOpen()) return
        pickingLive = null
        notice = null
        val chosen = streams.filter { it.live && it.login.isNotBlank() }.distinctBy { it.login.lowercase() }.take(MULTI_MOST)
        when {
            chosen.isEmpty() -> Unit
            chosen.size == 1 -> onOpenSingle(chosen.single())
            else -> onOpenMulti(chosen)
        }
    }
}

private sealed interface GroupsModalScreen {
    data object List : GroupsModalScreen
    data class Editor(val editingId: String?, val initialName: String, val initialMembers: kotlin.collections.List<MultiGroupMember>) : GroupsModalScreen
}

/** Single non-nested dialog for managing and launching saved multi-stream groups (plus picking up to 4 when >4 are live). */
@Composable
internal fun MultiGroupsDialog(
    groupsState: MultiGroupState,
    launcher: MultiGroupLauncher,
    account: TwitchAccountState,
    settings: DesktopSettings,
    initialEditor: Pair<String, List<MultiGroupMember>>? = null,
    searchChannels: suspend (String) -> List<HelixItem> = { TwitchGql().search(it).items },
    onOpened: () -> Unit = {},
    onDismiss: () -> Unit,
) {
    val picking = launcher.pickingLive
    if (picking != null) {
        PickLiveGroupDialog(
            group = picking.group,
            live = picking.streams,
            shield = account.shield,
            spoilerShield = settings.spoilerShield,
            onWatch = { selected ->
                onOpened()
                launcher.openSelected(selected)
            },
            onDismiss = {
                launcher.dismissPickLive()
                if (initialEditor != null) onDismiss()
            },
        )
        return
    }
    var screen by remember(initialEditor) {
        mutableStateOf<GroupsModalScreen>(
            if (initialEditor != null) GroupsModalScreen.Editor(null, initialEditor.first, initialEditor.second)
            else GroupsModalScreen.List,
        )
    }
    when (val current = screen) {
        GroupsModalScreen.List -> GroupsListDialog(
            groups = groupsState.groups,
            full = groupsState.full,
            launchingId = launcher.launchingId,
            notice = launcher.notice,
            onLaunch = { group -> launcher.launch(group, onOpened = onOpened) },
            onCreate = {
                launcher.cancel()
                launcher.clearNotice()
                screen = GroupsModalScreen.Editor(null, "", emptyList())
            },
            onEdit = { group ->
                launcher.cancel()
                launcher.clearNotice()
                screen = GroupsModalScreen.Editor(group.id, group.name, group.members)
            },
            onDelete = { group -> groupsState.delete(group.id) },
            onClose = {
                launcher.cancel()
                launcher.clearNotice()
                onDismiss()
            },
        )
        is GroupsModalScreen.Editor -> GroupEditorDialog(
            editingId = current.editingId,
            initialName = current.initialName,
            initialMembers = current.initialMembers,
            account = account,
            searchChannels = searchChannels,
            onSave = { name, members ->
                if (current.editingId == null) groupsState.create(name, members)
                else groupsState.update(current.editingId, name, members)
                if (initialEditor != null) onDismiss() else screen = GroupsModalScreen.List
            },
            onCancel = {
                if (initialEditor != null) onDismiss() else screen = GroupsModalScreen.List
            },
        )
    }
}

@Composable
private fun GroupsListDialog(
    groups: List<MultiGroup>,
    full: Boolean,
    launchingId: String?,
    notice: String?,
    onLaunch: (MultiGroup) -> Unit,
    onCreate: () -> Unit,
    onEdit: (MultiGroup) -> Unit,
    onDelete: (MultiGroup) -> Unit,
    onClose: () -> Unit,
) {
    val look = LocalLook.current
    var confirmDeleteId by remember { mutableStateOf<String?>(null) }
    AlertDialog(
        onDismissRequest = onClose,
        title = { Text(tr("Stream groups")) },
        text = {
            Column(Modifier.widthIn(min = 380.dp, max = 460.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                if (!notice.isNullOrBlank()) {
                    Text(notice, color = look.warning, style = ThystType.bodySmall)
                }
                if (groups.isEmpty()) {
                    Text(
                        tr("Save channels you watch together to open whoever is live in one click."),
                        color = look.quiet,
                        style = ThystType.body,
                    )
                } else {
                    LazyColumn(Modifier.fillMaxWidth().heightIn(max = 320.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        items(groups, key = { it.id }) { group ->
                            val loading = launchingId == group.id
                            val confirming = confirmDeleteId == group.id
                            val source = remember { MutableInteractionSource() }
                            val hover by source.collectIsHoveredAsState()
                            val focus by source.collectIsFocusedAsState()
                            Row(
                                Modifier
                                    .fillMaxWidth()
                                    .clip(ThystShape.sm)
                                    .background(if ((hover || focus) && !confirming) look.text.copy(alpha = .07f) else Color.Transparent)
                                    .then(if (focus) Modifier.border(1.5.dp, look.accent, ThystShape.sm) else Modifier)
                                    .then(if (confirming || launchingId != null) Modifier else Modifier.pointerHoverIcon(PointerIcon.Hand))
                                    .clickable(
                                        interactionSource = source,
                                        indication = null,
                                        enabled = !confirming && launchingId == null,
                                        role = Role.Button,
                                        onClickLabel = tr("Watch {0}", group.name),
                                        onClick = { onLaunch(group) },
                                    )
                                    .padding(horizontal = 8.dp, vertical = 7.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                if (loading) {
                                    CircularProgressIndicator(Modifier.size(16.dp), color = look.accent, strokeWidth = 2.dp)
                                } else {
                                    TIconGlyph(TIcon.Play, if (hover || focus) look.accent else look.quiet, size = 14.dp)
                                }
                                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                    Text(group.name, color = look.text, style = ThystType.cardTitle, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    Text(
                                        group.members.joinToString(", ") { it.label },
                                        color = look.quiet,
                                        style = ThystType.caption,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                                if (confirming) {
                                    TButton(tr("Delete"), ButtonVariant.Danger, compact = true) {
                                        confirmDeleteId = null
                                        onDelete(group)
                                    }
                                    TButton(tr("Cancel"), ButtonVariant.Ghost, compact = true) { confirmDeleteId = null }
                                } else {
                                    TIconButton(TIcon.Edit, tr("Edit {0}", group.name), size = 28.dp, iconSize = 14.dp, tint = look.quiet) {
                                        confirmDeleteId = null
                                        onEdit(group)
                                    }
                                    TIconButton(TIcon.Close, tr("Delete {0}", group.name), size = 28.dp, iconSize = 14.dp, tint = look.quiet) {
                                        confirmDeleteId = group.id
                                    }
                                }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            if (groups.isEmpty()) {
                TButton(tr("Create group"), ButtonVariant.Primary, onClick = onCreate)
            } else {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    if (!full) {
                        TButton(tr("New group"), ButtonVariant.Secondary, icon = TIcon.Plus, compact = true, onClick = onCreate)
                    }
                    TextButton(onClose) { Text(tr("Done")) }
                }
            }
        },
        dismissButton = if (groups.isEmpty()) ({ TextButton(onClose) { Text(tr("Cancel")) } }) else null,
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun GroupEditorDialog(
    editingId: String?,
    initialName: String,
    initialMembers: List<MultiGroupMember>,
    account: TwitchAccountState,
    searchChannels: suspend (String) -> List<HelixItem>,
    onSave: (String, List<MultiGroupMember>) -> Unit,
    onCancel: () -> Unit,
) {
    val look = LocalLook.current
    var name by remember(editingId, initialName) { mutableStateOf(initialName) }
    var members by remember(editingId, initialMembers) { mutableStateOf(initialMembers) }
    var query by remember { mutableStateOf("") }
    var found by remember { mutableStateOf<List<HelixItem>?>(null) }
    var searchError by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(Unit) { account.refreshLive() }
    LaunchedEffect(query.trim()) {
        found = null
        searchError = null
        val trimmed = query.trim().removePrefix("@")
        if (trimmed.isEmpty()) return@LaunchedEffect
        delay(300)
        found = try {
            searchChannels(trimmed)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            searchError = (e as? HelixException)?.message ?: tr("Unable to load Twitch. Please try again.")
            emptyList()
        }
    }

    fun addMember(member: MultiGroupMember) {
        if (members.size >= MultiGroups.MAX_MEMBERS || members.any { it.login == member.login }) return
        members = members + member
    }

    val followedLive = if (account.livePopular) emptyList() else account.liveNow
    val followedSuggestions = remember(account.shelf.follows, followedLive) {
        (followedLive + account.shelf.follows)
            .filter { it.kind == HelixKind.CHANNEL || it.kind == HelixKind.STREAM }
            .distinctBy { it.login.lowercase() }
    }

    fun addTyped() {
        val trimmed = query.trim().removePrefix("@")
        if (trimmed.isEmpty()) return
        val exact = (found.orEmpty() + followedSuggestions)
            .firstOrNull { it.login.equals(trimmed, true) }
            ?.let(MultiGroupMember::of)
        val member = exact ?: MultiGroupMember.byLogin(trimmed) ?: return
        addMember(member)
        query = ""
    }

    val canSave = cleanGroupName(name) != null && members.isNotEmpty()
    val typedMember = remember(query) { MultiGroupMember.byLogin(query) }
    val rows = remember(query, found, followedSuggestions) {
        (if (query.isNotBlank()) found.orEmpty() else followedSuggestions).distinctBy { it.login.lowercase() }
    }

    AlertDialog(
        onDismissRequest = onCancel,
        title = { Text(if (editingId == null) tr("New stream group") else tr("Edit stream group")) },
        text = {
            Column(Modifier.widthIn(min = 380.dp, max = 460.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                TwitchInput(
                    value = name,
                    hint = tr("Group name"),
                    modifier = Modifier.fillMaxWidth(),
                    onChange = { name = it.take(MultiGroups.MAX_NAME) },
                    submit = { if (canSave) onSave(name, members) },
                )
                if (members.isEmpty()) {
                    Text(tr("No channels added yet."), color = look.quiet, style = ThystType.caption)
                } else {
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        for (member in members) {
                            TButton(
                                label = member.label,
                                variant = ButtonVariant.Subtle,
                                trailingIcon = TIcon.Close,
                                active = true,
                                compact = true,
                                description = tr("Remove {0}", member.label),
                            ) { members = members.filterNot { it.login == member.login } }
                        }
                    }
                }
                HorizontalDivider(color = look.line)
                TwitchInput(
                    value = query,
                    hint = tr("Find a channel or type a username"),
                    modifier = Modifier.fillMaxWidth(),
                    onChange = { query = it.take(60) },
                    submit = ::addTyped,
                )
                searchError?.let { Text(it, color = look.warning, style = ThystType.caption) }
                LazyColumn(Modifier.fillMaxWidth().height(200.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    if (typedMember != null && members.none { it.login == typedMember.login } && rows.none { it.login.equals(typedMember.login, true) }) {
                        item("typed:${typedMember.login}") {
                            GroupMemberChoice(typedMember.label, "@${typedMember.login}", added = false, full = members.size >= MultiGroups.MAX_MEMBERS) {
                                addMember(typedMember)
                                query = ""
                            }
                        }
                    }
                    items(rows, key = { it.login.lowercase() }) { item ->
                        val member = MultiGroupMember.of(item) ?: return@items
                        val added = members.any { it.login == member.login }
                        GroupMemberChoice(
                            title = member.label,
                            subtitle = if (item.live) tr("Live") else "@${member.login}",
                            added = added,
                            full = members.size >= MultiGroups.MAX_MEMBERS,
                            login = member.login,
                        ) {
                            if (added) members = members.filterNot { it.login == member.login }
                            else addMember(member)
                        }
                    }
                    if (rows.isEmpty() && typedMember == null && searchError == null && query.isNotBlank() && found != null) {
                        item("empty") {
                            Text(
                                tr("No results. Try a different name."),
                                Modifier.padding(vertical = 8.dp),
                                color = look.quiet,
                                style = ThystType.caption,
                            )
                        }
                    }
                }
            }
        },
        confirmButton = {
            TButton(
                label = if (editingId == null) tr("Create group") else tr("Save changes"),
                variant = ButtonVariant.Primary,
                enabled = canSave,
            ) { onSave(name, members) }
        },
        dismissButton = { TextButton(onCancel) { Text(tr("Cancel")) } },
    )
}

@Composable
private fun GroupMemberChoice(
    title: String,
    subtitle: String,
    added: Boolean,
    full: Boolean,
    login: String = "",
    onClick: () -> Unit,
) {
    val look = LocalLook.current
    val enabled = added || !full
    val source = remember { MutableInteractionSource() }
    val hover by source.collectIsHoveredAsState()
    val focus by source.collectIsFocusedAsState()
    Row(
        Modifier
            .fillMaxWidth()
            .clip(ThystShape.sm)
            .background(if ((hover || focus) && enabled) look.text.copy(alpha = .07f) else Color.Transparent)
            .then(if (focus) Modifier.border(1.5.dp, look.accent, ThystShape.sm) else Modifier)
            .then(if (enabled) Modifier.pointerHoverIcon(PointerIcon.Hand) else Modifier)
            .clickable(source, null, enabled = enabled, role = Role.Button, onClickLabel = if (added) tr("Remove {0}", title) else tr("Add {0}", title), onClick = onClick)
            .padding(horizontal = 6.dp, vertical = 5.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        TChannelAvatar(title, size = 28.dp, login = login)
        Column(Modifier.weight(1f)) {
            Text(title, color = look.text, style = ThystType.cardTitle, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(subtitle, color = look.quiet, style = ThystType.caption, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        TIconGlyph(if (added) TIcon.Check else TIcon.Plus, if (added) look.good else look.quiet, size = 15.dp)
    }
}

/** Shown when more than [MULTI_MOST] members of a group are live, pre-selecting the top 4 by viewer count. */
@Composable
private fun PickLiveGroupDialog(
    group: MultiGroup,
    live: List<HelixItem>,
    shield: SpoilerShield,
    spoilerShield: Boolean,
    onWatch: (List<HelixItem>) -> Unit,
    onDismiss: () -> Unit,
) {
    val look = LocalLook.current
    var selected by remember(group, live) { mutableStateOf(live.take(MULTI_MOST).map { it.login.lowercase() }.toSet()) }
    val chosen = remember(live, selected) { live.filter { it.login.lowercase() in selected } }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(tr("Choose up to {0} streams", MULTI_MOST)) },
        text = {
            Column(Modifier.widthIn(min = 380.dp, max = 460.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(tr("{0} channels in “{1}” are live.", live.size, group.name), color = look.quiet, style = ThystType.bodySmall)
                LazyColumn(Modifier.fillMaxWidth().heightIn(max = 320.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    items(live, key = { it.login.lowercase() }) { item ->
                        val key = item.login.lowercase()
                        val picked = key in selected
                        val canPick = picked || selected.size < MULTI_MOST
                        val covered = shield.view(item, spoilerShield).title
                        val source = remember { MutableInteractionSource() }
                        val hover by source.collectIsHoveredAsState()
                        val focus by source.collectIsFocusedAsState()
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .clip(ThystShape.sm)
                                .background(if (picked) look.accentSubtle else if ((hover || focus) && canPick) look.text.copy(alpha = .07f) else Color.Transparent)
                                .then(if (focus) Modifier.border(1.5.dp, look.accent, ThystShape.sm) else Modifier)
                                .then(if (canPick) Modifier.pointerHoverIcon(PointerIcon.Hand) else Modifier)
                                .toggleable(value = picked, interactionSource = source, indication = null, enabled = canPick, role = Role.Checkbox) {
                                    selected = if (picked) selected - key else selected + key
                                }
                                .padding(horizontal = 8.dp, vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            TChannelAvatar(item.title, size = 30.dp, login = item.login)
                            Column(Modifier.weight(1f)) {
                                Text(item.title, color = look.text, style = ThystType.cardTitle, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                val meta = listOfNotNull(
                                    item.gameName.ifBlank { null },
                                    item.viewers?.takeUnless { covered }?.let { tr("{0} viewers", compactCount(it)) },
                                ).joinToString(" · ")
                                if (meta.isNotBlank()) {
                                    Text(meta, color = look.quiet, style = ThystType.caption, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                }
                            }
                            if (picked) TIconGlyph(TIcon.Check, look.accent, size = 15.dp)
                        }
                    }
                }
            }
        },
        confirmButton = {
            val label = if (chosen.size == 1) tr("Watch {0}", chosen.single().title) else tr("Watch {0} streams", chosen.size)
            TButton(label, ButtonVariant.Primary, enabled = chosen.isNotEmpty()) { onWatch(chosen) }
        },
        dismissButton = { TextButton(onDismiss) { Text(tr("Cancel")) } },
    )
}
