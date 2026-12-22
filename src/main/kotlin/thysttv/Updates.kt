package thysttv

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull
import java.io.IOException
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.security.DigestInputStream
import java.security.MessageDigest
import java.time.Duration
import java.util.zip.ZipInputStream
import kotlin.io.path.deleteIfExists
import kotlin.io.path.exists
import kotlin.io.path.isRegularFile

internal object AppVersion {
    /** The version in build.gradle.kts. */
    val current: String by lazy {
        AppVersion::class.java.getResourceAsStream("/thysttv-version.txt")?.use { it.readBytes().toString(Charsets.UTF_8).trim() }.orEmpty()
    }

    /** Compares the numbers in "0.10.0" or "v0.9.1-preview"; anything unreadable is never newer. */
    fun newer(candidate: String, than: String): Boolean {
        val (a, b) = (numbers(candidate) ?: return false) to (numbers(than) ?: return false)
        for (i in 0 until maxOf(a.size, b.size)) {
            val difference = a.getOrElse(i) { 0 }.compareTo(b.getOrElse(i) { 0 })
            if (difference != 0) return difference > 0
        }
        return false
    }

    private fun numbers(version: String): List<Int>? =
        Regex("v?(\\d{1,6}(?:\\.\\d{1,6}){1,3})(?:[-+].*)?").matchEntire(version)?.groupValues?.get(1)?.split('.')?.map(String::toInt)
}

/** The folder of the portable package, or null when the app runs from its source. */
internal fun portableFolder(): Path? = runCatching {
    val jar = Path.of(AppVersion::class.java.protectionDomain.codeSource.location.toURI()).toRealPath()
    jar.parent.parent.takeIf { jar.isRegularFile() && jar.parent.fileName.toString() == "app" && it.resolve("Start-ThystTV.cmd").isRegularFile() }
}.getOrNull()

/** Runs one of the package's own scripts without a window. It keeps running after the app has closed. */
internal fun runScript(folder: Path, script: String) {
    ProcessBuilder("cmd.exe", "/d", "/c", ".\\$script").directory(folder.toFile())
        .redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start()
}

internal data class AppRelease(val version: String, val notes: String, val page: String, val zip: String, val size: Long, val sha256: String?)

internal class UpdateProblem(message: String) : IOException(message)

