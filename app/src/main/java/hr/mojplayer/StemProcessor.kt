package hr.mojplayer

import android.content.Context
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.common.util.UnstableApi
import java.nio.ByteBuffer
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/** Koji su instrumenti uključeni. Mijenja se iz izbornika Instrumenti i čuje se odmah. */
object Stems {
    const val VOCAL = 0
    const val GUITAR = 1
    const val BASS = 2
    const val KICK = 3
    const val SNARE = 4
    const val CYMBALS = 5
    const val COUNT = 6

    val on = BooleanArray(COUNT) { true }

    fun load(ctx: Context) {
        val p = ctx.getSharedPreferences("stems2", Context.MODE_PRIVATE)
        for (i in 0 until COUNT) on[i] = p.getBoolean("s$i", true)
    }

    fun save(ctx: Context) {
        val e = ctx.getSharedPreferences("stems2", Context.MODE_PRIVATE).edit()
        for (i in 0 until COUNT) e.putBoolean("s$i", on[i])
        e.apply()
    }
}

/** Brza Fourierova transformacija (radix-2), za rastav zvuka na frekvencije. */
private class Fft(private val n: Int) {
    private val cosT = FloatArray(n / 2) { cos(2.0 * PI * it / n).toFloat() }
    private val sinT = FloatArray(n / 2) { sin(2.0 * PI * it / n).toFloat() }
    private val rev = IntArray(n).also { r ->
        val bits = Integer.numberOfTrailingZeros(n)
        for (i in 0 until n) r[i] = Integer.reverse(i) ushr (32 - bits)
    }

    fun transform(re: FloatArray, im: FloatArray, inverse: Boolean) {
        for (i in 0 until n) {
            val j = rev[i]
            if (j > i) {
                val tr = re[i]; re[i] = re[j]; re[j] = tr
                val ti = im[i]; im[i] = im[j]; im[j] = ti
            }
        }
        var size = 2
        while (size <= n) {
            val half = size / 2
            val step = n / size
            var i = 0
            while (i < n) {
                var k = 0
                for (j in i until i + half) {
                    val wr = cosT[k]
                    val wi = if (inverse) sinT[k] else -sinT[k]
                    val a = j + half
                    val xr = re[a] * wr - im[a] * wi
                    val xi = re[a] * wi + im[a] * wr
                    re[a] = re[j] - xr; im[a] = im[j] - xi
                    re[j] += xr; im[j] += xi
                    k += step
                }
                i += size
            }
            size *= 2
        }
        if (inverse) {
            val s = 1f / n
            for (i in 0 until n) { re[i] *= s; im[i] *= s }
        }
    }
}

/**
 * Razdvajanje instrumenata u stvarnom vremenu, po frekvencijama.
 *
 * Zvuk se svakih ~12 ms rastavi na 1025 frekvencija. Za svaku frekvenciju gleda se:
 *  - visina tona: svaki instrument ima svoje frekvencijsko područje
 *    (bas bubanj 35–120 Hz, bas gitara 35–250 Hz, doboš 150–320 Hz i 1,8–6 kHz,
 *     vokal 200 Hz – 4,5 kHz, činele i hi-hat iznad 5 kHz, gitara 80 Hz – 8 kHz),
 *  - je li zvuk udarac ili trajni ton (bubnjevi su udarci, pjevanje i gitara traju),
 *  - je li zvuk u sredini stereo slike (vokal) ili sa strane (gitare).
 * Svaka frekvencija se raspodijeli instrumentima, pa kad je sve uključeno pjesma je ista kao original.
 */
@OptIn(UnstableApi::class)
class StemProcessor : BaseAudioProcessor() {
    private companion object {
        const val N = 2048
        const val H = 512
        const val B = N / 2 + 1
        const val D = 9          // okvira za prepoznavanje trajnih tonova
        const val CEN = 4        // obrađuje se srednji okvir (malo kašnjenje, ~0,1 s)
        const val FM = 8         // susjednih frekvencija za prepoznavanje udaraca
    }

    private var channels = 2
    private val win = FloatArray(N) { sqrt(0.5 * (1.0 - cos(2.0 * PI * it / N))).toFloat() }
    private val fft = Fft(N)
    private val inL = FloatArray(N)
    private val inR = FloatArray(N)
    private var inCount = 0
    private val re = FloatArray(N)
    private val im = FloatArray(N)
    private val sLr = Array(D) { FloatArray(B) }
    private val sLi = Array(D) { FloatArray(B) }
    private val sRr = Array(D) { FloatArray(B) }
    private val sRi = Array(D) { FloatArray(B) }
    private val mag = Array(D) { FloatArray(B) }
    private var ringPos = 0
    private val olaL = FloatArray(N)
    private val olaR = FloatArray(N)
    private val tmpT = FloatArray(D)
    private val tmpF = FloatArray(2 * FM + 1)
    private val g = FloatArray(Stems.COUNT) { 1f }

