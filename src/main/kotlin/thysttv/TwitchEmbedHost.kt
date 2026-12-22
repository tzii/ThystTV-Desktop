package thysttv

import com.sun.jna.Native
import com.sun.jna.Pointer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import java.awt.Canvas
import java.awt.Component
import java.awt.Desktop
import java.awt.EventQueue
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.URI
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit

internal enum class TwitchEmbedKind(val wire: String) { CHANNEL("channel"), VIDEO("video"), CLIP("clip") }

internal class TwitchEmbedTarget private constructor(
    val kind: TwitchEmbedKind, val id: String, val url: String, val title: String, val broadcasterId: String,
) {
    companion object {
        private val numericId = Regex("[0-9]{1,20}")
        private val login = Regex("[A-Za-z0-9_]{1,25}")
        private val slug = Regex("[A-Za-z0-9_-]{1,160}")

        /** Derive the target, never forward HelixItem.url or any remote URL. */
        fun from(item: HelixItem): TwitchEmbedTarget? {
            val kind: TwitchEmbedKind
            val id: String
            val url: String
            when (item.kind) {
                HelixKind.STREAM, HelixKind.CHANNEL -> {
                    kind = TwitchEmbedKind.CHANNEL
                    id = item.login.lowercase().takeIf(login::matches) ?: return null
                    url = TwitchLink.parse(id)?.url ?: return null
                }
                HelixKind.VIDEO -> {
                    kind = TwitchEmbedKind.VIDEO
                    id = item.id.takeIf(numericId::matches) ?: return null
                    url = "https://www.twitch.tv/videos/$id"
                }
                HelixKind.CLIP -> {
                    kind = TwitchEmbedKind.CLIP
                    id = item.id.takeIf(slug::matches) ?: return null
                    url = TwitchLink.parse("https://clips.twitch.tv/$id")?.url ?: return null
                }
                HelixKind.GAME -> return null
            }
            return TwitchEmbedTarget(kind, id, url,
                item.title.take(500).filterNot(Char::isISOControl).ifBlank { id },
                item.broadcasterId.takeIf(numericId::matches).orEmpty())
        }
    }
}

internal sealed interface TwitchEmbedEvent {
    data object Ready : TwitchEmbedEvent
    data object FrameLoaded : TwitchEmbedEvent
    data object Playing : TwitchEmbedEvent
    data object Paused : TwitchEmbedEvent
    data object Ended : TwitchEmbedEvent
    data object ResumeUnavailable : TwitchEmbedEvent
    data object Closed : TwitchEmbedEvent
    data class Position(val positionMs: Long, val durationMs: Long? = null) : TwitchEmbedEvent
    data class Failure(val message: String, val code: String) : TwitchEmbedEvent
}

internal const val TWITCH_MAX_RESUME_MS = 604_800_000L // seven days
private const val HOST_FRAME_LIMIT = 4096
private const val HOST_WAIT_MS = 450L
/** Usually well under a second. The helper also deletes its browser profile, which can take it up to 3 s. */
private const val HOST_CLOSE_MS = 4_000L

private fun hostFailure(code: String): TwitchEmbedEvent.Failure {
    val safeCode = when (code) {
        "native-unavailable", "invalid-request", "invalid-parent", "runtime-missing", "webview-init",
        "player-navigation", "embed-script", "player-timeout", "browser-process", "host-failed",
        "malformed-ipc", "disconnected", "host-busy" -> code
        else -> "host-failed"
    }
    val message = when (safeCode) {
        "native-unavailable" -> tr("The Windows Twitch player helper isn’t available. Open on Twitch in your browser.")
        "invalid-request" -> tr("This video or channel couldn’t be opened here. Try Twitch in your browser.")
        "invalid-parent" -> tr("The player can’t open inside this window. Try a separate player window or open Twitch.")
        "runtime-missing" -> tr("Microsoft Edge WebView2 Runtime is missing. Install it or open Twitch in your browser.")
        "player-timeout" -> tr("Twitch’s player didn’t load in time. Retry or open Twitch in your browser.")
        "player-navigation", "embed-script" -> tr("The embedded Twitch player couldn’t load. Open Twitch in your browser.")
        "disconnected" -> tr("The Twitch player closed unexpectedly. Reopen it or open Twitch in your browser.")
        "host-busy" -> tr("Another playback session is still closing. Try again.")
        else -> tr("The Twitch player couldn’t start or continue. Try again or open Twitch in your browser.")
    }
    return TwitchEmbedEvent.Failure(message, safeCode)
}

