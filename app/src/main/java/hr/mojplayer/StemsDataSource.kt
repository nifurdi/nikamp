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

/** Adresa razdvojene pjesme: stems://x?id=<id pjesme>&v=<6|8> */
fun stemsUri(trackId: String, version: Int): Uri =
    Uri.Builder().scheme("stems").authority("x").appendQueryParameter("id", trackId).appendQueryParameter("v", version.toString()).build()

/** Oznaka u kanalu 0 po kojoj StemProcessor prepoznaje vremenski kod. */
const val STEM_MAGIC: Short = 0x4E4B

/**
 * Pjesmu razdvojenu AI-jem pušta kao WAV.
 * Novi format (v=8): 4 kanala s "vremenskim kodom" (oznaka, broj datoteke, redni broj uzorka).
 *   StemProcessor po tome čita svih 8 stereo dijelova iz datoteke i miješa ih prema postavkama,
 *   pa je promjena trenutna i nema ograničenja broja instrumenata.
 * Stari format (v=6): datoteka se pušta izravno kao 8 kanala.
 */
@OptIn(UnstableApi::class)
class StemsDataSource(private val ctx: Context) : BaseDataSource(false) {
    private var raf: RandomAccessFile? = null
    private var uri: Uri? = null
    private var pos = 0L
    private var remaining = 0L
    private val header = ByteArray(44)
    private var opened = false
    private var v8 = true
    private var token = 0
    private var frameBytes = 8

    override fun open(dataSpec: DataSpec): Long {
        transferInitializing(dataSpec)
        uri = dataSpec.uri
        val id = dataSpec.uri.getQueryParameter("id") ?: throw IOException("Nema id")
        v8 = dataSpec.uri.getQueryParameter("v") != "6"
        val f = if (v8) Separator.stemsFile8(ctx, id) else Separator.stemsFile(ctx, id)
        if (!f.exists()) throw IOException("Razdvojena pjesma ne postoji")
        val frames: Long
        if (v8) {
            frames = if (f.name.endsWith(".s8z")) StemReader(f).let { r -> r.frames.also { r.close() } } else f.length() / Separator.FRAME8
            token = AiTokens.register(f.absolutePath)
            frameBytes = 8
        } else {
            frames = f.length() / Separator.FRAME_BYTES
            raf = RandomAccessFile(f, "r")
            frameBytes = Separator.FRAME_BYTES
        }
        val dataLen = frames * frameBytes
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
        i32(16, 16); i16(20, 1); i16(22, frameBytes / 2)
        i32(24, Separator.SR.toLong()); i32(28, Separator.SR.toLong() * frameBytes)
        i16(32, frameBytes); i16(34, 16)
        "data".toByteArray().copyInto(header, 36)
        i32(40, dataLen)
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        if (remaining == 0L) return C.RESULT_END_OF_INPUT
        val n = minOf(length.toLong(), remaining).toInt()
        var written: Int
        if (pos < 44) {
            written = minOf(n, (44 - pos).toInt())
            System.arraycopy(header, pos.toInt(), buffer, offset, written)
        } else if (v8) {
            written = n
            for (i in 0 until n) {
                val d = pos - 44 + i
                val frame = d / 8
                val v = when ((d % 8 / 2).toInt()) {
                    0 -> STEM_MAGIC.toInt()
                    1 -> token
                    2 -> (frame shr 16).toInt()
                    else -> frame.toInt()
                }
                buffer[offset + i] = (if (d % 2 == 0L) v and 0xFF else (v shr 8) and 0xFF).toByte()
            }
        } else {
            val r = raf!!
            r.seek(pos - 44)
            written = r.read(buffer, offset, n)
            if (written <= 0) return C.RESULT_END_OF_INPUT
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
