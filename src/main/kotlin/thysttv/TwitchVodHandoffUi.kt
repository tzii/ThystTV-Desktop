package thysttv

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import java.awt.Toolkit
import java.awt.datatransfer.StringSelection

@Composable
internal fun TwitchVodHandoffDialog(
    session: TwitchSession?,
    onWatch: (TwitchVodHandoff) -> Unit,
    onDismiss: () -> Unit,
) {
    // Don't read the clipboard automatically or keep the text in saveable state.
    var input by remember(session?.userId) { mutableStateOf("") }
    val handoff = remember(input, session?.userId) {
        TwitchVodHandoff.parseLink(input) ?: session?.userId?.let { TwitchVodHandoff.parseForAccount(it, input) }
    }
    val error = if (input.isBlank() || handoff != null) null else if (TwitchVodHandoff.resemblesAccountCode(input)) {
        if (session == null) tr("Sign in with the Twitch account that created this code.")
        else tr("This code is invalid or belongs to a different Twitch account.")
    } else tr("Use a Twitch VoD link that includes a timestamp, or a ThystTV resume code.")
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(tr("Continue from another device")) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(tr("Paste a timestamped Twitch VoD link or a resume code from the same Twitch account. Nothing opens until you choose Watch."))
                OutlinedTextField(
                    value = input,
                    onValueChange = { input = it.take(2048) },
                    label = { Text(tr("Timestamped link or resume code")) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth().keepTyping(),
                    isError = error != null,
                )
                error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            }
        },
        confirmButton = {
            Button(onClick = { handoff?.let(onWatch) }, enabled = handoff != null) { Text(tr("Watch")) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(tr("Cancel")) } },
    )
}

@Composable
internal fun TwitchVodHandoffCopyAction(
    vodId: String,
    positionMillis: Long?,
    session: TwitchSession?,
    modifier: Modifier = Modifier,
) {
    // Snapshot the selected position on click, not when pressing a choice later.
    var selected by remember(vodId, session?.userId) { mutableStateOf<TwitchVodHandoff?>(null) }
    var feedback by remember(vodId, session?.userId) { mutableStateOf<String?>(null) }
    TextButton(onClick = {
        val position = positionMillis
        if (position != null) selected = TwitchVodHandoff.fromPosition(vodId, position)
        feedback = null
    }, modifier = modifier, enabled = positionMillis != null) { Text(tr("Resume link")) }
    val handoff = selected ?: return
    val code = session?.userId?.let(handoff::accountCode)
    fun copy(data: String, confirmation: String) {
        feedback = if (writeClipboard(data)) confirmation else tr("Couldn’t copy. Try again.")
    }
    AlertDialog(
        onDismissRequest = { selected = null },
        title = { Text(tr("Continue on another device")) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(tr("Copy the Twitch link to open this VoD at the same spot on Android. Use a resume code to restrict the handoff to the same Twitch account in ThystTV."))
                feedback?.let { Text(it) }
            }
        },
        confirmButton = { Button(onClick = { copy(handoff.url, tr("Timestamped link copied.")) }) { Text(tr("Copy link")) } },
        dismissButton = {
            if (code != null) TextButton(onClick = { copy(code, tr("Resume code copied.")) }) { Text(tr("Copy code")) }
            else TextButton(onClick = { selected = null }) { Text(tr("Close")) }
        },
    )
}

internal fun writeClipboard(value: String): Boolean = try {
    Toolkit.getDefaultToolkit().systemClipboard.setContents(StringSelection(value), null)
    true
} catch (_: Exception) { false }