internal fun twitchEmbedRequest(target: TwitchEmbedTarget, resumeMs: Long, fullVodPage: Boolean = false, chat: Boolean = false): String {
    require(!fullVodPage || target.kind == TwitchEmbedKind.VIDEO)
    require(!chat || target.kind == TwitchEmbedKind.CHANNEL)
    return buildJsonObject {
        put("command", if (chat) "chat" else if (fullVodPage) "watch-page" else "play")
        put("kind", target.kind.wire)
        put("id", target.id)
        put("resumeMs", if (target.kind == TwitchEmbedKind.VIDEO)
            resumeMs.coerceIn(0L, TWITCH_MAX_RESUME_MS) else 0L)
    }.toString()
}

private fun JsonObject.string(key: String) =
    (get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content
private fun JsonObject.long(key: String) =
    (get(key) as? JsonPrimitive)?.takeUnless { it.isString }?.longOrNull

internal fun parseEmbedEvent(line: String): TwitchEmbedEvent {
    val root = if (line.length in 2..HOST_FRAME_LIMIT) {
        try { Json.parseToJsonElement(line) as? JsonObject } catch (_: IllegalArgumentException) { null }
    } else null
    if (root == null) return hostFailure("malformed-ipc")
    return when (root.string("event")) {
        "ready" -> TwitchEmbedEvent.Ready
        "frame-loaded" -> TwitchEmbedEvent.FrameLoaded
        "playing" -> TwitchEmbedEvent.Playing
        "paused" -> TwitchEmbedEvent.Paused
        "ended" -> TwitchEmbedEvent.Ended
        "resume-unavailable" -> TwitchEmbedEvent.ResumeUnavailable
        "closed" -> TwitchEmbedEvent.Closed
        "error" -> hostFailure(root.string("code").orEmpty())
        "position" -> {
            val position = root.long("positionMs")?.takeIf { it in 0..TWITCH_MAX_RESUME_MS }
                ?: return hostFailure("malformed-ipc")
            val duration = root.long("durationMs")?.takeIf { it in 1..TWITCH_MAX_RESUME_MS }
            TwitchEmbedEvent.Position(position.coerceAtMost(duration ?: TWITCH_MAX_RESUME_MS), duration)
        }
        else -> hostFailure("malformed-ipc")
    }
}

private fun readFrame(source: InputStream): String? {
    val frame = ByteArrayOutputStream(128)
    while (true) {
        val n = source.read()
        if (n == -1) return if (frame.size() == 0) null else throw InvalidEmbedFrame()
        if (n == '\n'.code) {
            val bytes = frame.toByteArray()
            val length = if (bytes.lastOrNull() == '\r'.code.toByte()) bytes.size - 1 else bytes.size
            return Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes, 0, length)).toString()
        }
        if (frame.size() >= HOST_FRAME_LIMIT) throw InvalidEmbedFrame()
        frame.write(n)
    }
}
private class InvalidEmbedFrame : Exception()

internal interface EmbedProcess {
    val output: InputStream
    val input: OutputStream
    fun finish()
}

internal class ProcessEmbed(private val child: Process) : EmbedProcess {
    override val output: InputStream get() = child.inputStream
    override val input: OutputStream get() = child.outputStream
    override fun finish() {
        // The helper is private to this collector. Close stdin, give WebView2 time
        // to dispose, then terminate a stuck helper. Never target a browser by name.
        ignoreCloseFailure {
            input.write("{\"command\":\"close\"}\n".toByteArray(Charsets.UTF_8))
            input.flush()
        }
        ignoreCloseFailure { input.close() }
        try {
            if (!child.waitFor(HOST_CLOSE_MS, TimeUnit.MILLISECONDS)) {
                child.destroy()
                if (!child.waitFor(HOST_WAIT_MS, TimeUnit.MILLISECONDS)) {
                    child.destroyForcibly()
                    child.waitFor(HOST_WAIT_MS, TimeUnit.MILLISECONDS)
                }
            }
        } finally {
            ignoreCloseFailure { output.close() }
        }
    }
}

