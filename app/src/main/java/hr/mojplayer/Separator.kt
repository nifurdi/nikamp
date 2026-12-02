package hr.mojplayer

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.os.Build
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import kotlin.coroutines.coroutineContext

/** Dijelovi pjesme razdvojene AI-jem: uključenost i glasnoća (0–1,5). */
object AiStems {
    const val DRUMS = 0
    const val BASS = 1
    const val LEAD = 2
    const val BACK = 3
    const val GUITAR = 4
    const val KEYS = 5
    const val OTHER = 6
    const val CROWD = 7
    const val COUNT = 8

    val on = BooleanArray(COUNT) { true }
    val level = FloatArray(COUNT) { 1f }

    fun gain(i: Int) = if (on[i]) level[i] else 0f

    fun load(ctx: Context) {
        val p = ctx.getSharedPreferences("aistems8", Context.MODE_PRIVATE)
        for (i in 0 until COUNT) { on[i] = p.getBoolean("s$i", true); level[i] = p.getFloat("l$i", 1f) }
    }

    fun save(ctx: Context) {
        val e = ctx.getSharedPreferences("aistems8", Context.MODE_PRIVATE).edit()
        for (i in 0 until COUNT) { e.putBoolean("s$i", on[i]); e.putFloat("l$i", level[i]) }
        e.apply()
    }
}

/** Brojevi koji povezuju zvuk koji svira s datotekom razdvojenih dijelova. */
object AiTokens {
    private val byToken = java.util.concurrent.ConcurrentHashMap<Int, String>()
    private val byPath = java.util.concurrent.ConcurrentHashMap<String, Int>()
    private var next = 1
    @Synchronized fun register(path: String): Int = byPath.getOrPut(path) { val t = next++; byToken[t] = path; t }
    fun path(token: Int): String? = byToken[token]
}

/**
 * AI razdvajanje instrumenata (HT-Demucs, Meta, MIT licenca) na samom mobitelu.
 * Pjesma se razdvoji jednom na bubnjeve, bas, glavni i prateće vokale, gitaru, klavijature,
 * ostalo te publiku i šum, i spremi;
 * poslije se dijelovi pale i gase trenutno.
 */
object Separator {
    const val MODEL_URL = "https://github.com/nifurdi/nikamp/releases/download/model-8/htdemucs6_lite.onnx"
    const val MODEL_SIZE = 68_701_128L
    const val MODEL_STEMS = 6        // izlaz modela: bubnjevi, bas, ostalo, vokal, gitara, klavir
    const val CHANNELS = 8           // stari format (.s6): 8 kanala
    const val OUT_STEMS = 8          // novi format (.s8): 8 stereo dijelova
    const val FRAME8 = OUT_STEMS * 2 * 2
    const val SR = 44100
    const val SEG = 343_980
    const val FRAME_BYTES = CHANNELS * 2

    fun modelFile(ctx: Context) = File(File(ctx.filesDir, "models").apply { mkdirs() }, "htdemucs6_lite.onnx")
    fun hasModel(ctx: Context) = modelFile(ctx).length() == MODEL_SIZE

    /** Briše stare modele i pjesme razdvojene starim modelom (drugačiji raspored, bez gitare). */
    fun cleanupOld(ctx: Context) {
        val m = File(ctx.filesDir, "models")
        File(m, "htdemucs_small.onnx").delete()
        File(m, "htdemucs_lite.onnx").delete()
        File(ctx.filesDir, "stems").listFiles { f -> f.name.endsWith(".pcm") }?.forEach { it.delete() }
    }