internal class UpdateClient(
    private val latest: URI = System.getProperty("thysttv.updates")?.let(URI::create) ?: URI.create("https://api.github.com/repos/tzii/ThystTV-Desktop/releases/latest"),
    private val http: HttpClient = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).followRedirects(HttpClient.Redirect.NORMAL).build(),
) {
    /** Only files from the project's own releases are ever downloaded. */
    private val origin = if (latest.host == "api.github.com") "https://github.com/tzii/ThystTV-Desktop/releases/download/"
        else latest.resolve("/").toString()

    /** Null if nothing has been released yet. */
    suspend fun latest(): AppRelease? {
        val response = try {
            runInterruptible(Dispatchers.IO) {
                http.send(HttpRequest.newBuilder(latest).timeout(Duration.ofSeconds(20)).header("Accept", "application/vnd.github+json")
                    .header("User-Agent", "ThystTV-Desktop").build(), HttpResponse.BodyHandlers.ofInputStream())
                    .let { it.statusCode() to it.body().use { body -> body.readNBytes(MAX_JSON) } }
            }
        } catch (e: IOException) {
            throw UpdateProblem(tr("Couldn’t reach GitHub. Check your connection."))
        }
        return when (response.first) {
            200 -> parse(response.second.toString(Charsets.UTF_8)) ?: throw UpdateProblem(tr("GitHub sent an answer ThystTV can’t read."))
            404 -> null
            403, 429 -> throw UpdateProblem(tr("GitHub is answering too many requests. Try again later."))
            else -> throw UpdateProblem(tr("GitHub didn’t answer ({0}). Try again later.", response.first))
        }
    }

    fun parse(json: String): AppRelease? {
        val root = try { Json.parseToJsonElement(json) as? JsonObject } catch (_: IllegalArgumentException) { null } ?: return null
        fun JsonObject.text(key: String) = (get(key) as? JsonPrimitive)?.contentOrNull
        val version = root.text("tag_name")?.removePrefix("v") ?: return null
        val asset = (root["assets"] as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }.firstOrNull {
            val name = it.text("name").orEmpty()
            name.startsWith("ThystTV-Desktop-$version-Windows-x64") && name.endsWith(".zip")
        } ?: return null
        return AppRelease(version, root.text("body").orEmpty().replace("\r", "").take(6_000).trim(),
            page = root.text("html_url")?.takeIf { it.startsWith("https://github.com/tzii/ThystTV-Desktop/") } ?: RELEASES,
            zip = asset.text("browser_download_url")?.takeIf { it.startsWith(origin) } ?: return null,
            size = (asset["size"] as? JsonPrimitive)?.longOrNull?.takeIf { it in 1..MAX_ZIP } ?: return null,
            sha256 = asset.text("digest")?.removePrefix("sha256:")?.lowercase()?.takeIf { Regex("[0-9a-f]{64}").matches(it) })
    }

    /** Saves the release's ZIP and checks it against the checksum GitHub lists for it. */
    suspend fun download(release: AppRelease, target: Path, progress: (Float) -> Unit) {
        val expected = release.sha256 ?: throw UpdateProblem(tr("GitHub lists no checksum for this version. Download it from its page instead."))
        val digest = MessageDigest.getInstance("SHA-256")
        val size = try {
            runInterruptible(Dispatchers.IO) {
                val response = http.send(HttpRequest.newBuilder(URI.create(release.zip)).timeout(Duration.ofSeconds(30))
                    .header("User-Agent", "ThystTV-Desktop").build(), HttpResponse.BodyHandlers.ofInputStream())
                response.body().use { body ->
                    if (response.statusCode() != 200) throw UpdateProblem(tr("The download didn’t start ({0}). Try again later.", response.statusCode()))
                    val input = DigestInputStream(body, digest)
                    Files.newOutputStream(target).use { output ->
                        val buffer = ByteArray(1 shl 16)
                        var total = 0L
                        while (true) {
                            val read = input.read(buffer)
                            if (read < 0) break
                            total += read
                            if (total > release.size) break
                            output.write(buffer, 0, read)
                            progress(total.toFloat() / release.size)
                        }
                        total
                    }
                }
            }
        } catch (e: UpdateProblem) {
            throw e
        } catch (e: IOException) {
            throw UpdateProblem(tr("The download stopped. Check your connection and the free space, then try again."))
        }
        if (size != release.size || digest.digest().joinToString("") { "%02x".format(it) } != expected)
            throw UpdateProblem(tr("The downloaded file is damaged. Try again."))
    }

    private companion object {
        const val MAX_JSON = 2 shl 20
        const val MAX_ZIP = 800L shl 20
    }
}

private const val RELEASES = "https://github.com/tzii/ThystTV-Desktop/releases"

/**
 * Unpacks a new version next to the running one. The files in use can only be replaced once the app has closed, which
 * packaging/install-update.cmd does: it comes with the new version, and puts the old files back if something fails.
 */
internal class UpdateFolder(private val app: Path) {
    private val folder = app.resolve("update")
    private val fresh = folder.resolve("new")
    val zip: Path = folder.resolve("ThystTV.zip")

    /** Whether the last update didn't go through and the old version is still here. Says so once. */
    fun failed(): Boolean = said("failed")

    /** Whether installing was cut off, while ThystTV can still start. Says so once. */
    fun interrupted(): Boolean = said("installing")

    private fun said(name: String) = try { folder.resolve(name).deleteIfExists() } catch (_: IOException) { false }

    fun start() {
        clear()
        if (folder.resolve("old").exists() || fresh.exists()) throw UpdateProblem(tr("What the last update left behind is still in use. Restart your PC and try again."))
        try { Files.createDirectories(folder) } catch (_: IOException) {
            throw UpdateProblem(tr("ThystTV can’t write to its own folder. Download the new version from its page instead."))
        }
    }

    fun unpack() {
        try {
            var bytes = 0L
            ZipInputStream(Files.newInputStream(zip).buffered()).use { input ->
                while (true) {
                    val entry = input.nextEntry ?: break
                    val target = fresh.resolve(entry.name.substringAfter('/', "")).normalize()
                    if (!target.startsWith(fresh)) throw UpdateProblem(tr("The new version’s ZIP isn’t what ThystTV expects."))
                    if (entry.isDirectory) { Files.createDirectories(target); continue }
                    Files.createDirectories(target.parent)
                    Files.newOutputStream(target).use { output ->
                        val buffer = ByteArray(1 shl 16)
                        while (true) {
                            val read = input.read(buffer)
                            if (read < 0) break
                            bytes += read
                            if (bytes > MAX_UNPACKED) throw UpdateProblem(tr("The new version’s ZIP isn’t what ThystTV expects."))
                            output.write(buffer, 0, read)
                        }
                    }
                }
            }
            val parts = listOf("Start-ThystTV.cmd", "runtime/bin/javaw.exe", "app/$INSTALL")
            if (parts.any { !fresh.resolve(it).isRegularFile() }) throw UpdateProblem(tr("The new version’s ZIP isn’t what ThystTV expects."))
            // It runs from outside the folders it moves.
            Files.copy(fresh.resolve("app/$INSTALL"), folder.resolve(INSTALL), REPLACE_EXISTING)
            zip.deleteIfExists()
        } catch (e: UpdateProblem) {
            throw e
        } catch (_: IOException) {
            throw UpdateProblem(tr("The new version couldn’t be unpacked. Check the free space and try again."))
        } catch (_: IllegalArgumentException) {
            throw UpdateProblem(tr("The new version’s ZIP isn’t what ThystTV expects."))
        }
    }

