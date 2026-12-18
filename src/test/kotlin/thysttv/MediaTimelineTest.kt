package thysttv

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import kotlin.test.*

class MediaTimelineTest {
    private fun box(type: String, vararg content: ByteArray): ByteArray {
        val size = 8 + content.sumOf { it.size }
        return ByteBuffer.allocate(size).putInt(size).put(type.toByteArray()).apply { content.forEach { put(it) } }.array()
    }
    private fun ints(vararg values: Int) = ByteBuffer.allocate(values.size * 4).apply { values.forEach { putInt(it) } }.array()
    private fun track(id: Int, scale: Int) = box("trak", box("tkhd", ints(0, 0, 0, id, 0)), box("mdia", box("mdhd", ints(0, 0, 0, scale, 0)), box("hdlr", ints(0))))
    private val init = box("ftyp", ints(0)) + box("moov", box("mvhd", ints(0)), track(1, 48_000), track(2, 1_000_000))

    private fun traf(id: Int, time: Long, long: Boolean = false, offset: Int = 100) = box("traf", box("tfhd", ints(0x020000, id)),
        box("tfdt", if (long) ints(1 shl 24, (time shr 32).toInt(), time.toInt()) else ints(0, time.toInt())), box("trun", ints(1, 1, offset, 500)))
    private fun part(seconds: Double, long: Boolean = false) = box("emsg", ints(7)) +
        box("moof", box("mfhd", ints(0, 1)), traf(1, (seconds * 48_000).toLong()), traf(2, (seconds * 1_000_000).toLong(), long)) + box("mdat", "media".toByteArray())

    /** Finds every box of a type, wherever it is nested, as its content. */
    private fun ByteArray.all(type: String): List<ByteBuffer> {
        val found = ArrayList<ByteBuffer>()
        fun walk(from: Int, to: Int) {
            var at = from
            while (at < to) {
                val size = ByteBuffer.wrap(this).getInt(at)
                assertTrue(size >= 8 && at + size <= to, "Every size still fits")
                val name = String(this, at + 4, 4)
                if (name == type) found += ByteBuffer.wrap(this, at + 8, size - 8).slice()
                if (name == "moof" || name == "traf") walk(at + 8, at + size)
                at += size
            }
        }
        walk(0, size)
        return found
    }
    private fun ByteArray.seconds() = all("tfdt").zip(listOf(48_000.0, 1_000_000.0)) { time, scale ->
        (if (time.get(0).toInt() == 1) time.getLong(4) else time.getInt(4).toLong() and 0xFFFFFFFFL) / scale
    }

    @Test fun mp4PartsStartAtZeroAndCloseGaps() {
        val timeline = MediaTimeline(init)
        assertEquals(listOf(0.0, 0.0), timeline.align(part(362.0), 0, 10_000).seconds())
        // A small difference between parts is normal and must not be "corrected".
        assertEquals(listOf(10.125, 10.125), timeline.align(part(372.125), 10_000, 10_000).seconds())
        // An ad of a minute was skipped, then the broadcaster reconnected and the clock started over.
        assertEquals(listOf(20.125, 20.125), timeline.align(part(442.0), 20_000, 10_000).seconds())
        assertEquals(listOf(30.125, 30.125), timeline.align(part(5.0), 30_000, 10_000).seconds())
        // Continuing in a new run needs only the two saved numbers.
        assertEquals(listOf(40.125, 40.125), MediaTimeline(init, timeline.shift, timeline.next).align(part(15.0), 40_000, 10_000).seconds())
    }

    @Test fun mp4TimesGrowBeyond32BitsWithoutBreakingTheBoxes() {
        // 5,000 s is more than 32 bits of microseconds. The clock started over, so this part uses the short field.
        val moved = MediaTimeline(init).align(part(1.0), 5_000_000, 10_000)
        assertEquals(listOf(5_000.0, 5_000.0), moved.seconds())
        assertEquals(listOf(104, 104), moved.all("trun").map { it.getInt(8) }, "Samples moved by the four added bytes")
        assertEquals(part(1.0).size + 4, moved.size)
        assertContentEquals("media".toByteArray(), moved.copyOfRange(moved.size - 5, moved.size))
        assertEquals(listOf(5.0, 5.0), MediaTimeline(init).align(part(9_000.0, long = true), 5_000, 10_000).seconds())
    }