    /**
     * DFT tablice (sin/cos s Hannovim prozorom) koje model treba.
     * Računaju se ovdje, štedljivo, umjesto da su u modelu ili da ih model gradi pri učitavanju.
     */
    private fun dftTables(): Map<String, FloatBuffer> {
        val n = 4096
        val r = n / 2 + 1
        val cosT = FloatArray(n) { Math.cos(2.0 * Math.PI * it / n).toFloat() }
        val sinT = FloatArray(n) { Math.sin(2.0 * Math.PI * it / n).toFloat() }
        val hann = FloatArray(n) { (0.5 - 0.5 * Math.cos(2.0 * Math.PI * it / n)).toFloat() }
        fun buf() = ByteBuffer.allocateDirect(r * n * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
        val sc = buf(); val ss = buf(); val ic = buf(); val iss = buf()
        for (k in 0 until r) {
            val edge = if (k == 0 || k == r - 1) 1f else 2f
            for (t in 0 until n) {
                val m = (k * t) % n
                val c = hann[t] * cosT[m] / 64f
                val sn = hann[t] * sinT[m] / 64f
                sc.put(c); ss.put(-sn); ic.put(c * edge); iss.put(-sn * edge)
            }
        }
        listOf(sc, ss, ic, iss).forEach { it.rewind() }
        return mapOf("stft_cos" to sc, "stft_sin" to ss, "istft_cos" to ic, "istft_sin" to iss)
    }
    private fun stemsDir(ctx: Context) = File(ctx.filesDir, "stems").apply { mkdirs() }
    private fun safe(id: String) = Integer.toHexString(id.hashCode()) + "_" + id.length
    fun stemsFile(ctx: Context, trackId: String) = File(stemsDir(ctx), safe(trackId) + ".s6")
    /** Sažeta datoteka 8 dijelova (.s8z); ako ne postoji, nesažeta iz v16 (.s8). */
    fun stemsFile8(ctx: Context, trackId: String): File {
        val z = File(stemsDir(ctx), safe(trackId) + ".s8z")
        val raw = File(stemsDir(ctx), safe(trackId) + ".s8")
        return if (!z.exists() && raw.exists()) raw else z
    }
    /** 8 = novi format, 6 = stari (bez pratećih vokala, klavijatura i publike), 0 = nije razdvojena */
    fun version(ctx: Context, trackId: String) = when {
        stemsFile8(ctx, trackId).exists() -> 8
        stemsFile(ctx, trackId).exists() -> 6
        else -> 0
    }
    fun hasStems(ctx: Context, trackId: String) = version(ctx, trackId) != 0
    fun deleteStems(ctx: Context, trackId: String) {
        stemsFile(ctx, trackId).delete()
        File(stemsDir(ctx), safe(trackId) + ".s8").delete()
        File(stemsDir(ctx), safe(trackId) + ".s8z").delete()
    }

    /** Briše najstarije razdvojene pjesme ako zauzimaju više od ~1,5 GB. */
    fun trimCache(ctx: Context, keepId: String?) {
        val keep = keepId?.let { stemsFile8(ctx, it).name }
        val files = stemsDir(ctx).listFiles { f -> f.name.endsWith(".s6") || f.name.endsWith(".s8") || f.name.endsWith(".s8z") }?.sortedBy { it.lastModified() } ?: return
        var total = files.sumOf { it.length() }
        for (f in files) {
            if (total <= 2_000_000_000L) break
            if (f.name == keep) continue
            total -= f.length(); f.delete()
        }
    }

    suspend fun downloadModel(ctx: Context, onProgress: (Int) -> Unit) = withContext(Dispatchers.IO) {
        val f = modelFile(ctx)
        val tmp = File(f.parentFile, f.name + ".part")
        var url = URL(MODEL_URL)
        var c = url.openConnection() as HttpURLConnection
        for (i in 0 until 6) {
            c.connectTimeout = 15000
            c.readTimeout = 60000
            c.instanceFollowRedirects = false
            c.setRequestProperty("User-Agent", "nikamp")
            if (c.responseCode in 300..399) {
                val loc = c.getHeaderField("Location") ?: break
                c.disconnect()
                url = URL(url, loc)
                c = url.openConnection() as HttpURLConnection
            } else break
        }
        try {
            if (c.responseCode !in 200..299) throw IOException("HTTP ${c.responseCode}")
            c.inputStream.use { inp ->
                tmp.outputStream().use { out ->
                    val buf = ByteArray(256 * 1024)
                    var done = 0L
                    var last = -1
                    while (true) {
                        coroutineContext.ensureActive()
                        val n = inp.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                        done += n
                        val p = (done * 100 / MODEL_SIZE).toInt().coerceAtMost(100)
                        if (p != last) { last = p; onProgress(p) }
                    }
                }
            }
            if (tmp.length() != MODEL_SIZE) throw IOException("Model nije cijeli skinut")
            if (!tmp.renameTo(f)) throw IOException("Spremanje modela nije uspjelo")
        } finally {
            c.disconnect()
            tmp.delete()
        }
    }

    /** Oznaka da razdvajanje traje: ako ostane nakon pada, sljedeći put se radi štedljivije. */
    fun busyFlag(ctx: Context) = File(ctx.filesDir, "separating.flag")

    /**
     * Razdvaja pjesmu i sprema dijelove.
     * onProgress(opis, postotak, preostalo sekundi ili -1). safe = manje memorije (1 dretva).
     */
    suspend fun separate(ctx: Context, track: Track, safe: Boolean, onProgress: (String, Int, Int) -> Unit) = withContext(Dispatchers.Default) {
        onProgress("Čitam pjesmu", 0, -1)
        val pcm = decode(track.file) { p -> onProgress("Čitam pjesmu", p, -1) }   // stereo, 44,1 kHz
        val total = pcm.size / 2
        if (total == 0) throw IOException("Pjesma je prazna")
        coroutineContext.ensureActive()

        onProgress("Učitavam AI model", 0, -1)
        val env = OrtEnvironment.getEnvironment()
        val opts = OrtSession.SessionOptions()
        // bez optimizacije grafa: optimizacija pri učitavanju kratko traži nekoliko GB memorije
        opts.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.NO_OPT)
        // bez predmemorije memorije: manji vrh potrošnje RAM-a
        opts.setCPUArenaAllocator(false)
        opts.setMemoryPatternOptimization(false)
        opts.setIntraOpNumThreads(if (safe) 1 else Runtime.getRuntime().availableProcessors().coerceIn(1, 4))
        busyFlag(ctx).writeText(track.id)
        val outFile = File(stemsDir(ctx), safe(track.id) + ".s8z")
        val part = File(outFile.parentFile, outFile.name + ".part")
        val tableShape = longArrayOf(2049, 1, 4096)
        val tables = dftTables().mapValues { (_, b) -> OnnxTensor.createTensor(env, b, tableShape) }
        try {
            env.createSession(modelFile(ctx).absolutePath, opts).use { session ->
                val overlap = SEG / 10     // manje preklapanje = manje dijelova = brže
                val stride = SEG - overlap
                val nChunks = maxOf(1, (total + stride - 1) / stride)
                val window = FloatArray(SEG) { 1f }
                for (i in 0 until overlap) {
                    val v = i.toFloat() / (overlap - 1)
                    window[i] = v
                    window[SEG - 1 - i] = v
                }
                val acc = Array(OUT_STEMS * 2) { FloatArray(SEG) }
                val dsp = StemDsp()
                val ys = Array(MODEL_STEMS * 2) { FloatArray(SEG) }
                val tmp = Array(8) { FloatArray(SEG) }
                val wsum = FloatArray(SEG)
                val input = FloatArray(2 * SEG)
                val shape = longArrayOf(1, 2, SEG.toLong())
                val one = ShortArray(OUT_STEMS * 2)

                val t0 = System.currentTimeMillis()
                val writer = StemWriter(part, OUT_STEMS * 2)
                try {
                    for (i in 0 until nChunks) {
                        coroutineContext.ensureActive()
                        val eta = if (i == 0) -1 else ((System.currentTimeMillis() - t0) / i * (nChunks - i) / 1000).toInt()
                        onProgress("Razdvajam", i * 100 / nChunks, eta)
                        val start = i * stride
                        val end = minOf(start + SEG, total)
                        val clen = end - start
                        for (t in 0 until SEG) {
                            if (t < clen) {
                                input[t] = pcm[2 * (start + t)] / 32768f
                                input[SEG + t] = pcm[2 * (start + t) + 1] / 32768f
                            } else {
                                input[t] = 0f; input[SEG + t] = 0f
                            }
                        }
                        OnnxTensor.createTensor(env, FloatBuffer.wrap(input), shape).use { x ->
                            session.run(tables + ("mix" to x)).use { res ->
                                val y = (res.get(0) as OnnxTensor).floatBuffer   // [1, 6, 2, SEG]
                                for (sc in 0 until MODEL_STEMS * 2) {
                                    y.position(sc * SEG)
                                    y.get(ys[sc], 0, SEG)
                                }
                            }
                        }
                        // model: 0 bubnjevi, 1 bas, 2 ostalo, 3 vokal, 4 gitara, 5 klavir (×2 kanala)
                        // vokal -> glavni + prateći; ostalo -> instrumenti + publika
                        // drugi dio = ulaz minus prvi (maske su komplementarne), pa treba samo jedan povratak u zvuk
                        val sv = dsp.stft(ys[6], ys[7], clen)
                        dsp.istft(sv, dsp.leadMask(sv), false, tmp[0], tmp[1], clen)
                        for (t in 0 until clen) { tmp[2][t] = ys[6][t] - tmp[0][t]; tmp[3][t] = ys[7][t] - tmp[1][t] }
                        val so = dsp.stft(ys[4], ys[5], clen)
                        dsp.istft(so, dsp.crowdMask(so), false, tmp[6], tmp[7], clen)
                        for (t in 0 until clen) { tmp[4][t] = ys[4][t] - tmp[6][t]; tmp[5][t] = ys[5][t] - tmp[7][t] }
                        // izlaz: bubnjevi, bas, glavni vokal, prateći, gitara, klavijature, ostalo, publika
                        val src = arrayOf(ys[0], ys[1], ys[2], ys[3], tmp[0], tmp[1], tmp[2], tmp[3],
                            ys[8], ys[9], ys[10], ys[11], tmp[4], tmp[5], tmp[6], tmp[7])
                        for (sc in 0 until OUT_STEMS * 2) {
                            val a = acc[sc]; val x = src[sc]
                            for (t in 0 until clen) a[t] += x[t] * window[t]
                        }
                        for (t in 0 until clen) wsum[t] += window[t]
                        // dio [0, fin) više neće dobiti doprinose: zapiši ga
                        val fin = if (i == nChunks - 1) clen else minOf(stride, clen)
                        for (t in 0 until fin) {
                            val k = 32767f / (if (wsum[t] > 1e-8f) wsum[t] else 1e-8f)
                            for (sc in 0 until OUT_STEMS * 2) one[sc] = pcm16(acc[sc][t] * k)
                            writer.put(one)
                        }
                        for (a in acc) {
                            System.arraycopy(a, stride, a, 0, SEG - stride)
                            java.util.Arrays.fill(a, SEG - stride, SEG, 0f)
                        }
                        System.arraycopy(wsum, stride, wsum, 0, SEG - stride)
                        java.util.Arrays.fill(wsum, SEG - stride, SEG, 0f)
                    }
                } finally {
                    writer.close()
                }
            }
            if (!part.renameTo(outFile)) throw IOException("Spremanje nije uspjelo")
            onProgress("Gotovo", 100, 0)
        } finally {
            part.delete()
            opts.close()
            tables.values.forEach { it.close() }
            busyFlag(ctx).delete()
        }
        trimCache(ctx, track.id)
    }