    /** Waits for this app to close, replaces its files and starts the new version. */
    fun install() = runScript(folder, INSTALL)

    /** Removes what an earlier update left behind. */
    fun clear() {
        if (!folder.exists()) return
        runCatching {
            Files.walk(folder).use { files -> files.sorted(Comparator.reverseOrder()).forEach {
                // The startup archive of the old version is read-only, and Windows doesn't delete those.
                it.toFile().setWritable(true)
                it.deleteIfExists()
            } }
        }
    }

    private companion object {
        const val INSTALL = "install-update.cmd"
        const val MAX_UNPACKED = 2L shl 30
    }
}

internal sealed interface UpdateState {
    data object Idle : UpdateState
    data object Checking : UpdateState
    /** Nothing newer; [published] is false while the project has no release at all. */
    data class Current(val published: Boolean) : UpdateState
    data class Available(val release: AppRelease) : UpdateState
    data class Downloading(val release: AppRelease, val done: Float) : UpdateState
    data class Ready(val release: AppRelease) : UpdateState
    data class Failed(val message: String, val page: String? = null) : UpdateState
}

internal class AppUpdates(
    private val scope: CoroutineScope,
    private val client: UpdateClient = UpdateClient(),
    private val folder: UpdateFolder? = portableFolder()?.let(::UpdateFolder),
    private val version: String = AppVersion.current,
    private val checked: Path = LocalData.path("update-check-v1.txt"),
) {
    var state by mutableStateOf<UpdateState>(UpdateState.Idle); private set
    var showing by mutableStateOf(false)
    private var work: Job? = null

    /** Whether the app can replace itself. From source it only links to the new version. */
    val canInstall: Boolean get() = folder != null

    fun check() {
        showing = true
        if (state is UpdateState.Downloading || state is UpdateState.Ready || state == UpdateState.Checking) return
        state = UpdateState.Checking
        work = scope.launch { state = look() ?: UpdateState.Current(false) }
    }

    /** At most once a week, and only speaks up when there is something new. */
    suspend fun checkWeekly(now: Long = System.currentTimeMillis()) {
        val last = LocalData.read(checked, 32)?.toString(Charsets.UTF_8)?.trim()?.toLongOrNull() ?: 0
        if (now - last in 0 until WEEK || state != UpdateState.Idle) return
        val found = look()
        if (found is UpdateState.Available && state == UpdateState.Idle) { state = found; showing = true }
        if (found !is UpdateState.Failed) LocalData.write(checked, now.toString().toByteArray())
    }

    /** Says if the last update didn't go through, and later removes what it left behind. */
    suspend fun afterStart(settleMillis: Long = 60_000) {
        val folder = folder ?: return
        if (runInterruptible(Dispatchers.IO) { folder.failed() }) {
            state = UpdateState.Failed(tr("The update couldn’t be installed, because some of ThystTV’s files were still in use. Version {0} is unchanged.", version))
            showing = true
        } else if (runInterruptible(Dispatchers.IO) { folder.interrupted() }) {
            state = UpdateState.Failed(tr("The last update was cut off before it was finished. Check for updates to install it again."))
            showing = true
            return // Nothing is removed yet, in case something is missing.
        }
        // The old version stays on disk until the new one has proven that it runs.
        delay(settleMillis)
        if (state !is UpdateState.Downloading && state !is UpdateState.Ready) runInterruptible(Dispatchers.IO) { folder.clear() }
    }

    fun download(release: AppRelease) {
        val folder = folder ?: return
        state = UpdateState.Downloading(release, 0f)
        work = scope.launch {
            state = try {
                runInterruptible(Dispatchers.IO) { folder.start() }
                client.download(release, folder.zip) { state = UpdateState.Downloading(release, it) }
                runInterruptible(Dispatchers.IO) { folder.unpack() }
                UpdateState.Ready(release)
            } catch (e: CancellationException) {
                throw e
            } catch (e: UpdateProblem) {
                UpdateState.Failed(e.message.orEmpty(), release.page)
            }
        }
    }

    fun dismiss() {
        showing = false
        if (state !is UpdateState.Downloading && state !is UpdateState.Ready) { work?.cancel(); state = UpdateState.Idle }
    }

    fun install() { folder?.install() }

    private suspend fun look(): UpdateState? = try {
        val release = client.latest()
        when {
            release == null -> UpdateState.Current(published = false)
            AppVersion.newer(release.version, version) -> UpdateState.Available(release)
            else -> UpdateState.Current(published = true)
        }
    } catch (e: UpdateProblem) {
        UpdateState.Failed(e.message.orEmpty(), RELEASES)
    }

    private companion object { const val WEEK = 7L * 24 * 60 * 60 * 1000 }
}

