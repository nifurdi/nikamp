package hr.mojplayer

import android.content.Context
import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.TransferListener
import java.io.IOException
import java.io.RandomAccessFile

/** Adresa razdvojene pjesme: stems://x?id=<id pjesme> */
fun stemsUri(trackId: String): Uri = Uri.Builder().scheme("stems").authority("x").appendQueryParameter("id", trackId).build()

/**
 * Pjesmu razdvojenu AI-jem pušta kao WAV koji se miješa u hodu od uključenih dijelova.
 */
@OptIn(UnstableApi::class)
class StemsDataSource(private val ctx: Context) : BaseDataSource(false) {
    private var raf: RandomAccessFile? = null
    private var uri: Uri? = null
    private var pos = 0L
    private var remaining = 0L
    private var frames = 0L
    private val header = ByteArray(44)
    private var opened = false
    private var stemBuf = ByteArray(0)

    override fun open(dataSpec: DataSpec): Long {
        transferInitializing(dataSpec)
        uri = dataSpec.uri
        val id = dataSpec.uri.getQueryParameter("id") ?: throw IOException("Nema id")
        val f = Separator.stemsFile(ctx, id)
        if (!f.exists()) throw IOException("Razdvojena pjesma ne postoji")
        raf = RandomAccessFile(f, "r")
        frames = f.length() / Separator.FRAME_BYTES
        val dataLen = frames * 4
        writeHeader(dataLen)
        val total = 44 + dataLen
        pos = dataSpec.position
        if (pos > total) throw IOException("Pozicija izvan pjesme")
        remaining = if (dataSpec.length != C.LENGTH_UNSET.toLong()) dataSpec.length else total - pos
        opened = true
        transferStarted(dataSpec)
        return remaining
    }

    private fun writeHeader(dataLen: Long) {
        fun i32(o: Int, v: Long) { for (b in 0 until 4) header[o + b] = ((v shr (8 * b)) and 0xFF).toByte() }
        fun i16(o: Int, v: Int) { header[o] = (v and 0xFF).toByte(); header[o + 1] = ((v shr 8) and 0xFF).toByte() }
        "RIFF".toByteArray().copyInto(header, 0)
        i32(4, 36 + dataLen)
        "WAVE".toByteArray().copyInto(header, 8)
        "fmt ".toByteArray().copyInto(header, 12)
        i32(16, 16); i16(20, 1); i16(22, 2)
        i32(24, Separator.SR.toLong()); i32(28, Separator.SR * 4L)
        i16(32, 4); i16(34, 16)
        "data".toByteArray().copyInto(header, 36)
        i32(40, dataLen)
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        if (remaining == 0L) return C.RESULT_END_OF_INPUT
        val n = minOf(length.toLong(), remaining, 64L * 1024).toInt()
        val written: Int
        if (pos < 44) {
            written = minOf(n, (44 - pos).toInt())
            System.arraycopy(header, pos.toInt(), buffer, offset, written)
        } else {
            val d = pos - 44
            val startFrame = d / 4
            val inFrame = (d % 4).toInt()
            var count = ((inFrame + n + 3) / 4).toLong()
            count = minOf(count, frames - startFrame)
            if (count <= 0) return C.RESULT_END_OF_INPUT
            val bytes = (count * Separator.FRAME_BYTES).toInt()
            if (stemBuf.size < bytes) stemBuf = ByteArray(bytes)
            val r = raf!!
            r.seek(startFrame * Separator.FRAME_BYTES)
            r.readFully(stemBuf, 0, bytes)
            val g = FloatArray(AiStems.COUNT) { if (AiStems.on[it]) 1f else 0f }
            val mixed = ByteArray((count * 4).toInt())
            for (f in 0 until count.toInt()) {
                val base = f * Separator.FRAME_BYTES
                var l = 0f
                var rr = 0f
                for (s in 0 until AiStems.COUNT) {
                    if (g[s] == 0f) continue
                    val o = base + s * 4
                    l += ((stemBuf[o].toInt() and 0xFF) or (stemBuf[o + 1].toInt() shl 8)).toShort().toFloat()
                    rr += ((stemBuf[o + 2].toInt() and 0xFF) or (stemBuf[o + 3].toInt() shl 8)).toShort().toFloat()
                }
                val li = l.coerceIn(-32768f, 32767f).toInt()
                val ri = rr.coerceIn(-32768f, 32767f).toInt()
                mixed[f * 4] = (li and 0xFF).toByte(); mixed[f * 4 + 1] = ((li shr 8) and 0xFF).toByte()
                mixed[f * 4 + 2] = (ri and 0xFF).toByte(); mixed[f * 4 + 3] = ((ri shr 8) and 0xFF).toByte()
            }
            written = minOf(n, mixed.size - inFrame)
            System.arraycopy(mixed, inFrame, buffer, offset, written)
        }
        pos += written
        remaining -= written
        bytesTransferred(written)
        return written
    }

    override fun getUri(): Uri? = uri

    override fun close() {
        try { raf?.close() } catch (_: Exception) {}
        raf = null
        uri = null
        if (opened) { opened = false; transferEnded() }
    }
}

/** Razdvojene pjesme idu kroz StemsDataSource, sve ostalo normalno. */
@OptIn(UnstableApi::class)
class RoutingDataSource(private val ctx: Context) : DataSource {
    private val listeners = mutableListOf<TransferListener>()
    private var cur: DataSource? = null

    override fun addTransferListener(transferListener: TransferListener) {
        listeners.add(transferListener)
    }

    override fun open(dataSpec: DataSpec): Long {
        val ds: DataSource = if (dataSpec.uri.scheme == "stems") StemsDataSource(ctx) else DefaultDataSource(ctx, false)
        listeners.forEach { ds.addTransferListener(it) }
        cur = ds
        return ds.open(dataSpec)
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int = cur!!.read(buffer, offset, length)

    override fun getUri(): Uri? = cur?.uri

    override fun getResponseHeaders(): Map<String, List<String>> = cur?.responseHeaders ?: emptyMap()

    override fun close() {
        cur?.close()
        cur = null
    }

    class Factory(private val ctx: Context) : DataSource.Factory {
        override fun createDataSource(): DataSource = RoutingDataSource(ctx)
    }
}