    // frekvencijska područja instrumenata
    private val wKick = FloatArray(B)
    private val wSnL = FloatArray(B)
    private val wSnH = FloatArray(B)
    private val wHat = FloatArray(B)
    private val wHatH = FloatArray(B)
    private val wBass = FloatArray(B)
    private val wVoc = FloatArray(B)
    private val wGtr = FloatArray(B)
    private val wSub = FloatArray(B)

    private fun ramp(f: Float, a: Float, b: Float): Float {
        val t = ((f - a) / (b - a)).coerceIn(0f, 1f)
        return t * t * (3f - 2f * t)
    }

    private fun band(f: Float, lo: Float, hi: Float) = ramp(f, lo * 0.7f, lo * 1.3f) * (1f - ramp(f, hi * 0.75f, hi * 1.3f))

    override fun onConfigure(inputAudioFormat: AudioProcessor.AudioFormat): AudioProcessor.AudioFormat {
        if (inputAudioFormat.encoding != C.ENCODING_PCM_16BIT) {
            throw AudioProcessor.UnhandledAudioFormatException(inputAudioFormat)
        }
        if (inputAudioFormat.channelCount !in 1..2) return AudioProcessor.AudioFormat.NOT_SET
        channels = inputAudioFormat.channelCount
        val rate = inputAudioFormat.sampleRate.toFloat()
        for (k in 0 until B) {
            val f = k * rate / N
            wKick[k] = band(f, 35f, 120f)
            wSnL[k] = band(f, 150f, 320f)
            wSnH[k] = band(f, 1800f, 6000f)
            wHat[k] = ramp(f, 4500f, 7000f)
            wHatH[k] = ramp(f, 8000f, 11000f)
            wBass[k] = band(f, 35f, 250f)
            wVoc[k] = band(f, 200f, 4500f)
            wGtr[k] = band(f, 80f, 8000f)
            wSub[k] = 1f - ramp(f, 55f, 95f)
        }
        return inputAudioFormat
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        val frameBytes = 2 * channels
        val frames = inputBuffer.remaining() / frameBytes
        if (frames == 0) { inputBuffer.position(inputBuffer.limit()); return }
        val hops = (inCount + frames) / H
        val out = replaceOutputBuffer(hops * H * frameBytes)
        var p = inputBuffer.position()
        for (x in 0 until frames) {
            val l = inputBuffer.getShort(p).toFloat()
            val r = if (channels == 2) inputBuffer.getShort(p + 2).toFloat() else l
            p += frameBytes
            push(l, r, out)
        }
        inputBuffer.position(inputBuffer.limit())
        out.flip()
    }

    override fun onQueueEndOfStream() {
        val frameBytes = 2 * channels
        val zeros = N + CEN * H
        val hops = (inCount + zeros) / H
        val out = replaceOutputBuffer(hops * H * frameBytes)
        for (x in 0 until zeros) push(0f, 0f, out)
        out.flip()
    }

    private fun push(l: Float, r: Float, out: ByteBuffer) {
        inL[N - H + inCount] = l
        inR[N - H + inCount] = r
        inCount++
        if (inCount == H) {
            processHop(out)
            inCount = 0
        }
    }

    private fun median(a: FloatArray, n: Int): Float {
        for (i in 1 until n) {
            val v = a[i]
            var j = i - 1
            while (j >= 0 && a[j] > v) { a[j + 1] = a[j]; j-- }
            a[j + 1] = v
        }
        return a[n / 2]
    }