@Composable
internal fun UpdateDialog(updates: AppUpdates, recording: Boolean, onRestart: () -> Unit) {
    val state = updates.state
    fun open(page: String) { runCatching { java.awt.Desktop.getDesktop().browse(URI(page)) } }
    AlertDialog(
        onDismissRequest = updates::dismiss,
        title = {
            Text(when (state) {
                is UpdateState.Available -> tr("ThystTV {0} is available", state.release.version)
                is UpdateState.Downloading -> tr("Downloading ThystTV {0}", state.release.version)
                is UpdateState.Ready -> tr("ThystTV {0} is ready", state.release.version)
                is UpdateState.Failed -> tr("Update")
                is UpdateState.Current -> tr("You’re up to date")
                else -> tr("Looking for updates…")
            })
        },
        text = {
            Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                when (state) {
                    is UpdateState.Available -> {
                        Text(tr("You have {0}. The download is {1}.", AppVersion.current, sizeText(state.release.size)), color = LocalLook.current.quiet, fontSize = 13.sp)
                        if (state.release.notes.isNotEmpty()) ReleaseNotes(state.release.notes, Modifier.heightIn(max = 300.dp).verticalScroll(rememberScrollState()))
                    }
                    is UpdateState.Downloading -> {
                        LinearProgressIndicator({ state.done }, Modifier.fillMaxWidth())
                        Text(if (state.done < 1f) tr("You can keep watching.") else tr("Unpacking…"), color = LocalLook.current.quiet, fontSize = 13.sp)
                    }
                    is UpdateState.Ready -> Text(if (recording) tr("Finish your recording first, then restart ThystTV from Settings.") else tr("ThystTV closes, replaces its files and starts again. Your data stays."))
                    is UpdateState.Failed -> Text(state.message)
                    is UpdateState.Current -> Text(if (state.published) tr("ThystTV {0} is the newest version.", AppVersion.current) else tr("Nothing newer than {0} has been published.", AppVersion.current))
                    else -> LinearProgressIndicator(Modifier.fillMaxWidth())
                }
            }
        },
        confirmButton = {
            when (state) {
                is UpdateState.Available -> if (updates.canInstall && state.release.sha256 != null) Button({ updates.download(state.release) }) { Text(tr("Download")) }
                    else Button({ open(state.release.page) }) { Text(tr("Open its page ↗")) }
                is UpdateState.Ready -> Button(onRestart, enabled = !recording) { Text(tr("Restart now")) }
                is UpdateState.Failed -> state.page?.let { TextButton({ open(it) }) { Text(tr("Open its page ↗")) } }
                else -> Unit
            }
        },
        dismissButton = {
            TextButton(updates::dismiss) { Text(when (state) {
                is UpdateState.Available, is UpdateState.Ready -> tr("Later")
                is UpdateState.Downloading -> tr("Hide")
                UpdateState.Checking -> tr("Cancel")
                else -> tr("Close")
            }) }
        },
    )
}

@Composable
internal fun UpdateSection(updates: AppUpdates) {
    val ready = updates.state is UpdateState.Ready
    SettingLine()
    SettingRow(tr("ThystTV Desktop {0}", AppVersion.current)) {
        TButton(when (updates.state) {
            is UpdateState.Downloading -> tr("Downloading the new version…")
            is UpdateState.Ready -> tr("Restart to update")
            else -> tr("Check for updates")
        }, if (ready) ButtonVariant.Primary else ButtonVariant.Secondary, compact = true) { updates.check() }
    }
}
