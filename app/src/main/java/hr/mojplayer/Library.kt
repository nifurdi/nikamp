package hr.mojplayer

import android.content.Context
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.provider.OpenableColumns
import androidx.compose.runtime.mutableStateListOf
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.UUID

data class Track(
    val id: String,
    val title: String,
    val artist: String,
    val file: String,
    val durationMs: Long,
    val source: String,
    val license: String
)

data class Playlist(val id: String, val name: String, val ids: List<String>)

data class JamTrack(
    val id: String,
    val name: String,
    val artist: String,
    val duration: Int,
    val download: String,
    val license: String
)

/** Pretraga besplatne glazbe (Jamendo, Creative Commons). */
object Jamendo {
    suspend fun search(clientId: String, query: String): List<JamTrack> = withContext(Dispatchers.IO) {
        val enc = { s: String -> URLEncoder.encode(s, "UTF-8") }
        val url = URL(
            "https://api.jamendo.com/v3.0/tracks/?format=json&limit=40&audiodownload_allowed=true" +
                "&client_id=" + enc(clientId) + "&search=" + enc(query)
        )
        val c = url.openConnection() as HttpURLConnection
        c.connectTimeout = 15000
        c.readTimeout = 20000
        try {
            val body = (if (c.responseCode in 200..299) c.inputStream else c.errorStream)
                ?.bufferedReader()?.use { it.readText() } ?: throw IOException("Nema odgovora")
            val root = JSONObject(body)
            val head = root.optJSONObject("headers")
            if (head != null && head.optString("status") != "success") {
                throw IOException(head.optString("error_message").ifBlank { "Neispravan ključ" })
            }
            val arr = root.optJSONArray("results") ?: JSONArray()
            (0 until arr.length()).mapNotNull { i ->
                val o = arr.getJSONObject(i)
                val dl = o.optString("audiodownload")
                if (dl.isBlank() || !o.optBoolean("audiodownload_allowed", true)) null
                else JamTrack(
                    id = o.optString("id"),
                    name = o.optString("name"),
                    artist = o.optString("artist_name"),
                    duration = o.optInt("duration"),
                    download = dl,
                    license = o.optString("license_ccurl")
                )
            }
        } finally {
            c.disconnect()
        }
    }
}

/** Pjesme i playliste, spremljene u memoriju aplikacije na mobitelu. */
class Library(private val ctx: Context) {
    val tracks = mutableStateListOf<Track>()
    val playlists = mutableStateListOf<Playlist>()
    private val dir = File(ctx.filesDir, "music").apply { mkdirs() }
    private val dbFile = File(ctx.filesDir, "library.json")
    private val prefs = ctx.getSharedPreferences("settings", Context.MODE_PRIVATE)

    var clientId: String
        get() = prefs.getString("jamendo", "") ?: ""
        set(v) = prefs.edit().putString("jamendo", v.trim()).apply()

    init {
        load()
    }

    fun has(jamId: String) = tracks.any { it.id == "jam_$jamId" }

    private fun load() {
        try {
            if (!dbFile.exists()) return
            val root = JSONObject(dbFile.readText())
            val ta = root.optJSONArray("tracks") ?: JSONArray()
            for (i in 0 until ta.length()) {
                val o = ta.getJSONObject(i)
                val t = Track(
                    o.getString("id"), o.optString("title"), o.optString("artist"), o.getString("file"),
                    o.optLong("dur"), o.optString("src"), o.optString("lic")
                )
                if (File(t.file).exists()) tracks.add(t)
            }
            val known = tracks.map { it.id }.toSet()
            val la = root.optJSONArray("lists") ?: JSONArray()
            for (i in 0 until la.length()) {
                val o = la.getJSONObject(i)
                val ids = o.optJSONArray("ids") ?: JSONArray()
                playlists.add(
                    Playlist(o.getString("id"), o.optString("name"),
                        (0 until ids.length()).map { ids.getString(it) }.filter { it in known })
                )
            }
        } catch (_: Exception) {
        }
    }

    fun save() {
        try {
            val root = JSONObject()
            root.put("tracks", JSONArray().apply {
                tracks.forEach { t ->
                    put(JSONObject().put("id", t.id).put("title", t.title).put("artist", t.artist)
                        .put("file", t.file).put("dur", t.durationMs).put("src", t.source).put("lic", t.license))
                }
            })
            root.put("lists", JSONArray().apply {
                playlists.forEach { p -> put(JSONObject().put("id", p.id).put("name", p.name).put("ids", JSONArray(p.ids))) }
            })
            val tmp = File(ctx.filesDir, "library.tmp")
            tmp.writeText(root.toString())
            tmp.renameTo(dbFile)
        } catch (_: Exception) {
        }
    }

