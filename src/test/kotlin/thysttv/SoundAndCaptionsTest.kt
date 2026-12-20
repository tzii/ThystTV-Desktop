package thysttv

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assume.assumeTrue
import org.openani.mediamp.mpv.MPVHandle
import org.openani.mediamp.mpv.MpvMediampPlayer
import org.openani.mediamp.playUri
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.Path
import kotlin.math.PI
import kotlin.math.log10
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.test.*

/** What the player only does with the project's own FFmpeg files, see player-libs/build.sh. */
class SoundAndCaptionsTest {
    private inline fun withTemporaryDirectory(run: (Path) -> Unit) {
        val root = Files.createTempDirectory("thyst-sound-test")
        try { run(root) } finally { root.toFile().deleteRecursively() }
    }

    private fun playing(file: Path, options: Map<String, String>, run: suspend (MpvMediampPlayer, MPVHandle) -> Unit) = runBlocking {
        withContext(Dispatchers.Main) {
            preparePlayer()
            val player = MpvMediampPlayer(Any(), coroutineContext) { handle -> options.forEach { (name, value) -> handle.option(name, value) } }
            try {
                withTimeout(15_000) {
                    player.playUri(file.toUri().toString())
                    run(player, player.impl as MPVHandle)
                }
            } finally {
                player.close()
            }
        }
    }

    private val loudSamples = 2 * RATE

