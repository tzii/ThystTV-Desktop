package thysttv

import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.io.path.exists
import kotlin.io.path.getLastModifiedTime
import kotlin.io.path.setLastModifiedTime

/**
 * Java starts the app about twice as fast from an archive of its classes. The archive only fits the files on this PC,
 * so the bundled Java makes it here: once per version, in the background. Start-ThystTV.cmd uses it from then on.
 */
internal class StartupArchive(
    private val runtime: Path,
    private val classPath: String,
    private val run: (List<String>) -> Boolean = ::quietly,
) {
    private val classes = runtime.resolve("startup.lst")
    private val archive = runtime.resolve("startup.jsa")

    /** Returns whether an archive was made. Without the portable package there is no class list, and nothing to do. */
    fun make(): Boolean {
        if (!classes.exists()) return false
        val version = classes.getLastModifiedTime()
        if (archive.exists() && archive.getLastModifiedTime() == version) return false
        val unfinished = runtime.resolve("startup.tmp")
        try {
            // Windows refuses while another ThystTV window is writing it.
            delete(unfinished)
            val made = run(listOf(runtime.resolve("bin/javaw.exe").toString(), "-Xshare:dump", "-XX:SharedClassListFile=$classes",
                "-XX:SharedArchiveFile=$unfinished", "-cp", classPath, "thysttv.MainKt"))
            if (!made) delete(unfinished) else {
                unfinished.toFile().setWritable(true)
                unfinished.setLastModifiedTime(version)
                delete(archive)
                Files.move(unfinished, archive)
            }
            return made
        } catch (_: java.io.IOException) {
            // A folder that can't be written to only keeps the slower start.
            return false
        }
    }

    /** Java makes its archives read-only, and Windows doesn't delete those. */
    private fun delete(file: Path) {
        file.toFile().setWritable(true)
        Files.deleteIfExists(file)
    }

    companion object {
        /** Wait until the app has settled, so this doesn't slow down the first stream. */
        fun later(seconds: Long = 30) = Thread {
            Thread.sleep(seconds * 1_000)
            StartupArchive(Path.of(System.getProperty("java.home")), System.getProperty("java.class.path")).make()
        }.apply { isDaemon = true; name = "startup-archive"; start() }

        private fun quietly(command: List<String>): Boolean {
            val process = ProcessBuilder(command).redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start()
            if (process.waitFor(5, TimeUnit.MINUTES)) return process.exitValue() == 0
            process.destroyForcibly().waitFor()
            return false
        }
    }
}