    private fun stamp(prefix: Int, value: Long) = byteArrayOf((prefix shl 4 or ((value shr 29).toInt() and 14) or 1).toByte(), (value shr 22).toByte(),
        ((value shr 14).toInt() and 254 or 1).toByte(), (value shr 7).toByte(), ((value shl 1).toInt() and 254 or 1).toByte())
    private fun packet(pid: Int, stream: Int, pts: Long, dts: Long? = null, clock: Long? = null) = ByteBuffer.allocate(188).apply {
        put(0x47).put((0x40 or (pid shr 8)).toByte()).put(pid.toByte()).put((if (clock != null) 0x30 else 0x10).toByte())
        clock?.let { put(7).put(0x10).putInt((it shr 1).toInt()).put(((it and 1).toInt() shl 7 or 0x7E).toByte()).put(5) }
        put(0).put(0).put(1).put(stream.toByte()).putShort(0).put(0x80.toByte()).put((if (dts != null) 0xC0 else 0x80).toByte()).put(if (dts != null) 10 else 5)
        if (dts != null) put(stamp(3, pts)).put(stamp(1, dts)) else put(stamp(2, pts))
        while (hasRemaining()) put(0x55)
    }.array()
    private fun time(data: ByteArray, at: Int) = (0..4).map { data[at + it].toLong() and 255 }.let { (it[0] shr 1 and 7 shl 30) or (it[1] shl 22) or (it[2] shr 1 shl 15) or (it[3] shl 7) or (it[4] shr 1) }
    private fun tsPart(start: Long) = ByteArrayOutputStream().apply {
        write(packet(257, 0xE0, start + 6_000, start, clock = start - 9_000)); write(packet(256, 0xC0, start + 900)); write(packet(258, 0xBD, start - 50_000))
    }.toByteArray()

    @Test fun tsTimesAndClockMoveTogether() {
        val timeline = MediaTimeline(null)
        for ((index, source) in listOf(8_000_000_000L, 8_000_180_000L, 8_000_900_000L, 90_001L).withIndex()) {
            val before = tsPart(source)
            val moved = timeline.align(before.copyOf(), index * 2_000L, 2_000)
            // Two seconds of room for the clock, then one part after the other.
            val start = 180_000L + index * 180_000L
            fun near(expected: Long, actual: Long) = assertTrue(actual in expected - 2..expected + 2, "$index: $actual for $expected")
            near(start + 6_000, time(moved, 12 + 9))
            near(start, time(moved, 12 + 14))
            near(start + 900, time(moved, 188 + 4 + 9))
            near(start - 50_000, time(moved, 376 + 4 + 9))
            near(start - 9_000, (ByteBuffer.wrap(moved).getInt(6).toLong() and 0xFFFFFFFFL shl 1) or (moved[10].toLong() shr 7 and 1))
            assertEquals(0x7E, moved[10].toInt() and 0x7F, "The bits next to the clock stay")
            assertEquals(3, moved[12 + 9].toInt() shr 4, "The marker before a time stays")
            assertEquals(0x55, moved[187].toInt())
        }
    }

    @Test fun unreadableDataIsKept() {
        val noise = ByteArray(400) { (it * 31).toByte() }
        assertContentEquals(noise, MediaTimeline(null).align(noise.copyOf(), 0, 1_000))
        assertContentEquals(noise, MediaTimeline(init).align(noise.copyOf(), 0, 1_000))
        assertContentEquals(part(3.0), MediaTimeline(noise).align(part(3.0), 0, 1_000))
        assertContentEquals(ByteArray(0), MediaTimeline(init).align(ByteArray(0), 0, 1_000))
    }
}
