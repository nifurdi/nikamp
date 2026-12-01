package hr.mojplayer

import android.content.Context
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.common.util.UnstableApi
import java.nio.ByteBuffer
import kotlin.math.abs
import kotlin.math.exp

/** Koji su dijelovi pjesme uključeni. Mijenja se iz izbornika Instrumenti, odmah se čuje. */
object Stems {
    @Volatile var vocal = true
    @Volatile var guitar = true
    @Volatile var bass = true
    @Volatile var drums = true

    val allOn get() = vocal && guitar && bass && drums

    fun set(v: Boolean, g: Boolean, b: Boolean, d: Boolean) {
        vocal = v; guitar = g; bass = b; drums = d
    }

    fun load(ctx: Context) {
        val p = ctx.getSharedPreferences("stems", Context.MODE_PRIVATE)
        set(p.getBoolean("v", true), p.getBoolean("g", true), p.getBoolean("b", true), p.getBoolean("d", true))
    }

    fun save(ctx: Context) {
        ctx.getSharedPreferences("stems", Context.MODE_PRIVATE).edit()
            .putBoolean("v", vocal).putBoolean("g", guitar).putBoolean("b", bass).putBoolean("d", drums).apply()
    }
}

/**
 * Brzo razdvajanje instrumenata u stvarnom vremenu.
 *
 * Pjesma se dijeli na sredinu (ono što je u oba kanala: vokal, bas, bubanj) i strane
 * (gitare i ostali instrumenti razmješteni lijevo/desno), zatim na niske, srednje i visoke
 * frekvencije, i na udarce (brzi skokovi glasnoće = bubnjevi) i trajni ton.
 * Svaki komadić pripada točno jednoj skupini, pa kad je sve uključeno pjesma zvuči kao original.
 */
@OptIn(UnstableApi::class)
class StemProcessor : BaseAudioProcessor() {

    private class Biquad {
        var b0 = 0f; var b1 = 0f; var b2 = 0f; var a1 = 0f; var a2 = 0f
        var z1 = 0f; var z2 = 0f
        fun lowpass(fc: Float, sr: Float) {
            val w = (2.0 * Math.PI * fc / sr)
            val cosw = kotlin.math.cos(w)
            val alpha = kotlin.math.sin(w) / (2.0 * 0.7071)
            val a0 = 1.0 + alpha
            b0 = ((1.0 - cosw) / 2.0 / a0).toFloat()
            b1 = ((1.0 - cosw) / a0).toFloat()
            b2 = b0
            a1 = (-2.0 * cosw / a0).toFloat()
            a2 = ((1.0 - alpha) / a0).toFloat()
        }
        fun run(x: Float): Float {
            val y = b0 * x + z1
            z1 = b1 * x - a1 * y + z2
            z2 = b2 * x - a2 * y
            return y
        }
        fun clear() { z1 = 0f; z2 = 0f }
    }

    /** Odvaja udarac (transijent) od trajnog tona pomoću brze i spore ovojnice. */
    private class Split {
        var fast = 0f; var slow = 0f
        fun drumShare(x: Float, fa: Float, fr: Float, sa: Float, sr: Float): Float {
            val a = abs(x)
            fast += (if (a > fast) fa else fr) * (a - fast)
            slow += (if (a > slow) sa else sr) * (a - slow)
            val t = (fast - slow) / (fast + 1e-6f) * 2.5f
            return if (t < 0f) 0f else if (t > 1f) 1f else t
        }
        fun clear() { fast = 0f; slow = 0f }
    }

    private var channels = 2
    private val lpLowM = Biquad(); private val lpHighM = Biquad()
    private val lpLowS = Biquad(); private val lpHighS = Biquad()
    private val splits = Array(6) { Split() }
    private var fa = 0f; private var fr = 0f; private var sa = 0f; private var sr = 0f
    // trenutne glasnoće skupina (glatko prate odabir, bez pucketanja)
    private var gV = 1f; private var gG = 1f; private var gB = 1f; private var gD = 1f
    private var smooth = 0.001f

