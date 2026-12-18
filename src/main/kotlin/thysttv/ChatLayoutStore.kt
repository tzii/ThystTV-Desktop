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
                if (parts.size != 3) null else {
                    val numbers = parts.mapNotNull { it.toFloatOrNull() }
                    if (numbers.size != 3 || numbers.any { !it.isFinite() }) null
                    else DesktopChatLayout(numbers[0].coerceIn(0f,1f),
                        numbers[1].coerceIn(0f,1f), numbers[2].coerceIn(.7f,1.35f))
                }
            }
        }
    } catch (_: IOException) { null } catch (_: IllegalArgumentException) { null }

    fun save(channel: String, layout: DesktopChatLayout): Boolean {
        if (!layout.x.isFinite() || !layout.y.isFinite() || !layout.scale.isFinite()) return false
        return try {
            val destination = path(channel)
            Files.createDirectories(directory)
            val temp = Files.createTempFile(directory, ".chat-", ".tmp")
            try {
                Files.writeString(temp, "${layout.x.coerceIn(0f,1f)},${layout.y.coerceIn(0f,1f)},${layout.scale.coerceIn(.7f,1.35f)}")
                try { Files.move(temp, destination, ATOMIC_MOVE, REPLACE_EXISTING) }
                catch (_: AtomicMoveNotSupportedException) { Files.move(temp, destination, REPLACE_EXISTING) }
                true
            } finally { Files.deleteIfExists(temp) }
        } catch (_: IOException) { false } catch (_: IllegalArgumentException) { false }
    }
}
