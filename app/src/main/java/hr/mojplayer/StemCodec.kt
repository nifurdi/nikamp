package hr.mojplayer

import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile

/**
 * Sažimanje razdvojenih dijelova bez gubitka kvalitete (slično FLAC-u):
 * predviđanje svakog uzorka iz prethodnih (red 0–2) i Riceovo kodiranje razlike.
 * Tišina (npr. kad publika ili prateći vokali šute) zauzima gotovo ništa.
 *
 * Datoteka: "NKZ1", broj uzoraka (long), kanala (int), veličina bloka (int), pomak tablice (long),
 * zatim blokovi, a na kraju tablica pomaka blokova (za brzo skakanje po pjesmi).
 */
internal object StemCodec {
    const val MAGIC = 0x4E4B5A31          // "NKZ1"
    const val BLOCK = 4096
    const val HEADER = 4 + 8 + 4 + 4 + 8

    private class BitOut(cap: Int) {
        var buf = ByteArray(cap); var pos = 0; private var acc = 0L; private var n = 0
        fun put(v: Int, bits: Int) {
            acc = (acc shl bits) or (v.toLong() and ((1L shl bits) - 1)); n += bits
            while (n >= 8) { n -= 8; byte((acc ushr n).toInt()) }
        }
        fun unary(q: Int) {
            var left = q
            while (left >= 16) { put(0, 16); left -= 16 }
            put(1, left + 1)
        }
        private fun byte(b: Int) { if (pos == buf.size) buf = buf.copyOf(buf.size * 2); buf[pos++] = b.toByte() }
        fun flush() { if (n > 0) { byte((acc shl (8 - n)).toInt()); n = 0 }; acc = 0 }
    }

    private class BitIn(val buf: ByteArray, var pos: Int) {
        private var acc = 0L; private var n = 0
        fun get(bits: Int): Int {
            while (n < bits) { acc = (acc shl 8) or (buf[pos++].toLong() and 0xFF); n += 8 }
            n -= bits
            return ((acc ushr n) and ((1L shl bits) - 1)).toInt()
        }
        fun unary(): Int { var q = 0; while (get(1) == 0) q++; return q }
    }

    private fun zig(v: Int) = (v shl 1) xor (v shr 31)
    private fun unzig(u: Int) = (u ushr 1) xor -(u and 1)

    /** Kodira jedan blok: data[frame * ch + c], frames uzoraka. */
    fun encodeBlock(data: ShortArray, frames: Int, ch: Int): ByteArray {
        val out = BitOut(frames * ch * 2 + 64)
        val res = IntArray(frames)
        for (c in 0 until ch) {
            var silent = true
            for (i in 0 until frames) if (data[i * ch + c].toInt() != 0) { silent = false; break }
            if (silent) { out.put(3, 2); continue }
            // najbolji red predviđanja po zbroju apsolutnih razlika
            var bestOrder = 0; var bestCost = Long.MAX_VALUE
            for (order in 0..2) {
                var cost = 0L
                for (i in 0 until frames) cost += Math.abs(residual(data, i, c, ch, order))
                if (cost < bestCost) { bestCost = cost; bestOrder = order }
            }
            var sum = 0L
            for (i in 0 until frames) { val r = zig(residual(data, i, c, ch, bestOrder)); res[i] = r; sum += r }
            val mean = sum / frames
            var k = 0
            while (k < 20 && (1L shl (k + 1)) <= mean) k++
            out.put(bestOrder, 2); out.put(k, 5)
            for (i in 0 until frames) {
                val u = res[i]
                val q = u ushr k
                if (q < 24) { out.unary(q); if (k > 0) out.put(u and ((1 shl k) - 1), k) }
                else { out.unary(24); out.put(u ushr 16, 16); out.put(u and 0xFFFF, 16) }   // rijetki veliki skok
            }
        }
        out.flush()
        return out.buf.copyOf(out.pos)
    }

    private fun residual(d: ShortArray, i: Int, c: Int, ch: Int, order: Int): Int {
        val x = d[i * ch + c].toInt()
        return when {
            order == 0 || i == 0 -> x
            order == 1 || i == 1 -> x - d[(i - 1) * ch + c]
            else -> x - 2 * d[(i - 1) * ch + c] + d[(i - 2) * ch + c]
        }
    }

