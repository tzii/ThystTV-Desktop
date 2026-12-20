package thysttv

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.io.path.createDirectories
import kotlin.io.path.createParentDirectories
import kotlin.io.path.deleteIfExists
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.io.path.writeBytes
import kotlin.io.path.writeText
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class UpdatesTest {
    private val app = Files.createTempDirectory("thysttv app & more")
    private var status = 200
    private var answer = ""
    private var zip = ByteArray(0)
    private val server = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0).apply {
        createContext("/latest") { it.sendResponseHeaders(status, 0); it.responseBody.use { out -> out.write(answer.toByteArray()) } }
        createContext("/files/") { it.sendResponseHeaders(200, 0); it.responseBody.use { out -> out.write(zip) } }
        start()
    }
    private val base = "http://127.0.0.1:${server.address.port}"
    private val client = UpdateClient(URI.create("$base/latest"))

    @AfterTest fun stop() = server.stop(0)

    private fun package_(version: String, vararg without: String) = java.io.ByteArrayOutputStream().also { bytes ->
        ZipOutputStream(bytes).use { out ->
            val files = mapOf("runtime/bin/javaw.exe" to "java $version", "app/app.jar" to "jar $version", "player-host/host.exe" to "host $version", "player/mpv.dll" to "player $version",
                "README.md" to "readme $version", "Start-ThystTV.cmd" to "@echo started $version> started.txt\r\n",
                "app/install-update.cmd" to Path.of("packaging/install-update.cmd").readText())
            for ((name, text) in files) if (name !in without) {
                out.putNextEntry(ZipEntry("ThystTV Desktop/$name"))
                out.write(text.toByteArray())
            }
        }
    }.toByteArray()

    private fun release(version: String, digest: String? = sha(zip), size: Int = zip.size, url: String = "$base/files/a.zip") = """
        {"tag_name":"v$version","body":"New things","html_url":"https://github.com/tzii/ThystTV-Desktop/releases/tag/v$version","assets":[
        {"name":"SHA256SUMS.txt","size":3,"browser_download_url":"$base/files/b"},
        {"name":"ThystTV-Desktop-$version-Windows-x64-preview.zip","size":$size,"browser_download_url":"$url"${digest?.let { ",\"digest\":\"sha256:$it\"" } ?: ""}}]}"""

    private fun sha(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private fun installed(version: String) {
        for (name in listOf("runtime/bin/javaw.exe", "app/app.jar", "player-host/host.exe", "player/mpv.dll", "README.md"))
            app.resolve(name).createParentDirectories().writeText("old $version")
        app.resolve("Start-ThystTV.cmd").writeText("@echo started $version> started.txt\r\n")
        app.resolve("my notes.txt").writeText("mine")
    }

    private fun prepare(version: String, vararg without: String): UpdateFolder = UpdateFolder(app).also { folder ->
        folder.start()
        folder.zip.writeBytes(package_(version, *without))
        folder.unpack()
    }

    /** The script can still be ending when the app has started. The app waits a minute for that. */
    private fun clear(folder: UpdateFolder) {
        val until = System.nanoTime() + TimeUnit.SECONDS.toNanos(20)
        while (true) {
            folder.clear()
            if (!app.resolve("update").exists()) return
            check(System.nanoTime() < until) { "Not removed" }
            Thread.sleep(50)
        }
    }

    private fun waitForStart(): String {
        val started = app.resolve("started.txt")
        val until = System.nanoTime() + TimeUnit.SECONDS.toNanos(20)
        while (!started.exists() || started.readText().isBlank()) {
            check(System.nanoTime() < until) { "Not started again" }
            Thread.sleep(50)
        }
        return started.readText().trim()
    }

    @Test fun comparesVersionsByTheirNumbers() {
        assertTrue(Regex("\\d+\\.\\d+\\.\\d+").matches(AppVersion.current), AppVersion.current)
        assertTrue(AppVersion.newer("0.10.0", "0.9.9"))
        assertTrue(AppVersion.newer("v1.0", "0.9.9"))
        assertFalse(AppVersion.newer("0.5.0", "0.5.0"))
        assertFalse(AppVersion.newer("0.5", "0.5.0"))
        assertFalse(AppVersion.newer("latest", "0.5.0"))
    }

    @Test fun readsTheNewestRelease() = runBlocking<Unit> {
        zip = package_("0.6.0")
        answer = release("0.6.0")
        val found = client.latest()!!
        assertEquals("0.6.0" to "New things", found.version to found.notes)
        assertEquals(sha(zip), found.sha256)
        status = 404
        assertNull(client.latest(), "No release yet, or a private project")
        status = 500
        assertFailsWith<UpdateProblem> { client.latest() }
        status = 200
        answer = release("0.6.0", url = "https://example.com/files/a.zip")
        assertFailsWith<UpdateProblem>("Only the project’s own files") { client.latest() }
    }

    @Test fun downloadsOnlyWhatMatchesTheChecksum() = runBlocking<Unit> {
        zip = package_("0.6.0")
        val target = app.resolve("a.zip")
        val good = client.parse(release("0.6.0"))!!
        var done = 0f
        client.download(good, target) { done = it }
        assertEquals(1f, done)
        assertEquals(zip.size.toLong(), Files.size(target))
        for (bad in listOf(release("0.6.0", digest = sha(byteArrayOf(1))), release("0.6.0", size = zip.size - 1), release("0.6.0", size = zip.size + 1), release("0.6.0", digest = null)))
            assertFailsWith<UpdateProblem> { client.download(client.parse(bad)!!, target) {} }
    }

    @Test fun refusesAZipThatIsNotThystTv() {
        assertFailsWith<UpdateProblem> { prepare("0.6.0", "runtime/bin/javaw.exe") }
        val evil = java.io.ByteArrayOutputStream().also { ZipOutputStream(it).use { out -> out.putNextEntry(ZipEntry("ThystTV Desktop/../../../evil.txt")); out.write(1) } }.toByteArray()
        val folder = UpdateFolder(app).apply { start(); zip.writeBytes(evil) }
        assertFailsWith<UpdateProblem> { folder.unpack() }
        assertFalse(app.resolveSibling("evil.txt").exists())
        clear(folder)
    }

    @Test fun replacesTheFilesOnceTheAppHasClosed() {
        if (!System.getProperty("os.name").startsWith("Windows")) return
        installed("0.5.0")
        app.resolve("player").toFile().deleteRecursively() // The first versions had none.
        val folder = prepare("0.6.0")
        // Windows keeps a folder in place while one of its files is in use, as Java's are until the app has closed.
        val inUse = java.io.RandomAccessFile(app.resolve("runtime/bin/javaw.exe").toFile(), "r")
        folder.install()
        Thread.sleep(700)
        assertEquals("old 0.5.0", app.resolve("runtime/bin/javaw.exe").readText())
        inUse.close()
        assertEquals("started 0.6.0", waitForStart())
        assertEquals(listOf("java 0.6.0", "jar 0.6.0", "host 0.6.0", "player 0.6.0", "readme 0.6.0", "mine"),
            listOf("runtime/bin/javaw.exe", "app/app.jar", "player-host/host.exe", "player/mpv.dll", "README.md", "my notes.txt").map { app.resolve(it).readText() })
        assertFalse(folder.failed())
        app.resolve("update/old/runtime/bin/javaw.exe").toFile().setReadOnly()
        clear(folder)
    }

    @Test fun putsTheOldVersionBackWhenSomethingIsMissing() {
        if (!System.getProperty("os.name").startsWith("Windows")) return
        installed("0.5.0")
        val folder = prepare("0.6.0")
        Files.delete(app.resolve("update/new/runtime/bin/javaw.exe"))
        folder.install()
        assertEquals("started 0.5.0", waitForStart())
        assertEquals(listOf("old 0.5.0", "old 0.5.0", "old 0.5.0", "old 0.5.0", "old 0.5.0"),
            listOf("runtime/bin/javaw.exe", "app/app.jar", "player-host/host.exe", "player/mpv.dll", "README.md").map { app.resolve(it).readText() })
        assertTrue(folder.failed())
        assertFalse(folder.failed(), "Says so once")
    }

    @Test fun finishesAnUpdateThatWasCutOff() {
        if (!System.getProperty("os.name").startsWith("Windows")) return
        // As left behind after the first and after the second folder had been moved, and with only one new one in place.
        // The first versions had no "player", so a new one in its place is not an old one to put away.
        for ((saved, placed, hadPlayer) in listOf(Triple(1, 0, true), Triple(2, 0, true), Triple(4, 1, true), Triple(4, 3, true), Triple(4, 1, false), Triple(4, 2, false), Triple(4, 3, false))) {
            installed("0.5.0")
            if (!hadPlayer) app.resolve("player").toFile().deleteRecursively()
            Files.copy(Path.of("packaging/Start-ThystTV.cmd"), app.resolve("Start-ThystTV.cmd"), java.nio.file.StandardCopyOption.REPLACE_EXISTING)
            app.resolve("started.txt").deleteIfExists()
            val folder = prepare("0.6.0")
            val parts = listOf("runtime", "player", "player-host", "app")
            app.resolve("update/old").createDirectories()
            for (part in parts.take(saved)) if (app.resolve(part).exists()) Files.move(app.resolve(part), app.resolve("update/old/$part"))
            for (part in parts.take(placed)) Files.move(app.resolve("update/new/$part"), app.resolve(part))
            app.resolve("update/installing").writeText("installing")
            runScript(app, "Start-ThystTV.cmd")
            assertEquals("started 0.6.0", waitForStart())
            assertEquals(listOf("java 0.6.0", "jar 0.6.0", "host 0.6.0", "player 0.6.0", "old 0.5.0", "old 0.5.0"),
                listOf("runtime/bin/javaw.exe", "app/app.jar", "player-host/host.exe", "player/mpv.dll", "update/old/runtime/bin/javaw.exe", "update/old/app/app.jar").map { app.resolve(it).readText() })
            assertFalse(folder.interrupted() || folder.failed())
            clear(folder)
        }
    }

    @Test fun finishesPuttingTheOldVersionBack() {
        if (!System.getProperty("os.name").startsWith("Windows")) return
        installed("0.5.0")
        val folder = prepare("0.6.0")
        // The old version was being put back: part of the new one is already deleted, and nothing has been moved yet.
        app.resolve("update/old").createDirectories()
        for (part in listOf("runtime", "player", "player-host", "app")) {
            Files.move(app.resolve(part), app.resolve("update/old/$part"))
            Files.move(app.resolve("update/new/$part"), app.resolve(part))
        }
        Files.delete(app.resolve("app/app.jar"))
        Files.copy(app.resolve("Start-ThystTV.cmd"), app.resolve("update/old/Start-ThystTV.cmd"))
        Files.copy(Path.of("packaging/Start-ThystTV.cmd"), app.resolve("Start-ThystTV.cmd"), java.nio.file.StandardCopyOption.REPLACE_EXISTING)
        app.resolve("update/installing").writeText("installing")
        app.resolve("update/failed").writeText("failed")
        runScript(app, "Start-ThystTV.cmd")
        assertEquals("started 0.5.0", waitForStart())
        assertEquals(listOf("old 0.5.0", "old 0.5.0", "old 0.5.0", "old 0.5.0"), listOf("runtime/bin/javaw.exe", "app/app.jar", "player-host/host.exe", "player/mpv.dll").map { app.resolve(it).readText() })
        assertTrue(folder.failed())
        assertFalse(folder.interrupted())
    }

    @Test fun saysThatAnUpdateWasCutOffAndRemovesNothingYet() = runBlocking {
        installed("0.5.0")
        prepare("0.6.0")
        app.resolve("update/installing").writeText("installing")
        val updates = AppUpdates(this, client, UpdateFolder(app), "0.5.0", app.resolve("checked.txt"))
        updates.afterStart(settleMillis = 0)
        assertTrue("cut off" in assertIs<UpdateState.Failed>(updates.state).message && updates.showing)
        assertTrue(app.resolve("update/new/app/app.jar").exists())
        AppUpdates(this, client, UpdateFolder(app), "0.5.0", app.resolve("checked.txt")).run { afterStart(settleMillis = 0); assertFalse(showing) }
        assertFalse(app.resolve("update").exists())
    }

    @Test fun offersDownloadsAndKeepsTheNewVersionReady() = runBlocking {
        zip = package_("0.6.0")
        answer = release("0.6.0")
        val checked = app.resolve("checked.txt")
        val updates = AppUpdates(this, client, UpdateFolder(app), "0.5.0", checked)
        updates.checkWeekly(now = 10_000_000_000)
        val found = assertIs<UpdateState.Available>(updates.state)
        assertTrue(updates.showing)
        updates.dismiss()
        updates.checkWeekly(now = 10_000_000_000 + 1)
        assertFalse(updates.showing, "Not again within a week")
        updates.download(found.release)
        kotlinx.coroutines.withTimeout(10_000) { while (updates.state !is UpdateState.Ready) kotlinx.coroutines.delay(20) }
        assertTrue(app.resolve("update/install-update.cmd").exists())
        updates.check()
        assertIs<UpdateState.Ready>(updates.state)
        answer = release("0.5.0")
        val current = AppUpdates(this, client, null, "0.5.0", checked)
        current.checkWeekly(now = 20_000_000_000)
        assertFalse(current.showing, "Nothing to say when there is nothing new")
    }
}
