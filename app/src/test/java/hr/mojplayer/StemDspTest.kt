package hr.mojplayer

import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random

class StemDspTest {
    private val len = 60000
    private val rnd = Random(1)
    private fun noise() = FloatArray(len) { rnd.nextGaussian().toFloat() * 1000f }
    private fun maxErr(a: FloatArray, b: FloatArray): Float { var m = 0f; for (i in a.indices) m = maxOf(m, Math.abs(a[i] - b[i])); return m }
    private fun rms(a: FloatArray): Double = Math.sqrt(a.sumOf { (it * it).toDouble() } / a.size)

    @Test fun fftMatchesDft() {
        val n = 64; val f = Fft(n)
        val re = FloatArray(n) { rnd.nextFloat() }; val im = FloatArray(n) { rnd.nextFloat() }
        val r0 = re.copyOf(); val i0 = im.copyOf()
        f.transform(re, im, false)
        for (k in 0 until n) {
            var sr = 0.0; var si = 0.0
            for (t in 0 until n) { val a = -2 * Math.PI * k * t / n; sr += r0[t] * Math.cos(a) - i0[t] * Math.sin(a); si += r0[t] * Math.sin(a) + i0[t] * Math.cos(a) }
            assertTrue(Math.abs(sr - re[k]) < 1e-3 && Math.abs(si - im[k]) < 1e-3)
        }
        f.transform(re, im, true)
        for (t in 0 until n) assertTrue(Math.abs(re[t] - r0[t]) < 1e-4 && Math.abs(im[t] - i0[t]) < 1e-4)
    }

    @Test fun splitsSumBackToInput() {
        val d = StemDsp(); val l = noise(); val r = noise()
        val sp = d.stft(l, r, len)
        for (mask in listOf(d.leadMask(sp), d.crowdMask(sp))) {
            val aL = FloatArray(len); val aR = FloatArray(len); val bL = FloatArray(len); val bR = FloatArray(len)
            d.istft(sp, mask, false, aL, aR, len); d.istft(sp, mask, true, bL, bR, len)
            val sL = FloatArray(len) { aL[it] + bL[it] }; val sR = FloatArray(len) { aR[it] + bR[it] }
            val e = maxOf(maxErr(sL, l), maxErr(sR, r))
            println("zbroj dijelova vs ulaz, max greška $e (rms ulaza ${rms(l)})")
            assertTrue(e < 1f)
        }
    }

    @Test fun centeredVoiceIsLead() {
        val d = StemDsp(); val c = noise(); val l = c.copyOf(); val r = c.copyOf()
        val sp = d.stft(l, r, len); val m = d.leadMask(sp)
        val aL = FloatArray(len); val aR = FloatArray(len); val bL = FloatArray(len); val bR = FloatArray(len)
        d.istft(sp, m, false, aL, aR, len); d.istft(sp, m, true, bL, bR, len)
        println("sredina: glavni ${rms(aL)}, prateći ${rms(bL)}")
        assertTrue(rms(bL) < rms(aL) * 0.01)
        // suprotna faza / samo jedna strana -> prateći
        val side = noise(); val z = FloatArray(len)
        val sp2 = d.stft(side, z, len); val m2 = d.leadMask(sp2)
        d.istft(sp2, m2, false, aL, aR, len); d.istft(sp2, m2, true, bL, bR, len)
        println("strana: glavni ${rms(aL)}, prateći ${rms(bL)}")
        assertTrue(rms(aL) < rms(bL) * 0.05)
    }

    @Test fun crowdTakesNoiseNotTones() {
        val d = StemDsp()
        val tone = FloatArray(len) { (Math.sin(2 * Math.PI * 440 * it / 44100.0) * 3000).toFloat() }
        val sp = d.stft(tone, tone.copyOf(), len); val m = d.crowdMask(sp)
        val aL = FloatArray(len); val aR = FloatArray(len)
        d.istft(sp, m, false, aL, aR, len)
        println("ton -> publika ${rms(aL)} od ${rms(tone)}")
        assertTrue(rms(aL) < rms(tone) * 0.2)
        val nz = noise(); val nz2 = noise()
        val sp2 = d.stft(nz, nz2, len); val m2 = d.crowdMask(sp2)
        d.istft(sp2, m2, false, aL, aR, len)
        println("šum -> publika ${rms(aL)} od ${rms(nz)}")
        assertTrue(rms(aL) > rms(nz) * 0.4)
    }
}