    fun decodeBlock(src: ByteArray, off: Int, frames: Int, ch: Int, dst: ShortArray) {
        val inp = BitIn(src, off)
        for (c in 0 until ch) {
            val order = inp.get(2)
            if (order == 3) { for (i in 0 until frames) dst[i * ch + c] = 0; continue }
            val k = inp.get(5)
            for (i in 0 until frames) {
                val q = inp.unary()
                val u = if (q < 24) (q shl k) or (if (k > 0) inp.get(k) else 0) else (inp.get(16) shl 16) or inp.get(16)
                val r = unzig(u)
                val x = when {
                    order == 0 || i == 0 -> r
                    order == 1 || i == 1 -> r + dst[(i - 1) * ch + c]
                    else -> r + 2 * dst[(i - 1) * ch + c] - dst[(i - 2) * ch + c]
                }
                dst[i * ch + c] = x.toShort()
            }
        }
    }
}

/** Zapisuje dijelove u sažetu datoteku, uzorak po uzorak (redom). */
internal class StemWriter(private val file: File, private val ch: Int) {
    private val raf = RandomAccessFile(file, "rw")
    private val block = ShortArray(StemCodec.BLOCK * ch)
    private var inBlock = 0
    private var frames = 0L
    private val offsets = ArrayList<Long>()
    private var pos = StemCodec.HEADER.toLong()

    init { raf.setLength(0); raf.seek(pos) }

    /** Jedan uzorak: ch vrijednosti. */
    fun put(v: ShortArray) {
        System.arraycopy(v, 0, block, inBlock * ch, ch)
        inBlock++; frames++
        if (inBlock == StemCodec.BLOCK) flushBlock()
    }

    private fun flushBlock() {
        if (inBlock == 0) return
        val bytes = StemCodec.encodeBlock(block, inBlock, ch)
        offsets.add(pos)
        raf.write(bytes); pos += bytes.size
        inBlock = 0
    }

    fun close() {
        flushBlock()
        val table = pos
        val tb = java.nio.ByteBuffer.allocate(offsets.size * 8 + 8)
        for (o in offsets) tb.putLong(o)
        tb.putLong(pos)   // kraj zadnjeg bloka
        raf.write(tb.array())
        raf.seek(0)
        raf.writeInt(StemCodec.MAGIC); raf.writeLong(frames); raf.writeInt(ch); raf.writeInt(StemCodec.BLOCK); raf.writeLong(table)
        raf.close()
    }
}

/** Čita sažetu datoteku od bilo kojeg uzorka; pamti zadnji dekodirani blok. */
internal class StemReader(file: File) {
    private val raf = RandomAccessFile(file, "r")
    val frames: Long
    val ch: Int
    private val blockSize: Int
    private val offsets: LongArray
    private var cachedBlock = -1
    private val cache: ShortArray
    private var raw = ByteArray(0)

    init {
        if (raf.readInt() != StemCodec.MAGIC) throw java.io.IOException("Nije sažeta datoteka")
        frames = raf.readLong(); ch = raf.readInt(); blockSize = raf.readInt()
        val table = raf.readLong()
        val nBlocks = ((frames + blockSize - 1) / blockSize).toInt()
        offsets = LongArray(nBlocks + 1)
        raf.seek(table)
        val tb = ByteArray((nBlocks + 1) * 8); raf.readFully(tb)
        val bb = java.nio.ByteBuffer.wrap(tb)
        for (i in 0..nBlocks) offsets[i] = bb.getLong()
        cache = ShortArray(blockSize * ch)
    }

    /** Kopira count uzoraka od idx u dst (count*ch); vraća koliko je stvarno pročitano. */
    fun read(idx: Long, count: Int, dst: ShortArray): Int {
        var done = 0
        while (done < count) {
            val f = idx + done
            if (f >= frames) break
            val b = (f / blockSize).toInt()
            if (b != cachedBlock) load(b)
            val inB = (f - b.toLong() * blockSize).toInt()
            val bFrames = minOf(blockSize.toLong(), frames - b.toLong() * blockSize).toInt()
            val n = minOf(count - done, bFrames - inB)
            System.arraycopy(cache, inB * ch, dst, done * ch, n * ch)
            done += n
        }
        return done
    }

    private fun load(b: Int) {
        val len = (offsets[b + 1] - offsets[b]).toInt()
        if (raw.size < len + 8) raw = ByteArray(len + 8)
        raf.seek(offsets[b]); raf.readFully(raw, 0, len)
        val bFrames = minOf(blockSize.toLong(), frames - b.toLong() * blockSize).toInt()
        StemCodec.decodeBlock(raw, 0, bFrames, ch, cache)
        cachedBlock = b
    }

    fun close() { try { raf.close() } catch (_: Exception) {} }
}
