package thysttv

import java.nio.ByteBuffer
import kotlin.math.abs

/**
 * Gives saved parts one continuous timeline that starts at zero. Twitch's timestamps count from the start of the
 * broadcast and jump where an ad was skipped or the broadcaster reconnected. A player would otherwise show the wrong
 * length for an excerpt, and stand still for as long as a skipped ad ran.
 *
 * Times are in microseconds. [shift] and [next] continue an earlier file; [init] is the MP4 header, or null for TS.
 */
internal class MediaTimeline(init: ByteArray?, var shift: Long? = null, var next: Long? = null) {
    private val scales: Map<Int, Long>? = init?.let { runCatching { trackScales(ByteBuffer.wrap(it)) }.getOrDefault(emptyMap()) }

    /** Returns [data] moved to its place in the file. Data that can't be read is kept as it is. */
    fun align(data: ByteArray, startMillis: Long, lengthMillis: Long): ByteArray {
        val first = try { if (scales != null) firstMp4(data) else firstTs(data) } catch (_: RuntimeException) { null } ?: return data
        val known = shift
        val expected = next
        val move = when {
            known == null || expected == null -> startMillis * 1000 - first
            abs(first - expected) > JUMP -> expected + known - first
            else -> known
        }
        shift = move
        next = first + lengthMillis * 1000
        return if (scales != null) shiftMp4(data, move) else data.also { shiftTs(it, (move + TS_BASE) * 9 / 100) }
    }

    // MP4 fragments: every "moof" holds a "traf" per track, whose "tfdt" is its start in that track's own units.

    private class Box(val type: Int, val start: Int, val body: Int, val end: Int)

    private fun boxes(data: ByteBuffer, from: Int, to: Int): List<Box> {
        val found = ArrayList<Box>()
        var at = from
        while (at + 8 <= to) {
            val small = data.getInt(at).toLong() and 0xFFFFFFFFL
            val size = if (small == 1L) data.getLong(at + 8) else if (small == 0L) (to - at).toLong() else small
            val body = at + if (small == 1L) 16 else 8
            require(size >= body - at && size <= to - at)
            found += Box(data.getInt(at + 4), at, body, at + size.toInt())
            at += size.toInt()
        }
        return found
    }

    private fun ByteBuffer.inside(box: Box, type: Int) = boxes(this, box.body, box.end).filter { it.type == type }

    private fun trackScales(data: ByteBuffer): Map<Int, Long> {
        val movie = boxes(data, 0, data.limit()).first { it.type == MOOV }
        return data.inside(movie, TRAK).associate { track ->
            val header = data.inside(track, TKHD).first().body
            val media = data.inside(data.inside(track, MDIA).first(), MDHD).first().body
            data.getInt(header + if (data.get(header).toInt() == 1) 20 else 12) to
                (data.getInt(media + if (data.get(media).toInt() == 1) 20 else 12).toLong() and 0xFFFFFFFFL)
        }.filterValues { it > 0 }
    }

    private class Fragment(val track: Int, val box: Box, val tfdt: Box, val time: Long)

    private fun fragments(data: ByteBuffer, moof: Box): List<Fragment> = data.inside(moof, TRAF).mapNotNull { traf ->
        val tfhd = data.inside(traf, TFHD).firstOrNull() ?: return@mapNotNull null
        val tfdt = data.inside(traf, TFDT).firstOrNull() ?: return@mapNotNull null
        val time = if (data.get(tfdt.body).toInt() == 1) data.getLong(tfdt.body + 4) else data.getInt(tfdt.body + 4).toLong() and 0xFFFFFFFFL
        Fragment(data.getInt(tfhd.body + 4), traf, tfdt, time)
    }

    private fun firstMp4(data: ByteArray): Long? {
        val buffer = ByteBuffer.wrap(data)
        val moof = boxes(buffer, 0, data.size).firstOrNull { it.type == MOOF } ?: return null
        return fragments(buffer, moof).mapNotNull { part -> scales!![part.track]?.let { scaled(part.time, 1_000_000, it) } }.minOrNull()
    }

    private fun scaled(value: Long, by: Long, over: Long) = value / over * by + value % over * by / over

    private fun shiftMp4(data: ByteArray, move: Long): ByteArray {
        val source = ByteBuffer.wrap(data)
        val out = java.io.ByteArrayOutputStream(data.size + 1024)
        for (box in boxes(source, 0, data.size)) {
            if (box.type != MOOF) { out.write(data, box.start, box.end - box.start); continue }
            val parts = fragments(source, box)
            // A 32-bit time is enough until it isn't: the field then has to grow, and everything around it with it.
            val times = parts.associateWith { (it.time + scaled(move, scales!![it.track] ?: 0, 1_000_000)).coerceAtLeast(0) }
            val wide = parts.filter { source.get(it.tfdt.body).toInt() == 0 && times.getValue(it) > 0xFFFFFFFFL }
            val moof = ByteArray(box.end - box.start + wide.size * 4)
            val target = ByteBuffer.wrap(moof)
            var copied = box.start
            fun at(position: Int) = position - box.start + wide.count { it.tfdt.body + 4 < position } * 4
            for (part in parts) {
                val field = part.tfdt.body + 4
                target.put(data, copied, field - copied)
                val long = part in wide || source.get(part.tfdt.body).toInt() == 1
                if (long) target.putLong(times.getValue(part)) else target.putInt(times.getValue(part).toInt())
                copied = part.tfdt.end
            }
            target.put(data, copied, box.end - copied)
            if (wide.isNotEmpty()) {
                fun grow(box: Box, by: Int) = at(box.start).let { target.putInt(it, target.getInt(it) + by) }
                grow(box, wide.size * 4)
                for (part in wide) { grow(part.box, 4); grow(part.tfdt, 4); target.put(at(part.tfdt.body), 1) }
                // Where the samples start is counted from the beginning of this box.
                for (part in parts) for (run in source.inside(part.box, TRUN))
                    if (source.get(run.body + 3).toInt() and 1 != 0) at(run.body + 8).let { target.putInt(it, target.getInt(it) + wide.size * 4) }
            }
            out.write(moof)
        }
        return out.toByteArray()
    }