    /** Skida pjesmu s Jamenda u aplikaciju. */
    suspend fun download(t: JamTrack, onProgress: (Int) -> Unit) {
        val track = withContext(Dispatchers.IO) {
            val f = File(dir, "jam_${t.id}.mp3")
            val tmp = File(dir, "jam_${t.id}.part")
            val c = URL(t.download).openConnection() as HttpURLConnection
            c.connectTimeout = 15000
            c.readTimeout = 30000
            c.instanceFollowRedirects = true
            try {
                if (c.responseCode !in 200..299) throw IOException("HTTP ${c.responseCode}")
                val total = c.contentLengthLong
                c.inputStream.use { inp ->
                    tmp.outputStream().use { out ->
                        val buf = ByteArray(64 * 1024)
                        var done = 0L
                        var last = -1
                        while (true) {
                            val n = inp.read(buf)
                            if (n < 0) break
                            out.write(buf, 0, n)
                            done += n
                            if (total > 0) {
                                val p = (done * 100 / total).toInt()
                                if (p != last) { last = p; onProgress(p) }
                            }
                        }
                    }
                }
                if (!tmp.renameTo(f)) throw IOException("Spremanje nije uspjelo")
            } finally {
                c.disconnect()
                tmp.delete()
            }
            Track("jam_${t.id}", t.name, t.artist, f.absolutePath, t.duration * 1000L, "Jamendo", t.license)
        }
        tracks.removeAll { it.id == track.id }
        tracks.add(track)
        save()
    }

    /** Kopira pjesmu s mobitela (npr. iz Preuzimanja) u aplikaciju. */
    suspend fun import(uri: Uri): Boolean {
        val track = withContext(Dispatchers.IO) {
            try {
                val cr = ctx.contentResolver
                var name = "pjesma.mp3"
                cr.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                    if (c.moveToFirst()) name = c.getString(0) ?: name
                }
                val ext = name.substringAfterLast('.', "mp3").lowercase().take(5)
                val id = UUID.randomUUID().toString()
                val f = File(dir, "$id.$ext")
                val input = cr.openInputStream(uri) ?: return@withContext null
                input.use { inp -> f.outputStream().use { inp.copyTo(it) } }
                val base = name.substringBeforeLast('.').replace('_', ' ')
                val parts = base.split(" - ", limit = 2)
                var title = if (parts.size == 2) parts[1].trim() else base.trim()
                var artist = if (parts.size == 2) parts[0].trim() else "Nepoznat izvođač"
                var dur = 0L
                val r = MediaMetadataRetriever()
                try {
                    r.setDataSource(f.absolutePath)
                    r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_TITLE)?.takeIf { it.isNotBlank() }?.let { title = it }
                    r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ARTIST)?.takeIf { it.isNotBlank() }?.let { artist = it }
                    dur = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
                } catch (_: Exception) {
                    f.delete()
                    return@withContext null      // nije zvučna datoteka
                } finally {
                    try { r.release() } catch (_: Exception) {}
                }
                Track(id, title, artist, f.absolutePath, dur, "Mobitel", "")
            } catch (_: Exception) {
                null
            }
        } ?: return false
        tracks.add(track)
        save()
        return true
    }

    fun delete(t: Track) {
        File(t.file).delete()
        tracks.removeAll { it.id == t.id }
        for (i in playlists.indices) {
            val p = playlists[i]
            if (t.id in p.ids) playlists[i] = p.copy(ids = p.ids.filter { it != t.id })
        }
        save()
    }

    fun createPlaylist(name: String): String {
        val p = Playlist(UUID.randomUUID().toString(), name, emptyList())
        playlists.add(p)
        save()
        return p.id
    }

    fun deletePlaylist(id: String) {
        playlists.removeAll { it.id == id }
        save()
    }

    private fun edit(id: String, f: (List<String>) -> List<String>) {
        val i = playlists.indexOfFirst { it.id == id }
        if (i < 0) return
        playlists[i] = playlists[i].copy(ids = f(playlists[i].ids))
        save()
    }

    fun addTo(id: String, trackId: String) = edit(id) { it + trackId }
    fun removeAt(id: String, index: Int) = edit(id) { l -> l.filterIndexed { i, _ -> i != index } }
    fun move(id: String, index: Int, dir: Int) = edit(id) { l ->
        val j = index + dir
        if (index !in l.indices || j !in l.indices) l
        else l.toMutableList().also { m -> val x = m[index]; m[index] = m[j]; m[j] = x }
    }
}
