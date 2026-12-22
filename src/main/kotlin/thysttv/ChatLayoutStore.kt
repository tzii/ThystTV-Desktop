package thysttv

import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.util.Base64

internal class ChatLayoutStore(
    private val directory: Path = Path.of(
        System.getenv("LOCALAPPDATA")?.takeIf { it.isNotBlank() }
            ?: System.getProperty("user.home"),
        if (System.getenv("LOCALAPPDATA").isNullOrBlank()) ".thysttv-preview" else "ThystTV-Preview",
        "chat-layouts",
    ),
) {
    private fun path(channel: String): Path {
        require(channel.toByteArray().size in 1..96)
        return directory.resolve("channel-" + Base64.getUrlEncoder().withoutPadding().encodeToString(channel.toByteArray()) + ".txt")
    }

    fun load(channel: String): DesktopChatLayout? = try {
        val file = path(channel)
        if (!Files.isRegularFile(file)) null else {
            val value = Files.newInputStream(file).use { it.readNBytes(129) }
            if (value.size > 128) null else {
                val parts = value.toString(Charsets.UTF_8).trim().split(',')
                val numbers = parts.mapNotNull { it.toFloatOrNull() }.filter { it.isFinite() }
                // Until 0.6.0 the chat couldn't be stretched, so there were three numbers.
                if (numbers.size != parts.size || (numbers.size != 3 && numbers.size != 5)) null
                else DesktopChatLayout(numbers[0], numbers[1], numbers[2], numbers.getOrElse(3) { 1f }, numbers.getOrElse(4) { 1f }).bounded()
            }
        }
    } catch (_: IOException) { null } catch (_: IllegalArgumentException) { null }

    fun save(channel: String, layout: DesktopChatLayout): Boolean {
        if (listOf(layout.x, layout.y, layout.scale, layout.wide, layout.tall).any { !it.isFinite() }) return false
        return try {
            val destination = path(channel)
            Files.createDirectories(directory)
            val temp = Files.createTempFile(directory, ".chat-", ".tmp")
            try {
                Files.writeString(temp, layout.bounded().run { "$x,$y,$scale,$wide,$tall" })
                try { Files.move(temp, destination, ATOMIC_MOVE, REPLACE_EXISTING) }
                catch (_: AtomicMoveNotSupportedException) { Files.move(temp, destination, REPLACE_EXISTING) }
                true
            } finally { Files.deleteIfExists(temp) }
        } catch (_: IOException) { false } catch (_: IllegalArgumentException) { false }
    }
}
