package thysttv

import java.nio.file.Files
import java.nio.file.Path
import org.openani.mediamp.mpv.MpvMediampPlayer

/**
 * Loads mpv and FFmpeg from the "player" folder next to the app, or from `thysttv.player` in a run from source. MediaMP
 * on its own would unpack them into a new temporary folder at every start, and Windows doesn't let that be deleted.
 */
internal val playerReady: Unit by lazy { preparePlayer() }

internal fun preparePlayer() {
    val folder = System.getProperty("thysttv.player")?.let(Path::of) ?: shippedPlayer()
    if (folder == null) MpvMediampPlayer.prepareLibraries()
    else MpvMediampPlayer.prepareLibraries(folder.toString(), extractRuntimeLibrary = false)
}

private fun shippedPlayer(): Path? = runCatching {
    val jar = Path.of(TwitchEmbedHost::class.java.protectionDomain.codeSource.location.toURI()).toRealPath()
    if (!Files.isRegularFile(jar) || jar.parent.fileName.toString() != "app") return null
    jar.parent.resolveSibling("player").takeIf { Files.isRegularFile(it.resolve("mediampv.dll")) }
}.getOrNull()