private inline fun ignoreCloseFailure(close: () -> Unit) {
    try { close() } catch (_: Exception) { /* Stop is best-effort; do not surface process details. */ }
}

private fun locateHost(): Path? = runCatching {
    if (!System.getProperty("os.name").startsWith("Windows", true) ||
        System.getProperty("os.arch").lowercase() !in setOf("amd64", "x86_64")) return null
    val jar = Path.of(TwitchEmbedHost::class.java.protectionDomain.codeSource.location.toURI()).toRealPath()
    if (!Files.isRegularFile(jar) || jar.parent.fileName.toString() != "app") return null
    val root = jar.parent.parent
    val expected = root.resolve("player-host").resolve("ThystTV.PlayerHost.exe")
    val actual = expected.toRealPath()
    expected.takeIf { actual == expected && Files.isRegularFile(actual) }
}.getOrNull()

private fun nativeParent(component: Component): String? = try {
    var hwnd: Long? = null
    fun read() {
        if (component is Canvas && component.isDisplayable) {
            hwnd = Pointer.nativeValue(Native.getComponentPointer(component)).takeUnless { it == 0L }
        }
    }
    if (EventQueue.isDispatchThread()) read() else EventQueue.invokeAndWait(::read)
    hwnd?.let(java.lang.Long::toUnsignedString)
} catch (_: Exception) { null } catch (_: LinkageError) { null }

private fun startHost(path: Path, parent: String): EmbedProcess {
    val builder = ProcessBuilder(path.toString(), "--parent", parent)
        .directory(path.parent.toFile()).redirectError(ProcessBuilder.Redirect.DISCARD)
    // Parent environment can contain service credentials and WebView2 overrides.
    val preserve = setOf("SYSTEMROOT", "WINDIR", "SYSTEMDRIVE", "LOCALAPPDATA", "APPDATA",
        "USERPROFILE", "TEMP", "TMP", "PROGRAMFILES", "PROGRAMFILES(X86)", "PROGRAMDATA", "PUBLIC", "LANG")
    builder.environment().entries.removeIf { it.key.uppercase() !in preserve }
    return ProcessEmbed(builder.start())
}

/**
 * Launch the official embed helper. This bridge passes only a canonical media ID,
 * optional local VoD position, and the HWND of the app's own native canvas.
 * No account tokens, session cookies, app arguments or arbitrary URLs cross stdio.
 * This is a private loopback-development host (not a hosted public embed).
 */
