package hr.mojplayer

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sqrt

/**
 * Dorada AI dijelova u frekvencijskoj domeni (STFT, 4096 točaka, korak 1024):
 *  - vokal -> glavni vokal (sredina stereo slike) + prateći vokali (raspoređeni lijevo/desno)
 *  - ostalo -> instrumenti + publika i šum (zvuk koji nije ni ton ni udarac; HPSS ostatak)
 * Maske su komplementarne: zbroj dva dobivena dijela je točno ulazni dio.
 */
internal class StemDsp(private val n: Int = 4096, private val hop: Int = 1024) {
    private val fft = Fft(n)
    private val bins = n / 2 + 1
    private val win = FloatArray(n) { sqrt(0.5 - 0.5 * cos(2.0 * PI * it / n)).toFloat() }
    private val re = FloatArray(n)
    private val im = FloatArray(n)

    /** Spektar stereo signala: po okviru i frekvenciji, lijevi i desni kanal. */
    class Spec(val frames: Int, val bins: Int) {
        val lr = FloatArray(frames * bins); val li = FloatArray(frames * bins)
        val rr = FloatArray(frames * bins); val ri = FloatArray(frames * bins)
    }

    fun stft(l: FloatArray, r: FloatArray, len: Int): Spec {
        val frames = (len + n) / hop + 1
        val sp = Spec(frames, bins)
        for (f in 0 until frames) {
            val start = f * hop - n          // signal je s obje strane podstavljen s n nula
            for (t in 0 until n) {
                val idx = start + t
                if (idx in 0 until len) { re[t] = l[idx] * win[t]; im[t] = r[idx] * win[t] } else { re[t] = 0f; im[t] = 0f }
            }
            fft.transform(re, im, false)
            val o = f * bins
            for (k in 0 until bins) {
                val nk = (n - k) and (n - 1)
                val ar = re[k]; val ai = im[k]; val br = re[nk]; val bi = -im[nk]
                sp.lr[o + k] = (ar + br) * 0.5f; sp.li[o + k] = (ai + bi) * 0.5f
                sp.rr[o + k] = (ai - bi) * 0.5f; sp.ri[o + k] = -(ar - br) * 0.5f
            }
        }
        return sp
    }

    /** Inverz: spektar pomnožen maskom (po okviru i frekvenciji) natrag u zvuk. */
    fun istft(sp: Spec, mask: FloatArray, invert: Boolean, outL: FloatArray, outR: FloatArray, len: Int) {
        val total = len + 2 * n
        val bufL = FloatArray(total); val bufR = FloatArray(total)
        val scale = 2f * hop / n
        for (f in 0 until sp.frames) {
            val o = f * bins
            for (k in 0 until bins) {
                var m = mask[o + k]
                if (invert) m = 1f - m
                val ylr = sp.lr[o + k] * m; val yli = sp.li[o + k] * m
                val yrr = sp.rr[o + k] * m; val yri = sp.ri[o + k] * m
                re[k] = ylr - yri; im[k] = yli + yrr
                if (k != 0 && k != n / 2) { re[n - k] = ylr + yri; im[n - k] = -yli + yrr }
            }
            fft.transform(re, im, true)
            val start = f * hop
            for (t in 0 until n) {
                val p = start + t
                if (p < total) { bufL[p] += re[t] * win[t] * scale; bufR[p] += im[t] * win[t] * scale }
            }
        }
        System.arraycopy(bufL, n, outL, 0, len)
        System.arraycopy(bufR, n, outR, 0, len)
    }

    /** Koliko je svaka točka spektra u sredini stereo slike (1 = sredina, 0 = sa strane). */
    private fun center(sp: Spec, i: Int): Float {
        val aL = sqrt(sp.lr[i] * sp.lr[i] + sp.li[i] * sp.li[i])
        val aR = sqrt(sp.rr[i] * sp.rr[i] + sp.ri[i] * sp.ri[i])
        val sr = (sp.lr[i] - sp.rr[i]) * 0.5f; val si = (sp.li[i] - sp.ri[i]) * 0.5f
        return (1f - 2f * sqrt(sr * sr + si * si) / (aL + aR + 1e-9f)).coerceIn(0f, 1f)
    }

    /** Maska glavnog vokala (sredina). Prateći vokali = 1 - maska. */
    fun leadMask(sp: Spec, power: Int = 4): FloatArray {
        val m = FloatArray(sp.frames * sp.bins)
        for (i in m.indices) {
            var c = center(sp, i)
            var p = 1f
            repeat(power) { p *= c }
            m[i] = p
        }
        return m
    }

    /** Maska publike i šuma: ni trajni ton ni udarac (HPSS ostatak), malo jače ako je raširen. */
    fun crowdMask(sp: Spec): FloatArray {
        val fr = sp.frames; val bn = sp.bins
        val mag = FloatArray(fr * bn)
        for (i in mag.indices) {
            mag[i] = sqrt(sp.lr[i] * sp.lr[i] + sp.li[i] * sp.li[i]) + sqrt(sp.rr[i] * sp.rr[i] + sp.ri[i] * sp.ri[i])
        }
        val m = FloatArray(fr * bn)
        val tT = FloatArray(9); val tF = FloatArray(17)
        for (f in 0 until fr) {
            for (k in 0 until bn) {
                var c1 = 0
                for (q in f - 4..f + 4) if (q in 0 until fr) tT[c1++] = mag[q * bn + k]
                val h = median(tT, c1)
                var c2 = 0
                for (q in k - 8..k + 8) if (q in 0 until bn) tF[c2++] = mag[f * bn + q]
                val p = median(tF, c2)
                val hh = h * h / (h * h + p * p + 1e-12f)
                val d = 1f - Math.abs(2f * hh - 1f)
                val res = d * d
                val i = f * bn + k
                m[i] = (res * (0.6f + 0.4f * (1f - center(sp, i)))).coerceIn(0f, 1f)
            }
        }
        return m
    }

    private fun median(a: FloatArray, n: Int): Float {
        for (i in 1 until n) {
            val v = a[i]; var j = i - 1
            while (j >= 0 && a[j] > v) { a[j + 1] = a[j]; j-- }
            a[j + 1] = v
        }
        return a[n / 2]
    }
}