    // MPEG-TS: 188-byte packets. Times are 33-bit counts of 1/90000 s in the stream clock and in each picture's header.

    private inline fun packets(data: ByteArray, use: (header: Int, payload: Int) -> Unit) {
        var at = 0
        while (at + PACKET <= data.size) {
            require(data[at] == SYNC)
            val control = data[at + 3].toInt() shr 4 and 3
            val payload = at + 4 + if (control and 2 != 0) 1 + (data[at + 4].toInt() and 0xFF) else 0
            use(at, if (control and 1 != 0 && data[at + 1].toInt() and 0x40 != 0 && payload + 19 <= at + PACKET) payload else -1)
            at += PACKET
        }
    }

    /** Positions of the presentation and decode times, when [at] starts a block that has them. */
    private fun times(data: ByteArray, at: Int): IntArray {
        if (at < 0 || data[at].toInt() != 0 || data[at + 1].toInt() != 0 || data[at + 2].toInt() != 1) return none
        val stream = data[at + 3].toInt() and 0xFF
        if (stream != 0xBD && stream !in 0xC0..0xEF) return none
        return when (data[at + 7].toInt() shr 6 and 3) { 2 -> intArrayOf(at + 9); 3 -> intArrayOf(at + 9, at + 14); else -> none }
    }

    private fun readTime(data: ByteArray, at: Int): Long {
        fun byte(i: Int) = data[at + i].toLong() and 0xFF
        return (byte(0) shr 1 and 7 shl 30) or (byte(1) shl 22) or (byte(2) shr 1 shl 15) or (byte(3) shl 7) or (byte(4) shr 1)
    }

    private fun writeTime(data: ByteArray, at: Int, value: Long) {
        data[at] = (data[at].toInt() and 0xF1 or ((value shr 29).toInt() and 0x0E)).toByte()
        data[at + 1] = (value shr 22).toByte()
        data[at + 2] = ((value shr 14).toInt() and 0xFE or 1).toByte()
        data[at + 3] = (value shr 7).toByte()
        data[at + 4] = ((value shl 1).toInt() and 0xFE or 1).toByte()
    }

    private fun firstTs(data: ByteArray): Long? {
        val firsts = HashMap<Int, Long>()
        packets(data) { header, payload ->
            val found = times(data, payload)
            if (found.isNotEmpty() && data[payload + 3].toInt() and 0xFF != 0xBD)
                firsts.putIfAbsent(data[header + 1].toInt() and 0x1F shl 8 or (data[header + 2].toInt() and 0xFF), found.minOf { readTime(data, it) })
        }
        return firsts.values.minOrNull()?.let { it * 100 / 9 }
    }

    private fun shiftTs(data: ByteArray, ticks: Long) = packets(data) { header, payload ->
        for (at in times(data, payload)) writeTime(data, at, readTime(data, at) + ticks and TS_MASK)
        // The stream clock, when this packet carries one.
        if (data[header + 3].toInt() and 0x20 != 0 && data[header + 4].toInt() and 0xFF >= 7 && data[header + 5].toInt() and 0x10 != 0) {
            val at = header + 6
            val clock = (0..3).fold(0L) { sum, i -> sum shl 8 or (data[at + i].toLong() and 0xFF) } shl 1 or (data[at + 4].toLong() shr 7 and 1)
            val moved = clock + ticks and TS_MASK
            for (i in 0..3) data[at + i] = (moved shr 25 - 8 * i).toByte()
            data[at + 4] = (data[at + 4].toInt() and 0x7F or ((moved and 1).toInt() shl 7)).toByte()
        }
    }

    private companion object {
        /** Parts overlap or miss each other by less than this in an unbroken stream. */
        const val JUMP = 500_000L
        /** The stream clock runs ahead of the picture, so a TS file can't start at exactly zero. */
        const val TS_BASE = 2_000_000L
        const val TS_MASK = (1L shl 33) - 1
        const val PACKET = 188
        const val SYNC: Byte = 0x47
        val none = IntArray(0)
        fun code(name: String) = name.fold(0) { sum, letter -> sum shl 8 or letter.code }
        val MOOV = code("moov"); val TRAK = code("trak"); val TKHD = code("tkhd"); val MDIA = code("mdia"); val MDHD = code("mdhd")
        val MOOF = code("moof"); val TRAF = code("traf"); val TFHD = code("tfhd"); val TFDT = code("tfdt"); val TRUN = code("trun")
    }
}
