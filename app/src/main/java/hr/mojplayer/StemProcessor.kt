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
        const val N = 4096
        const val H = 1024
        const val B = N / 2 + 1
        const val D = 9          // okvira za prepoznavanje trajnih tonova
        const val CEN = 4        // obrađuje se srednji okvir (malo kašnjenje, ~0,1 s)
        const val FM = 16        // susjednih frekvencija za prepoznavanje udaraca
        const val NB = 8         // harmonika za praćenje tona bas gitare
        const val NBM = 12       // harmonika koje pripadaju basu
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
    private val wHiB = FloatArray(B)
    private var binW = 10.77f
    private var bCands = FloatArray(0)
    private val cArr = FloatArray(B)
    private val hArr = FloatArray(B)
    private val hc = FloatArray(B)
    private val comb = FloatArray(B)
    private val hWts = FloatArray(NB) { Math.pow(0.85, it.toDouble()).toFloat() }

    private fun ramp(f: Float, a: Float, b: Float): Float {
        val t = ((f - a) / (b - a)).coerceIn(0f, 1f)
        return t * t * (3f - 2f * t)
    }

    private fun band(f: Float, lo: Float, hi: Float) = ramp(f, lo * 0.7f, lo * 1.3f) * (1f - ramp(f, hi * 0.75f, hi * 1.3f))

    override fun onConfigure(inputAudioFormat: AudioProcessor.AudioFormat): AudioProcessor.AudioFormat {
        if (inputAudioFormat.encoding != C.ENCODING_PCM_16BIT) {
            throw AudioProcessor.UnhandledAudioFormatException(inputAudioFormat)
        }
        channels = inputAudioFormat.channelCount
        if (channels == Separator.CHANNELS || channels == 4) {
            // pjesma razdvojena AI-jem: dijelove miješamo u stereo prema postavkama u izborniku Instrumenti
            return AudioProcessor.AudioFormat(inputAudioFormat.sampleRate, 2, C.ENCODING_PCM_16BIT)
        }
        if (channels !in 1..2) return AudioProcessor.AudioFormat.NOT_SET
        val rate = inputAudioFormat.sampleRate.toFloat()
        for (k in 0 until B) {
            val f = k * rate / N
            wKick[k] = band(f, 35f, 120f)
            wSnL[k] = band(f, 150f, 320f)
            wSnH[k] = band(f, 1800f, 6000f)
            wHat[k] = ramp(f, 4500f, 7000f)
            wHatH[k] = ramp(f, 8000f, 11000f)
            wBass[k] = band(f, 35f, 200f)
            wVoc[k] = band(f, 200f, 4500f)
            wGtr[k] = band(f, 80f, 8000f)
            wSub[k] = 1f - ramp(f, 55f, 95f)
            wHiB[k] = ramp(f, 110f, 180f)
        }
        binW = rate / N
        val steps = (Math.log(200.0 / 35.0) / Math.log(2.0) * 48).toInt()
        bCands = FloatArray(steps) { (35.0 * Math.pow(2.0, it / 48.0)).toFloat() }
        return inputAudioFormat
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        if (channels == Separator.CHANNELS) { mixAi(inputBuffer); return }
        if (channels == 4) { mixTimecode(inputBuffer); return }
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
        if (channels == Separator.CHANNELS || channels == 4) return
        val frameBytes = 2 * channels
        val zeros = N + CEN * H
        val hops = (inCount + zeros) / H
        val out = replaceOutputBuffer(hops * H * frameBytes)
        for (x in 0 until zeros) push(0f, 0f, out)
        out.flip()
    }

    // glasnoće AI dijelova, glatko prate postavke (~20 ms, bez pucketanja)
    private val ag = FloatArray(AiStems.COUNT) { AiStems.gain(it) }

    /** Stari format (.s6): 8 kanala - bubnjevi L/D, bas, vokal, gitara L/D, ostalo L/D. */
    private fun mixAi(inp: ByteBuffer) {
        val frames = inp.remaining() / Separator.FRAME_BYTES
        val out = replaceOutputBuffer(frames * 4)
        var p = inp.position()
        val target = FloatArray(AiStems.COUNT) { AiStems.gain(it) }
        for (f in 0 until frames) {
            for (i in 0 until AiStems.COUNT) ag[i] += (target[i] - ag[i]) * 0.0012f
            val d0 = inp.getShort(p).toFloat(); val d1 = inp.getShort(p + 2).toFloat()
            val bs = inp.getShort(p + 4).toFloat(); val vo = inp.getShort(p + 6).toFloat()
            val g0 = inp.getShort(p + 8).toFloat(); val g1 = inp.getShort(p + 10).toFloat()
            val o0 = inp.getShort(p + 12).toFloat(); val o1 = inp.getShort(p + 14).toFloat()
            val common = bs * ag[AiStems.BASS] + vo * ag[AiStems.LEAD]
            val l = common + d0 * ag[AiStems.DRUMS] + g0 * ag[AiStems.GUITAR] + o0 * ag[AiStems.OTHER]
            val r = common + d1 * ag[AiStems.DRUMS] + g1 * ag[AiStems.GUITAR] + o1 * ag[AiStems.OTHER]
            out.putShort(clip(l)); out.putShort(clip(r))
            p += Separator.FRAME_BYTES
        }
        inp.position(inp.limit())
        out.flip()
    }

    /** Čitač razdvojenih dijelova: sažeti (.s8z) ili nesažeti (.s8). */
    private interface Src { fun read(idx: Long, count: Int, dst: ShortArray): Int; fun close() }

    private class RawSrc(path: String) : Src {
        private val raf = java.io.RandomAccessFile(path, "r")
        private var b = ByteArray(0)
        override fun read(idx: Long, count: Int, dst: ShortArray): Int {
            val bytes = count * Separator.FRAME8
            if (b.size < bytes) b = ByteArray(bytes)
            raf.seek(idx * Separator.FRAME8)
            var got = 0
            while (got < bytes) { val n = raf.read(b, got, bytes - got); if (n <= 0) break; got += n }
            val frames = got / Separator.FRAME8
            for (i in 0 until frames * Separator.OUT_STEMS * 2) dst[i] = ((b[2 * i].toInt() and 0xFF) or (b[2 * i + 1].toInt() shl 8)).toShort()
            return frames
        }
        override fun close() = raf.close()
    }

    private class ZSrc(path: String) : Src {
        private val r = StemReader(java.io.File(path))
        override fun read(idx: Long, count: Int, dst: ShortArray) = r.read(idx, count, dst)
        override fun close() = r.close()
    }

    // datoteke razdvojenih dijelova, otvorene po broju datoteke
    private val files = HashMap<Int, Src>()
    private var blk = ShortArray(0)

    private fun fileFor(token: Int): Src? {
        files[token]?.let { return it }
        val path = AiTokens.path(token) ?: return null
        return try { (if (path.endsWith(".s8z")) ZSrc(path) else RawSrc(path)).also { files[token] = it } } catch (_: Exception) { null }
    }

    /**
     * Novi format (.s8): ulaz je vremenski kod (oznaka, broj datoteke, redni broj uzorka).
     * Za svaki uzorak čitamo 8 stereo dijelova iz datoteke i miješamo ih prema postavkama.
     */
    private fun mixTimecode(inp: ByteBuffer) {
        val frames = inp.remaining() / 8
        val out = replaceOutputBuffer(frames * 4)
        val base = inp.position()
        val target = FloatArray(AiStems.COUNT) { AiStems.gain(it) }
        var f = 0
        while (f < frames) {
            val p = base + f * 8
            val magic = inp.getShort(p)
            val token = inp.getShort(p + 2).toInt() and 0xFFFF
            val idx = ((inp.getShort(p + 4).toInt() and 0xFFFF).toLong() shl 16) or (inp.getShort(p + 6).toLong() and 0xFFFF)
            // niz uzastopnih uzoraka iste datoteke
            var run = 1
            while (f + run < frames) {
                val q = base + (f + run) * 8
                val i2 = ((inp.getShort(q + 4).toInt() and 0xFFFF).toLong() shl 16) or (inp.getShort(q + 6).toLong() and 0xFFFF)
                if (inp.getShort(q) != magic || (inp.getShort(q + 2).toInt() and 0xFFFF) != token || i2 != idx + run) break
                run++
            }
            val src = if (magic == STEM_MAGIC) fileFor(token) else null
            val chs = Separator.OUT_STEMS * 2
            if (blk.size < run * chs) blk = ShortArray(run * chs)
            val okFrames = if (src != null) (try { src.read(idx, run, blk) } catch (_: Exception) { 0 }) else 0
            for (j in 0 until run) {
                for (i in 0 until AiStems.COUNT) ag[i] += (target[i] - ag[i]) * 0.0012f
                if (j >= okFrames) { out.putShort(0); out.putShort(0); continue }
                var l = 0f; var r = 0f
                val o = j * chs
                for (s in 0 until AiStems.COUNT) {
                    val g = ag[s]
                    if (g < 0.0005f) continue
                    l += g * blk[o + 2 * s]
                    r += g * blk[o + 2 * s + 1]
                }
                out.putShort(clip(l)); out.putShort(clip(r))
            }
            f += run
        }
        inp.position(inp.limit())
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
        if (!allOne) {
            // 3a) za svaku frekvenciju: koliko je u sredini (c) i koliko je trajni ton (h)
            for (k in 0 until B) {
                val sr = (cLr[k] - cRr[k]) * 0.5f; val si = (cLi[k] - cRi[k]) * 0.5f
                val aL = sqrt(cLr[k] * cLr[k] + cLi[k] * cLi[k])
                val aR = sqrt(cRr[k] * cRr[k] + cRi[k] * cRi[k])
                val c = (1f - 2f * sqrt(sr * sr + si * si) / (aL + aR + 1e-9f)).coerceIn(0f, 1f)
                for (j in 0 until D) tmpT[j] = mag[j][k]
                val hm = median(tmpT, D)
                var cnt = 0
                for (q in k - FM..k + FM) if (q in 0 until B) tmpF[cnt++] = cMag[q]
                val pm = median(tmpF, cnt)
                val tr = (cMag[k] - hm).coerceAtLeast(0f) * 3f
                val pp = if (tr > pm) tr else pm
                val h = hm * hm / (hm * hm + pp * pp + 1e-12f)
                cArr[k] = c; hArr[k] = h
                hc[k] = cMag[k] * h * c * c
            }
            // 3b) prati ton bas gitare i označi njegove više harmonike
            bassComb()
        }
        for (k in 0 until B) {
            var gm = 1f
            var gs = 1f
            val mr = (cLr[k] + cRr[k]) * 0.5f; val mi = (cLi[k] + cRi[k]) * 0.5f
            val sr = (cLr[k] - cRr[k]) * 0.5f; val si = (cLi[k] - cRi[k]) * 0.5f
            if (!allOne) {
                val c = cArr[k]; val h = hArr[k]; val p = 1f - h
                val c2 = c * c; val c4 = c2 * c2; val c8 = c4 * c4
                val cb = comb[k]

                val kick = (p + 0.6f * h * wSub[k]) * wKick[k] * c4
                val snare = p * (wSnL[k] + 0.7f * wSnH[k]) * c4
                val hat = p * wHat[k] + h * wHatH[k] * 0.3f
                var bass = h * wBass[k] * (1f - 0.6f * wSub[k] * wKick[k])
                bass *= (1f - wHiB[k]) + wHiB[k] * c8
                val bComb = h * cb * (1f - wHat[k])
                if (bComb > bass) bass = bComb
                val vocM = h * wVoc[k] * c8
                val gtrBase = h * (1f - wBass[k]) * (1f - cb) * (0.3f + 0.7f * wGtr[k])
                val gtrM = gtrBase * (1f - c8 * wVoc[k]) + 0.02f
                val gtrS = gtrBase + 0.02f
                val bassS = bass * 0.5f

                val drums = kick * g[Stems.KICK] + snare * g[Stems.SNARE] + hat * g[Stems.CYMBALS]
                val drumSum = kick + snare + hat
                gm = (drums + bass * g[Stems.BASS] + vocM * g[Stems.VOCAL] + gtrM * g[Stems.GUITAR]) /
                    (drumSum + bass + vocM + gtrM)
                gs = (drums + bassS * g[Stems.BASS] + gtrS * g[Stems.GUITAR]) / (drumSum + bassS + gtrS)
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

    private fun at(i: Int): Float = if (i in 0 until B) hc[i] else 0f

    /** Zbrajanje harmonika (harmonic summation): pronađe ton basa i njegove više harmonike. */
    private fun bassComb() {
        comb.fill(0f)
        var best = -1f; var bestF = 0f; var bestSal = 0f
        for (f0 in bCands) {
            var sal = 0f; var mx = 0f; var first = 0f
            for (hn in 0 until NB) {
                val idx = Math.round(f0 * (hn + 1) / binW)
                if (idx >= B) break
                val v = maxOf(at(idx), at(idx + 1), at(idx - 1))
                if (hn == 0) first = v
                if (v > mx) mx = v
                sal += v * hWts[hn]
            }
            val score = sal * (0.3f + 0.7f * minOf(1f, first / (mx + 1e-9f)))
            if (score > best) { best = score; bestF = f0; bestSal = score }
        }
        val lo = (35f / binW).toInt(); val hi = minOf(B, (200f * NB / binW).toInt())
        var e = 0f
        for (k in lo until hi) e += hc[k] * hc[k]
        var w2 = 0f
        for (x in hWts) w2 += x * x
        val conf = bestSal / (sqrt(e) * sqrt(w2) + 1e-9f)
        if (conf <= 0.3f || bestF <= 0f) return
        val strength = minOf(1f, (conf - 0.3f) / 0.2f)
        for (hn in 1..NBM) {
            val centre = hn * bestF
            if (centre > (B - 1) * binW) break
            val wdt = 1.2f * binW * (1f + 0.02f * hn)
            val k0 = maxOf(0, ((centre - wdt) / binW).toInt())
            val k1 = minOf(B - 1, ((centre + wdt) / binW).toInt() + 1)
            for (k in k0..k1) {
                val m = (1f - Math.abs(k * binW - centre) / wdt).coerceIn(0f, 1f) * strength
                if (m > comb[k]) comb[k] = m
            }
        }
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
        files.values.forEach { try { it.close() } catch (_: Exception) {} }
        files.clear()
    }
}
