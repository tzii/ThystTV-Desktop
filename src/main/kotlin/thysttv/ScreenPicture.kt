package thysttv

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Popup
import com.sun.jna.platform.win32.KnownFolders
import com.sun.jna.platform.win32.Shell32Util
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.openani.mediamp.features.Screenshots
import org.openani.mediamp.mpv.MpvMediampPlayer
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter

private val pictureTime = DateTimeFormatter.ofPattern("yyyy-MM-dd HH.mm.ss")

/** Saves what the video shows, as large as the stream is and without the chat. Null when that didn't work. */
internal suspend fun savePicture(player: MpvMediampPlayer, name: String, folder: Path = picturesFolder.resolve("ThystTV"), now: LocalDateTime = LocalDateTime.now()): Path? = withContext(Dispatchers.IO) {
    try {
        Files.createDirectories(folder)
        val start = "${name.replace(Regex("[^\\p{L}\\p{N}_ -]"), " ").trim().take(60).ifEmpty { "ThystTV" }} - ${now.format(pictureTime)}"
        val file = generateSequence(1) { it + 1 }.map { folder.resolve(if (it == 1) "$start.png" else "$start ($it).png") }.first { !Files.exists(it) }
        // Mpv's own command can't read frames that stay on the graphics card; the library's draws one more.
        player.features[Screenshots]?.takeScreenshot(file.toString())
        file.takeIf { Files.isRegularFile(it) }
    } catch (_: IOException) { null } catch (e: CancellationException) { throw e } catch (_: RuntimeException) { null }
}

private val picturesFolder: Path by lazy {
    runCatching { Path.of(Shell32Util.getKnownFolderPath(KnownFolders.FOLDERID_Pictures)) }.getOrElse { Path.of(System.getProperty("user.home"), "Pictures") }
}

/** Whether the last picture was saved, and where. A new object each time, so that two in a row both show. */
internal class PictureResult(val file: Path?)

/** Says it for a moment, over whatever is on the screen. */
@Composable
internal fun PictureNotice(result: PictureResult, gone: () -> Unit) {
    val look = LocalLook.current
    LaunchedEffect(result) { delay(4_000); gone() }
    Popup(Alignment.TopCenter, IntOffset(0, 60)) {
        Row(
            Modifier.background(look.card, ThystShape.md).border(1.dp, look.outline, ThystShape.md).padding(start = 14.dp, end = 8.dp, top = 6.dp, bottom = 6.dp).semantics { liveRegion = LiveRegionMode.Polite },
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(if (result.file != null) tr("Picture saved") else tr("Couldn’t save the picture"), Modifier.heightIn(min = 28.dp).wrapContentHeight(), color = look.text, style = ThystType.body)
            result.file?.let { file -> TButton(tr("Show in folder"), ButtonVariant.Subtle, compact = true) {
                runCatching { ProcessBuilder("explorer.exe", "/select,", file.toString()).start() }
                gone()
            } }
        }
    }
}