internal class TwitchEmbedHost(
    private val locate: () -> Path? = ::locateHost,
    private val start: (Path, String) -> EmbedProcess = ::startHost,
    private val parentHandle: (Component) -> String? = ::nativeParent,
    private val browser: (URI) -> Unit = { Desktop.getDesktop().browse(it) },
    private val startupTimeoutMs: Long = 30_000L,
    private val busyTimeoutMs: Long = HOST_CLOSE_MS + 1_000L,
) {
    private val active = Mutex()

    fun available(): Boolean = locate() != null

    suspend fun openBrowser(target: TwitchEmbedTarget, resumeMs: Long? = null): Boolean = withContext(Dispatchers.IO) {
        try {
            val seconds = resumeMs?.coerceIn(0L, TWITCH_MAX_RESUME_MS)?.div(1000)
            val url = if (target.kind == TwitchEmbedKind.VIDEO && seconds != null) "${target.url}?t=${seconds}s" else target.url
            browser(URI.create(url))
            true
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) { false }
    }

    /** Collecting owns the helper. Normal completion, cancellation or error always closes it. */
    fun launch(
        target: TwitchEmbedTarget,
        resumeMs: Long = 0,
        parent: Component? = null,
        fullVodPage: Boolean = false,
        /** Twitch's own chat page for the channel. */
        chat: Boolean = false,
    ): Flow<TwitchEmbedEvent> = flow {
        if (fullVodPage && (target.kind != TwitchEmbedKind.VIDEO || parent != null) ||
            chat && (target.kind != TwitchEmbedKind.CHANNEL || parent != null || fullVodPage)) {
            emit(hostFailure("invalid-request"))
            return@flow
        }
        val path = locate()
        if (path == null) {
            emit(hostFailure("native-unavailable"))
            return@flow
        }
        val hwnd = if (parent == null) "0" else withContext(Dispatchers.IO) {
            parentHandle(parent)?.takeIf { it.length in 1..20 && it != "0" && it.all { c -> c in '0'..'9' } }
        }
        if (hwnd == null) {
            emit(hostFailure("invalid-parent"))
            return@flow
        }
        var locked = false
        var process: EmbedProcess? = null
        try {
            // A retry can start while the previous flow tears down. Wait briefly
            // rather than spawning a second helper or failing an ordinary retry.
            if (withTimeoutOrNull(busyTimeoutMs) {
                active.lock()
                locked = true
            } == null) {
                emit(hostFailure("host-busy"))
                return@flow
            }
            // Save the child inside this block: prompt cancellation while switching
            // dispatchers must not discard a Process that has already started.
            withContext(NonCancellable + Dispatchers.IO) {
                process = try { start(path, hwnd) } catch (_: Exception) { null }
            }
            val child = process
            if (child == null) {
                emit(hostFailure("host-failed"))
                return@flow
            }
            coroutineScope {
                val frames = Channel<TwitchEmbedEvent>(16)
                val reader = launch(Dispatchers.IO) {
                    try {
                        val input = BufferedInputStream(child.output)
                        while (true) {
                            ensureActive()
                            val line = readFrame(input) ?: break
                            val event = parseEmbedEvent(line)
                            frames.send(event)
                            if (event is TwitchEmbedEvent.Failure || event == TwitchEmbedEvent.Closed) break
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: InvalidEmbedFrame) {
                        frames.send(hostFailure("malformed-ipc"))
                    } catch (_: java.nio.charset.CharacterCodingException) {
                        frames.send(hostFailure("malformed-ipc"))
                    } catch (_: Exception) {
                        frames.send(hostFailure("disconnected"))
                    } finally {
                        frames.close()
                    }
                }
                try {
                    val wrote = withContext(Dispatchers.IO) {
                        try {
                            child.input.write((twitchEmbedRequest(target, resumeMs, fullVodPage, chat) + "\n").toByteArray(Charsets.UTF_8))
                            child.input.flush()
                            true
                        } catch (e: CancellationException) { throw e }
                        catch (_: Exception) { false }
                    }
                    val first = if (!wrote) hostFailure("disconnected") else
                        withTimeoutOrNull(startupTimeoutMs) {
                            frames.receiveCatching().getOrNull() ?: hostFailure("disconnected")
                        } ?: hostFailure("player-timeout")
                    when (first) {
                        is TwitchEmbedEvent.Failure, TwitchEmbedEvent.Closed -> emit(first)
                        TwitchEmbedEvent.Ready, TwitchEmbedEvent.FrameLoaded -> {
                            if ((first == TwitchEmbedEvent.FrameLoaded) != (target.kind == TwitchEmbedKind.CLIP)) {
                                emit(hostFailure("malformed-ipc"))
                                return@coroutineScope
                            }
                            emit(first)
                            while (true) {
                                val event = frames.receiveCatching().getOrNull()
                                if (event == null) {
                                    emit(hostFailure("disconnected"))
                                    break
                                }
                                if (event == TwitchEmbedEvent.Ready || event == TwitchEmbedEvent.FrameLoaded) continue
                                if ((fullVodPage || chat) && event !is TwitchEmbedEvent.Failure && event != TwitchEmbedEvent.Closed) {
                                    emit(hostFailure("malformed-ipc"))
                                    break
                                }
                                val vodOnly = event is TwitchEmbedEvent.Position || event == TwitchEmbedEvent.ResumeUnavailable
                                if (!vodOnly || target.kind == TwitchEmbedKind.VIDEO) emit(event)
                                if (event is TwitchEmbedEvent.Failure || event == TwitchEmbedEvent.Closed) break
                            }
                        }
                        else -> emit(hostFailure("malformed-ipc"))
                    }
                } finally {
                    reader.cancel()
                    withContext(NonCancellable + Dispatchers.IO) {
                        ignoreCloseFailure { child.finish() }
                        process = null
                    }
                }
            }
        } finally {
            try {
                withContext(NonCancellable + Dispatchers.IO) { process?.let { ignoreCloseFailure { it.finish() } } }
            } finally { if (locked) active.unlock() }
        }
    }
}