    /** An AVI file with two seconds of a quiet tone (-40 dB) and two seconds of a loud one (-6 dB). */
    private fun tones(): ByteArray {
        fun chunk(name: String, vararg parts: ByteArray) = ByteArrayOutputStream().apply {
            write(name.toByteArray()); write(little(parts.sumOf { it.size })); parts.forEach(::write)
        }.toByteArray()
        val sound = ByteBuffer.allocate(4 * RATE * 2).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until 4 * RATE) {
            val peak = if (i < loudSamples) 0.01 else 0.5
            sound.putShort((sin(2 * PI * 440 * i / RATE) * peak * 32767).toInt().toShort())
        }
        val pieces = sound.array().toList().chunked(RATE * 2 / 10).map { chunk("00wb", it.toByteArray()) }
        val head = chunk("avih", little(100_000, RATE * 2, 0, 0x100, pieces.size, 0, 1, RATE * 2 / 10, 0, 0, 0, 0, 0, 0))
        val stream = chunk("strh", "auds".toByteArray(), little(0, 0, 0, 0, 1, RATE, 0, 4 * RATE, RATE * 2 / 10, -1, 2, 0, 0))
        val format = chunk("strf", short(1, 1), little(RATE, RATE * 2), short(2, 16))
        return chunk("RIFF", "AVI ".toByteArray(), chunk("LIST", "hdrl".toByteArray(), head, chunk("LIST", "strl".toByteArray(), stream, format)),
            chunk("LIST", "movi".toByteArray(), *pieces.toTypedArray()))
    }

    private fun little(vararg values: Int): ByteArray =
        ByteBuffer.allocate(values.size * 4).order(ByteOrder.LITTLE_ENDIAN).apply { values.forEach(::putInt) }.array()

    private fun short(vararg values: Int): ByteArray =
        ByteBuffer.allocate(values.size * 2).order(ByteOrder.LITTLE_ENDIAN).apply { values.forEach { putShort(it.toShort()) } }.array()

    /** How loud the middle second of both tones comes out, in dB. */
    private fun heard(folder: Path, evenly: Boolean): Pair<Double, Double> {
        val source = folder.resolve("tones.avi").also { Files.write(it, tones()) }
        val played = folder.resolve("played-$evenly.wav")
        val options = mapOf("ao" to "pcm", "ao-pcm-file" to played.toString(), "audio-format" to "s16", "audio-samplerate" to "$RATE", "audio-channels" to "mono", "keep-open" to "yes")
        playing(source, options + if (evenly) mapOf("af" to EVEN_SOUND) else emptyMap()) { _, handle ->
            while (handle.getPropertyBooleanOrNull("eof-reached") != true) delay(30)
            assertEquals(evenly, "acompressor" in handle.getPropertyString("af").orEmpty())
        }
        val wav = ByteBuffer.wrap(Files.readAllBytes(played)).order(ByteOrder.LITTLE_ENDIAN)
        val start = String(wav.array(), 0, 200, Charsets.ISO_8859_1).indexOf("data") + 8
        fun level(from: Int): Double = 10 * log10((from until from + RATE).sumOf { i -> (wav.getShort(start + i * 2) / 32768.0).let { it * it } } / RATE)
        return level(RATE / 2) to level(loudSamples + RATE / 2)
    }

    @Test fun evenSoundBringsQuietAndLoudCloser() = withTemporaryDirectory { folder ->
        assumeTrue("Set THYSTTV_NATIVE_SMOKE=1 to decode natively", System.getenv("THYSTTV_NATIVE_SMOKE") == "1")
        val (quiet, loud) = heard(folder, evenly = false)
        assertEquals(34.0, loud - quiet, 0.5)
        val (quieter, louder) = heard(folder, evenly = true)
        println("Quiet $quiet dB to $quieter dB, loud $loud dB to $louder dB")
        assertTrue(quieter > quiet + 4, "The quiet tone got louder")
        assertTrue(louder < loud - 4, "The loud tone got quieter")
        assertTrue(louder > quieter + 10, "Still a difference")
    }

    /** The same video with a line of captions in its picture data, sent like Twitch's: CEA-608, two characters a frame. */
    private fun captioned(video: ByteArray, text: String): ByteArray {
        val codes = listOf(0x1425, 0x1425, 0x142D, 0x142D, 0x1470, 0x1470) +
            text.padEnd((text.length + 1) / 2 * 2).chunked(2).map { (it[0].code shl 8) or it[1].code }
        fun parity(value: Int) = if (Integer.bitCount(value) % 2 == 0) value or 0x80 else value
        val packets = (video.indices step 188).map { video.copyOfRange(it, it + 188) }
        fun pid(packet: ByteArray) = (packet[1].toInt() and 31 shl 8) or (packet[2].toInt() and 255)
        fun starts(packet: ByteArray) = packet[1].toInt() and 0x40 != 0
        fun body(packet: ByteArray) = 4 + if (packet[3].toInt() and 0x20 != 0) 1 + (packet[4].toInt() and 255) else 0
        fun shownAt(packet: ByteArray): Long {
            val at = body(packet) + 9
            return (0..4).fold(0L) { time, i -> (time shl 8) or (packet[at + i].toLong() and 255) }.let { ((it shr 33 and 7) shl 30) or ((it shr 17 and 0x7FFF) shl 15) or (it shr 1 and 0x7FFF) }
        }
        val order = packets.filter { pid(it) == VIDEO && starts(it) }.map(::shownAt).sorted()
        val out = ByteArrayOutputStream()
        val frame = ByteArrayOutputStream()
        var first: ByteArray? = null
        var count = 0
        fun finish() {
            val head = first ?: return
            val code = codes.getOrElse(order.indexOf(shownAt(head)) - 60) { 0 }
            val data = frame.toByteArray()
            // After the frame's own start mark (an access unit delimiter of six bytes).
            val at = 9 + (data[8].toInt() and 255) + 6
            val message = byteArrayOf(0, 0, 0, 1, 6, 4, 14, 0xB5.toByte(), 0, 0x31) + "GA94".toByteArray() +
                byteArrayOf(3, 0x41, -1, 0xFC.toByte(), parity(code shr 8).toByte(), parity(code and 255).toByte(), -1, 0x80.toByte())
            val whole = data.copyOfRange(0, at) + message + data.copyOfRange(at, data.size)
            var sent = 0
            while (sent < whole.size) {
                val extra = if (sent == 0 && body(head) > 4) head.copyOfRange(5, 5 + minOf(7, body(head) - 5)) else ByteArray(0)
                val room = 184 - if (extra.isEmpty()) 0 else extra.size + 1
                val size = minOf(room, whole.size - sent)
                val stuffing = 184 - size
                out.write(0x47); out.write((if (sent == 0) 0x40 else 0) or (VIDEO shr 8)); out.write(VIDEO and 255)
                out.write((if (stuffing > 0) 0x30 else 0x10) or (count++ and 15))
                if (stuffing > 0) {
                    out.write(stuffing - 1)
                    val fields = if (extra.isEmpty() && stuffing > 1) byteArrayOf(0) else extra
                    out.write(fields.copyOf(minOf(fields.size, stuffing - 1)))
                    repeat(stuffing - 1 - fields.size) { out.write(255) }
                }
                out.write(whole, sent, size)
                sent += size
            }
        }
        for (packet in packets) {
            if (pid(packet) != VIDEO) { out.write(packet); continue }
            if (starts(packet)) { finish(); first = packet; frame.reset() }
            frame.write(packet, body(packet), 188 - body(packet))
        }
        finish()
        return out.toByteArray()
    }

    @Test fun captionsAreFoundAndReadFromThePicture() = withTemporaryDirectory { folder ->
        assumeTrue("Set THYSTTV_NATIVE_SMOKE=1 to decode natively", System.getenv("THYSTTV_NATIVE_SMOKE") == "1")
        val plain = javaClass.getResourceAsStream("/fixture/segment00.ts")!!.readBytes()
        val video = Files.write(folder.resolve("captions.ts"), captioned(plain, "HELLO FROM TWITCH"))
        playing(video, mapOf("ao" to "null", "vo" to "null", "hwdec" to "no", "keep-open" to "yes")) { _, handle ->
            // mpv shows captions in a local file by itself.
            while (!showCaptions(handle, wanted = false)) delay(30)
            assertEquals("no", handle.getPropertyString("sid"))
            assertTrue(showCaptions(handle, wanted = true))
            var shown = ""
            while (shown != "HELLO FROM TWITCH") {
                assertNotEquals(true, handle.getPropertyBooleanOrNull("eof-reached"), "Only shown: $shown")
                delay(30)
                shown = handle.getPropertyString("sub-text").orEmpty().trim()
            }
        }
    }

    @Test fun findsTheCaptionTrack() {
        assertEquals("1", captionTrack("""[{"id":1,"type":"video"},{"id":1,"type":"audio"},{"id":1,"type":"sub","codec":"eia_608"}]"""))
        for (none in listOf(null, "", "[]", "{}", "[1]", """[{"id":1,"type":"sub","codec":"ass"}]""", """[{"type":"sub","codec":"eia_608"}]""")) assertNull(captionTrack(none))
    }

    private companion object {
        const val RATE = 48_000
        const val VIDEO = 0x100
    }
}
