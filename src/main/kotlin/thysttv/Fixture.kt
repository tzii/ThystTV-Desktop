package thysttv

import java.nio.file.Files
import java.nio.file.FileSystemException
import java.nio.file.Path
import kotlin.io.path.outputStream

internal fun fixtureSegments(playlist: String): List<String> {
    require(playlist.lineSequence().firstOrNull() == "#EXTM3U") { "Invalid fixture playlist" }
    val segments = playlist.lineSequence().map(String::trim)
        .filter { it.isNotBlank() && !it.startsWith("#") }.distinct().toList()
    require(segments.isNotEmpty() && segments.all { it.matches(Regex("(?:vod)?segment[0-9]{2}\\.ts")) }) {
        "Fixture playlist contains an invalid segment"
    }
    return segments
}

internal class Fixture private constructor(private val directory: Path) : AutoCloseable {
    val uri: String get() = uriFor("demo.m3u8")
    fun uriFor(name: String): String {
        require(name == "demo.m3u8" || name == "vod.m3u8")
        return directory.resolve(name).toUri().toASCIIString()
    }

    override fun close() {
        repeat(8) { attempt ->
            if (!Files.exists(directory)) return
            try {
                Files.newDirectoryStream(directory).use { contents ->
                    contents.forEach { Files.deleteIfExists(it) }
                }
                Files.deleteIfExists(directory)
                return
            } catch (e: FileSystemException) {
                // libmpv closes asynchronously; Windows may still hold a segment briefly.
                if (attempt == 7) throw e
                Thread.sleep(100)
            }
        }
    }

    companion object {
        fun open(): Fixture {
            val root = Files.createTempDirectory("thysttv-fixture-")
            val fixture = Fixture(root)
            try {
                fun resource(name: String) = checkNotNull(Fixture::class.java.getResourceAsStream("/fixture/$name")) {
                    "Missing bundled fixture: $name"
                }
                for (name in listOf("demo.m3u8", "vod.m3u8")) {
                    val playlist = resource(name).bufferedReader().use { it.readText() }
                    for (segment in fixtureSegments(playlist)) {
                        resource(segment).use { input -> root.resolve(segment).outputStream().use { input.copyTo(it) } }
                    }
                    Files.writeString(root.resolve(name), playlist)
                }
                return fixture
            } catch (e: Exception) {
                try { fixture.close() } catch (cleanup: Exception) { e.addSuppressed(cleanup) }
                throw e
            }
        }
    }
}