    private fun processHop(out: ByteBuffer) {
        // 1) lijevi i desni kanal zajedno u jednoj transformaciji
        for (n in 0 until N) { re[n] = inL[n] * win[n]; im[n] = inR[n] * win[n] }
        fft.transform(re, im, false)
        val slot = ringPos
        val lr = sLr[slot]; val li = sLi[slot]; val rr = sRr[slot]; val ri = sRi[slot]; val mg = mag[slot]
        for (k in 0 until B) {
            val nk = (N - k) and (N - 1)
            val ar = re[k]; val ai = im[k]; val br = re[nk]; val bi = -im[nk]
            lr[k] = (ar + br) * 0.5f; li[k] = (ai + bi) * 0.5f
            rr[k] = (ai - bi) * 0.5f; ri[k] = -(ar - br) * 0.5f
            mg[k] = sqrt(lr[k] * lr[k] + li[k] * li[k]) + sqrt(rr[k] * rr[k] + ri[k] * ri[k])
        }
        ringPos = (ringPos + 1) % D
        val cen = (ringPos - 1 - CEN + 2 * D) % D

        // 2) glatko prati odabir (bez pucketanja)
        var allOne = true
        for (i in 0 until Stems.COUNT) {
            val t = if (Stems.on[i]) 1f else 0f
            g[i] += (t - g[i]) * 0.35f
            if (t < 1f || g[i] < 0.999f) allOne = false
        }

        // 3) raspodjela svake frekvencije instrumentima
        val cLr = sLr[cen]; val cLi = sLi[cen]; val cRr = sRr[cen]; val cRi = sRi[cen]; val cMag = mag[cen]
        for (k in 0 until B) {
            var gm = 1f
            var gs = 1f
            val mr = (cLr[k] + cRr[k]) * 0.5f; val mi = (cLi[k] + cRi[k]) * 0.5f
            val sr = (cLr[k] - cRr[k]) * 0.5f; val si = (cLi[k] - cRi[k]) * 0.5f
            if (!allOne) {
                val aL = sqrt(cLr[k] * cLr[k] + cLi[k] * cLi[k])
                val aR = sqrt(cRr[k] * cRr[k] + cRi[k] * cRi[k])
                val sMag = sqrt(sr * sr + si * si)
                val c = (1f - 2f * sMag / (aL + aR + 1e-9f)).coerceIn(0f, 1f)
                val c2 = c * c
                for (j in 0 until D) tmpT[j] = mag[j][k]
                val hm = median(tmpT, D)
                var cnt = 0
                for (q in k - FM..k + FM) if (q in 0 until B) tmpF[cnt++] = cMag[q]
                val pm = median(tmpF, cnt)
                // udarac = naglo jači od uobičajenog na toj frekvenciji
                val tr = (cMag[k] - hm).coerceAtLeast(0f) * 3f
                val pp = if (tr > pm) tr else pm
                val h = hm * hm / (hm * hm + pp * pp + 1e-12f)
                val p = 1f - h

                val kick = (p + 0.6f * h * wSub[k]) * wKick[k]
                val snare = p * (wSnL[k] + 0.7f * wSnH[k])
                val hat = p * wHat[k] + h * wHatH[k] * 0.3f
                val bass = h * wBass[k] * (1f - 0.6f * wSub[k] * wKick[k])
                val vocM = h * wVoc[k] * c2
                val gtrM = h * (1f - wBass[k]) * (1f - c2 * wVoc[k]) * (0.3f + 0.7f * wGtr[k]) + 0.02f
                val gtrS = h * (1f - wBass[k]) * (0.3f + 0.7f * wGtr[k]) + 0.02f

                val common = kick * g[Stems.KICK] + snare * g[Stems.SNARE] + hat * g[Stems.CYMBALS] + bass * g[Stems.BASS]
                val commonSum = kick + snare + hat + bass
                gm = (common + vocM * g[Stems.VOCAL] + gtrM * g[Stems.GUITAR]) / (commonSum + vocM + gtrM)
                gs = (common + gtrS * g[Stems.GUITAR]) / (commonSum + gtrS)
            }
            val ylr = gm * mr + gs * sr; val yli = gm * mi + gs * si
            val yrr = gm * mr - gs * sr; val yri = gm * mi - gs * si
            re[k] = ylr - yri; im[k] = yli + yrr
            if (k != 0 && k != N / 2) {
                val nk = N - k
                re[nk] = ylr + yri; im[nk] = -yli + yrr
            }
        }

        // 4) natrag u zvuk
        fft.transform(re, im, true)
        for (n in 0 until N) {
            olaL[n] += re[n] * win[n] * 0.5f
            olaR[n] += im[n] * win[n] * 0.5f
        }
        for (n in 0 until H) {
            out.putShort(clip(olaL[n]))
            if (channels == 2) out.putShort(clip(olaR[n]))
        }
        System.arraycopy(olaL, H, olaL, 0, N - H); java.util.Arrays.fill(olaL, N - H, N, 0f)
        System.arraycopy(olaR, H, olaR, 0, N - H); java.util.Arrays.fill(olaR, N - H, N, 0f)
        System.arraycopy(inL, H, inL, 0, N - H)
        System.arraycopy(inR, H, inR, 0, N - H)
    }

    private fun clip(v: Float): Short {
        val x = if (v > 32767f) 32767f else if (v < -32768f) -32768f else v
        return x.toInt().toShort()
    }

    private fun clearAll() {
        inL.fill(0f); inR.fill(0f); olaL.fill(0f); olaR.fill(0f)
        for (j in 0 until D) { sLr[j].fill(0f); sLi[j].fill(0f); sRr[j].fill(0f); sRi[j].fill(0f); mag[j].fill(0f) }
        inCount = 0
        ringPos = 0
    }

    override fun onFlush() = clearAll()

    override fun onReset() {
        clearAll()
        g.fill(1f)
    }
}