    override fun onConfigure(inputAudioFormat: AudioProcessor.AudioFormat): AudioProcessor.AudioFormat {
        if (inputAudioFormat.encoding != C.ENCODING_PCM_16BIT) {
            throw AudioProcessor.UnhandledAudioFormatException(inputAudioFormat)
        }
        channels = inputAudioFormat.channelCount
        val rate = inputAudioFormat.sampleRate.toFloat()
        lpLowM.lowpass(160f, rate); lpLowS.lowpass(160f, rate)
        lpHighM.lowpass(5000f, rate); lpHighS.lowpass(5000f, rate)
        fun coef(seconds: Double) = (1.0 - exp(-1.0 / (seconds * rate))).toFloat()
        fa = coef(0.0005); fr = coef(0.015); sa = coef(0.040); sr = coef(0.200)
        smooth = coef(0.03)
        return inputAudioFormat
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        val pos = inputBuffer.position()
        val limit = inputBuffer.limit()
        val size = limit - pos
        if (size == 0) return
        val out = replaceOutputBuffer(size)

        val tV = if (Stems.vocal) 1f else 0f
        val tG = if (Stems.guitar) 1f else 0f
        val tB = if (Stems.bass) 1f else 0f
        val tD = if (Stems.drums) 1f else 0f
        val bypass = (channels > 2) ||
            (tV == 1f && tG == 1f && tB == 1f && tD == 1f && gV > 0.999f && gG > 0.999f && gB > 0.999f && gD > 0.999f)

        if (bypass) {
            out.put(inputBuffer)
            out.flip()
            return
        }

        val frameBytes = 2 * channels
        var i = pos
        while (i + frameBytes <= limit) {
            gV += (tV - gV) * smooth; gG += (tG - gG) * smooth
            gB += (tB - gB) * smooth; gD += (tD - gD) * smooth

            val l: Float
            val r: Float
            if (channels == 2) {
                l = inputBuffer.getShort(i).toFloat()
                r = inputBuffer.getShort(i + 2).toFloat()
            } else {
                l = inputBuffer.getShort(i).toFloat(); r = l
            }
            val m = (l + r) * 0.5f
            val s = (l - r) * 0.5f

            // frekvencijski pojasevi (zbroj = original)
            val mLow = lpLowM.run(m); val mRest = m - mLow
            val mMid = lpHighM.run(mRest); val mHigh = mRest - mMid
            val sLow = lpLowS.run(s); val sRest = s - sLow
            val sMid = lpHighS.run(sRest); val sHigh = sRest - sMid

            // udarci (bubnjevi) naspram trajnog tona, po pojasu
            val dML = splits[0].drumShare(mLow, fa, fr, sa, sr)
            val dMM = splits[1].drumShare(mMid, fa, fr, sa, sr)
            val dSL = splits[2].drumShare(sLow, fa, fr, sa, sr)
            val dSM = splits[3].drumShare(sMid, fa, fr, sa, sr)

            // bas = trajni niski ton; vokal = trajna sredina u centru;
            // gitara i ostalo = trajna sredina sa strana; bubnjevi = udarci + visoki tonovi (činele)
            val mOut = mLow * (dML * gD + (1f - dML) * gB) +
                mMid * (dMM * gD + (1f - dMM) * gV) +
                mHigh * gD
            val sOut = sLow * (dSL * gD + (1f - dSL) * gB) +
                sMid * (dSM * gD + (1f - dSM) * gG) +
                sHigh * gD

            val lo = mOut + sOut
            val ro = mOut - sOut
            if (channels == 2) {
                out.putShort(clip(lo)); out.putShort(clip(ro))
            } else {
                out.putShort(clip(lo))
            }
            i += frameBytes
        }
        inputBuffer.position(limit)
        out.flip()
    }

    private fun clip(v: Float): Short {
        val x = if (v > 32767f) 32767f else if (v < -32768f) -32768f else v
        return x.toInt().toShort()
    }

    override fun onFlush() {
        lpLowM.clear(); lpHighM.clear(); lpLowS.clear(); lpHighS.clear()
        splits.forEach { it.clear() }
    }

    override fun onReset() {
        onFlush()
        gV = 1f; gG = 1f; gB = 1f; gD = 1f
    }
}