    private fun pcm16(v: Float): Short = (if (v > 32767f) 32767f else if (v < -32768f) -32768f else v).toInt().toShort()

    // ---------- dekodiranje pjesme u 16-bitni stereo na 44,1 kHz ----------

    private class Pcm(initial: Int) {
        var data = ShortArray(maxOf(initial, 1 shl 16))
        var size = 0
        fun add(l: Short, r: Short) {
            if (size + 2 > data.size) data = data.copyOf(data.size * 2)
            data[size++] = l; data[size++] = r
        }
    }

    private fun decode(path: String, onProgress: (Int) -> Unit): ShortArray {
        val ex = MediaExtractor()
        ex.setDataSource(path)
        var ti = -1
        var fmt: MediaFormat? = null
        for (i in 0 until ex.trackCount) {
            val f = ex.getTrackFormat(i)
            if (f.getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true) { ti = i; fmt = f; break }
        }
        if (ti < 0 || fmt == null) { ex.release(); throw IOException("Nema zvuka u datoteci") }
        ex.selectTrack(ti)
        val mime = fmt.getString(MediaFormat.KEY_MIME)!!
        var sr = fmt.getInteger(MediaFormat.KEY_SAMPLE_RATE)
        var chans = fmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
        val durUs = if (fmt.containsKey(MediaFormat.KEY_DURATION)) fmt.getLong(MediaFormat.KEY_DURATION) else 0L
        val pcm = Pcm(((durUs / 1_000_000.0) * sr * 2 * 1.02).toInt().coerceAtMost(120_000_000))
        var isFloat = false
        val codec = MediaCodec.createDecoderByType(mime)
        try {
            codec.configure(fmt, null, null, 0)
            codec.start()
            val info = MediaCodec.BufferInfo()
            var inDone = false
            var outDone = false
            var lastP = -1
            while (!outDone) {
                if (!inDone) {
                    val ii = codec.dequeueInputBuffer(10_000)
                    if (ii >= 0) {
                        val buf = codec.getInputBuffer(ii)!!
                        val n = ex.readSampleData(buf, 0)
                        if (n < 0) {
                            codec.queueInputBuffer(ii, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inDone = true
                        } else {
                            val st = ex.sampleTime
                            codec.queueInputBuffer(ii, 0, n, st, 0)
                            ex.advance()
                            if (durUs > 0) {
                                val p = (st * 100 / durUs).toInt().coerceIn(0, 100)
                                if (p != lastP) { lastP = p; onProgress(p) }
                            }
                        }
                    }
                }
                val oi = codec.dequeueOutputBuffer(info, 10_000)
                if (oi >= 0) {
                    val ob = codec.getOutputBuffer(oi)!!
                    ob.position(info.offset)
                    ob.limit(info.offset + info.size)
                    ob.order(ByteOrder.nativeOrder())
                    if (isFloat) {
                        val fb = ob.asFloatBuffer()
                        val frames = fb.remaining() / chans
                        for (f in 0 until frames) {
                            val l = fb.get(f * chans)
                            val r = if (chans > 1) fb.get(f * chans + 1) else l
                            pcm.add((l.coerceIn(-1f, 1f) * 32767f).toInt().toShort(), (r.coerceIn(-1f, 1f) * 32767f).toInt().toShort())
                        }
                    } else {
                        val sb = ob.asShortBuffer()
                        val frames = sb.remaining() / chans
                        for (f in 0 until frames) {
                            val l = sb.get(f * chans)
                            val r = if (chans > 1) sb.get(f * chans + 1) else l
                            pcm.add(l, r)
                        }
                    }
                    codec.releaseOutputBuffer(oi, false)
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) outDone = true
                } else if (oi == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    val of = codec.outputFormat
                    sr = of.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                    chans = of.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                    isFloat = Build.VERSION.SDK_INT >= 24 && of.containsKey(MediaFormat.KEY_PCM_ENCODING) &&
                        of.getInteger(MediaFormat.KEY_PCM_ENCODING) == AudioFormat.ENCODING_PCM_FLOAT
                }
            }
        } finally {
            try { codec.stop() } catch (_: Exception) {}
            codec.release()
            ex.release()
        }
        val raw = if (pcm.size == pcm.data.size) pcm.data else pcm.data.copyOf(pcm.size)
        return if (sr == SR) raw else resample(raw, sr)
    }

    private fun resample(x: ShortArray, sr: Int): ShortArray {
        val n = x.size / 2
        val m = (n.toLong() * SR / sr).toInt()
        val y = ShortArray(m * 2)
        val step = sr.toDouble() / SR
        for (i in 0 until m) {
            val pos = i * step
            val j = pos.toInt().coerceAtMost(n - 1)
            val j2 = (j + 1).coerceAtMost(n - 1)
            val fr = (pos - j).toFloat()
            y[2 * i] = (x[2 * j] * (1 - fr) + x[2 * j2] * fr).toInt().toShort()
            y[2 * i + 1] = (x[2 * j + 1] * (1 - fr) + x[2 * j2 + 1] * fr).toInt().toShort()
        }
        return y
    }
}
