package hr.mojplayer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.Random

class StemCodecTest {
    private val ch = 16

    private fun song(frames: Int): ShortArray {
        val rnd = Random(3)
        val d = ShortArray(frames * ch)
        for (i in 0 until frames) {
            for (c in 0 until ch) {
                val stem = c / 2
                val v = when (stem) {
                    0 -> if (i % 22050 < 2000) rnd.nextGaussian() * 8000 * Math.exp(-(i % 22050) / 400.0) else 0.0   // bubanj
                    1 -> Math.sin(2 * Math.PI * 55 * i / 44100.0) * 9000                                              // bas
                    2 -> Math.sin(2 * Math.PI * 330 * i / 44100.0 + c) * 6000 + rnd.nextGaussian() * 30               // vokal
                    7 -> 0.0                                                                                          // publika šuti
                    else -> if (i < frames / 3) rnd.nextGaussian() * 200 else 0.0
                }
                d[i * ch + c] = v.coerceIn(-32768.0, 32767.0).toInt().toShort()
            }
        }
        // ekstremi
        d[5 * ch] = Short.MAX_VALUE; d[6 * ch] = Short.MIN_VALUE; d[7 * ch] = Short.MAX_VALUE
        return d
    }

    @Test fun roundTripExactAndSmaller() {
        val frames = 44100 * 6 + 123
        val d = song(frames)
        val f = File.createTempFile("stems", ".s8z")
        val w = StemWriter(f, ch)
        val one = ShortArray(ch)
        for (i in 0 until frames) { System.arraycopy(d, i * ch, one, 0, ch); w.put(one) }
        w.close()
        val raw = frames.toLong() * ch * 2
        println("sažeto ${f.length()} B od $raw B (${100 * f.length() / raw} %)")
        assertTrue(f.length() < raw)
        val r = StemReader(f)
        assertEquals(frames.toLong(), r.frames)
        val all = ShortArray(frames * ch)
        assertEquals(frames, r.read(0, frames, all))
        for (i in d.indices) if (d[i] != all[i]) throw AssertionError("razlika na $i: ${d[i]} != ${all[i]}")
        // skakanje po pjesmi
        val rnd = Random(9)
        repeat(50) {
            val idx = rnd.nextInt(frames).toLong(); val cnt = 1 + rnd.nextInt(9000)
            val part = ShortArray(cnt * ch)
            val got = r.read(idx, cnt, part)
            assertEquals(minOf(cnt.toLong(), frames - idx).toInt(), got)
            for (j in 0 until got * ch) assertEquals(d[(idx * ch).toInt() + j], part[j])
        }
        r.close(); f.delete()
    }

    @Test fun noiseWorstCaseStillExact() {
        val frames = 10000
        val rnd = Random(5)
        val d = ShortArray(frames * ch) { (rnd.nextInt(65536) - 32768).toShort() }
        val f = File.createTempFile("stems", ".s8z")
        val w = StemWriter(f, ch); val one = ShortArray(ch)
        for (i in 0 until frames) { System.arraycopy(d, i * ch, one, 0, ch); w.put(one) }
        w.close()
        val r = StemReader(f); val all = ShortArray(frames * ch); r.read(0, frames, all)
        for (i in d.indices) assertEquals(d[i], all[i])
        println("čisti šum: ${f.length()} B od ${frames * ch * 2} B")
        r.close(); f.delete()
    }
}
