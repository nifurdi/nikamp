package hr.mojplayer

import android.content.Context
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.provider.OpenableColumns
import androidx.compose.runtime.mutableStateListOf
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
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

/** Jedno izdanje (album, koncert) ili skupina pjesama iz jednog izvora. */
data class IaItem(val id: String, val title: String, val creator: String)

/** Jedna pjesma za skidanje. src: "ia" (Internet Archive), "cc" (ccMixter), "wc" (Wikimedia Commons). */
data class IaFile(
    val itemId: String,
    val name: String,
    val title: String,
    val artist: String,
    val durationSec: Int,
    val url: String,
    val src: String = "ia",
    val referer: String? = null
) {
    val key: String get() = "$src:$itemId/$name"
    val ext: String get() = name.substringAfterLast('.', "mp3").lowercase().take(5).ifBlank { "mp3" }
}

/**
 * Pretraga besplatne glazbe na Internet Archiveu (archive.org), bez ikakvog ključa.
 * Traži samo glazbu pod Creative Commons licencom, netlabel izdanja i dopuštene snimke koncerata.
 */
object FreeMusic {
    private const val UA = "nikamp/1.0 (Android music player)"

    private fun get(url: String): String {
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = 15000
        c.readTimeout = 25000
        c.setRequestProperty("User-Agent", UA)
        try {
            if (c.responseCode !in 200..299) throw IOException("HTTP ${c.responseCode}")
            return c.inputStream.bufferedReader().use { it.readText() }
        } finally {
            c.disconnect()
        }
    }

    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")

    private fun str(v: Any?): String = when (v) {
        is JSONArray -> if (v.length() > 0) v.optString(0) else ""
        null, JSONObject.NULL -> ""
        else -> v.toString()
    }

    suspend fun search(query: String): List<IaItem> = withContext(Dispatchers.IO) {
        val clean = query.replace(Regex("[^\\p{L}\\p{N} ]"), " ").trim().replace(Regex("\\s+"), " ")
        if (clean.isEmpty()) return@withContext emptyList()
        val base = "($clean) AND mediatype:(audio) AND " +
            "(licenseurl:(*creativecommons*) OR collection:(netlabels) OR collection:(etree) OR collection:(opensource_audio))"
        val strict = "$base AND (format:(MP3) OR format:(\"VBR MP3\")) AND -access-restricted-item:(true)"
        // prvo stroža pretraga (samo izdanja s MP3 datotekama); ako ne uspije, obična
        val strictResult = try { query(strict) } catch (_: Exception) { emptyList() }
        if (strictResult.isNotEmpty()) strictResult else query(base)
    }

    private fun query(q: String): List<IaItem> {
        val url = "https://archive.org/advancedsearch.php?q=" + enc(q) +
            "&fl%5B%5D=identifier&fl%5B%5D=title&fl%5B%5D=creator&rows=20&output=json"
        val docs = JSONObject(get(url)).optJSONObject("response")?.optJSONArray("docs") ?: JSONArray()
        return (0 until docs.length()).map { i ->
            val o = docs.getJSONObject(i)
            IaItem(o.optString("identifier"), str(o.opt("title")).ifBlank { o.optString("identifier") }, str(o.opt("creator")))
        }.filter { it.id.isNotBlank() }
    }

    private fun cleanHtml(s: String) = s.replace(Regex("<[^>]*>"), "").replace("&amp;", "&").replace("&#039;", "'").replace("&quot;", "\"").trim()

    /** ccMixter: pjesme pod Creative Commons licencom. Sve pjesme u jednoj skupini. */
    private fun ccMixter(query: String): List<IaFile> {
        val url = "https://ccmixter.org/api/query?f=json&limit=25&search_type=any&search=" + enc(query)
        val arr = JSONArray(get(url))
        val out = ArrayList<IaFile>()
        for (i in 0 until arr.length()) {
            val o = arr.getJSONObject(i)
            val files = o.optJSONArray("files") ?: continue
            var pick: JSONObject? = null
            for (j in 0 until files.length()) {
                val f = files.getJSONObject(j)
                val ext = f.optJSONObject("file_format_info")?.optString("default-ext") ?: ""
                if (ext == "mp3") { pick = f; break }
                if (pick == null && (ext == "ogg" || ext == "flac")) pick = f
            }
            val f = pick ?: continue
            val dl = f.optString("download_url")
            if (!dl.startsWith("http")) continue
            out.add(
                IaFile(
                    itemId = "cc", name = o.optString("upload_id") + "/" + f.optString("file_name"),
                    title = o.optString("upload_name"),
                    artist = o.optString("user_real_name").ifBlank { o.optString("user_name") },
                    durationSec = parseLen(f.optJSONObject("file_format_info")?.optString("ps") ?: ""),
                    url = dl, src = "cc", referer = o.optString("file_page_url").ifBlank { null }
                )
            )
        }
        return out
    }

    /** Wikimedia Commons: glazba u javnom vlasništvu i pod slobodnim licencama. */
    private fun commons(query: String): List<IaFile> {
        val url = "https://commons.wikimedia.org/w/api.php?action=query&format=json&generator=search" +
            "&gsrnamespace=6&gsrlimit=25&prop=imageinfo&iiprop=url%7Cmime%7Csize%7Cextmetadata" +
            "&iiextmetadatafilter=Artist%7CObjectName&gsrsearch=" + enc("filetype:audio $query")
        val pages = JSONObject(get(url)).optJSONObject("query")?.optJSONObject("pages") ?: return emptyList()
        val out = ArrayList<IaFile>()
        for (key in pages.keys()) {
            val pg = pages.getJSONObject(key)
            val info = pg.optJSONArray("imageinfo")?.optJSONObject(0) ?: continue
            val mime = info.optString("mime")
            if (!(mime.startsWith("audio/") || mime == "application/ogg")) continue
            if (info.optLong("size") > 80_000_000L) continue
            val meta = info.optJSONObject("extmetadata")
            val fileName = pg.optString("title").removePrefix("File:")
            val title = cleanHtml(meta?.optJSONObject("ObjectName")?.optString("value") ?: "").ifBlank { fileName.substringBeforeLast('.') }
            out.add(
                IaFile(
                    itemId = "wc", name = pg.optString("pageid") + "/" + fileName,
                    title = title,
                    artist = cleanHtml(meta?.optJSONObject("Artist")?.optString("value") ?: "").ifBlank { "Wikimedia Commons" }.take(80),
                    durationSec = info.optDouble("duration", 0.0).toInt(),
                    url = info.optString("url").substringBefore("?"), src = "wc"
                )
            )
        }
        return out
    }

    /** Traži i odmah provjerava: vraća samo izdanja koja stvarno imaju pjesme za skidanje. */
    suspend fun searchAvailable(query: String, onProgress: (Int) -> Unit): List<Pair<IaItem, List<IaFile>>> = coroutineScope {
        val clean = query.trim()
        val cc = async(Dispatchers.IO) { try { ccMixter(clean) } catch (_: Exception) { emptyList() } }
        val wc = async(Dispatchers.IO) { try { commons(clean) } catch (_: Exception) { emptyList() } }
        val ia = async { iaAvailable(query, onProgress) }
        val groups = ArrayList<Pair<IaItem, List<IaFile>>>()
        cc.await().let { if (it.isNotEmpty()) groups.add(IaItem("cc:$clean", "ccMixter: $clean", "Creative Commons glazba") to it) }
        wc.await().let { if (it.isNotEmpty()) groups.add(IaItem("wc:$clean", "Wikimedia Commons: $clean", "Javno vlasništvo i slobodne licence") to it) }
        groups + ia.await()
    }

    private suspend fun iaAvailable(query: String, onProgress: (Int) -> Unit): List<Pair<IaItem, List<IaFile>>> = coroutineScope {
        val items = try { search(query) } catch (_: Exception) { emptyList() }
        val gate = Semaphore(6)
        val done = java.util.concurrent.atomic.AtomicInteger(0)
        onProgress(0)
        items.map { item ->
            async {
                gate.withPermit {
                    val r = try { item to tracks(item) } catch (_: Exception) { item to emptyList() }
                    onProgress(done.incrementAndGet() * 100 / maxOf(1, items.size))
                    r
                }
            }
        }.awaitAll().filter { it.second.isNotEmpty() }
    }

    private fun parseLen(v: String): Int {
        if (v.contains(':')) {
            return v.split(':').fold(0) { acc, p -> acc * 60 + (p.toDoubleOrNull()?.toInt() ?: 0) }
        }
        return v.toDoubleOrNull()?.toInt() ?: 0
    }

    suspend fun tracks(item: IaItem): List<IaFile> = withContext(Dispatchers.IO) {
        // samo popis datoteka (manje podataka nego cijeli opis izdanja)
        val files = JSONObject(get("https://archive.org/metadata/" + enc(item.id) + "/files")).optJSONArray("result") ?: JSONArray()
        val all = (0 until files.length()).map { files.getJSONObject(it) }
            .filter { it.optString("private") != "true" && (it.optString("size").toLongOrNull() ?: 1L) > 0L }
        val mp3 = all.filter { it.optString("format").contains("MP3", ignoreCase = true) && it.optString("name").endsWith(".mp3", ignoreCase = true) }
        val vbr = mp3.filter { it.optString("format") == "VBR MP3" }
        val pick = if (vbr.isNotEmpty()) vbr else mp3
        pick.map { o ->
            val name = o.optString("name")
            val path = name.split('/').joinToString("/") { enc(it).replace("+", "%20") }
            Triple(
                o.optString("track").substringBefore('/').trim().toIntOrNull() ?: Int.MAX_VALUE,
                name,
                IaFile(
                    itemId = item.id,
                    name = name,
                    title = str(o.opt("title")).ifBlank { name.substringAfterLast('/').substringBeforeLast('.') },
                    artist = str(o.opt("artist")).ifBlank { str(o.opt("creator")) }.ifBlank { item.creator }.ifBlank { "Nepoznat izvođač" },
                    durationSec = parseLen(o.optString("length")),
                    url = "https://archive.org/download/" + enc(item.id) + "/" + path
                )
            )
        }.sortedWith(compareBy<Triple<Int, String, IaFile>>({ it.first }, { it.second })).map { it.third }
    }
}

/** Pjesme i playliste, spremljene u memoriju aplikacije na mobitelu. */
class Library(private val ctx: Context) {
    val tracks = mutableStateListOf<Track>()
    val playlists = mutableStateListOf<Playlist>()
    private val dir = File(ctx.filesDir, "music").apply { mkdirs() }
    private val dbFile = File(ctx.filesDir, "library.json")

    init {
        load()
    }

    fun has(key: String) = tracks.any { it.id == key }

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

    /** Skida besplatnu pjesmu u aplikaciju. */
    suspend fun download(t: IaFile, onProgress: (Int) -> Unit) {
        val track = withContext(Dispatchers.IO) {
            val base = t.src + "_" + Integer.toHexString(t.key.hashCode()) + "_" + t.key.length
            val f = File(dir, "$base.${t.ext}")
            val tmp = File(dir, "$base.part")
            var url = URL(t.url)
            var c = url.openConnection() as HttpURLConnection
            // archive.org preusmjerava na poslužitelj s datotekom
            for (i in 0 until 5) {
                c.connectTimeout = 15000
                c.readTimeout = 30000
                c.instanceFollowRedirects = false
                c.setRequestProperty("User-Agent", "nikamp/1.0 (Android music player; github.com/nifurdi/nikamp)")
                // ccMixter dopušta skidanje kad se zna s koje stranice pjesme dolazi (kao klik na njihovoj stranici)
                t.referer?.let { c.setRequestProperty("Referer", it) }
                val code = c.responseCode
                if (code in 300..399) {
                    val loc = c.getHeaderField("Location") ?: break
                    c.disconnect()
                    url = URL(url, loc)
                    c = url.openConnection() as HttpURLConnection
                } else break
            }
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
            var dur = t.durationSec * 1000L
            if (dur <= 0) {
                val r = MediaMetadataRetriever()
                try {
                    r.setDataSource(f.absolutePath)
                    dur = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
                } catch (_: Exception) {
                } finally {
                    try { r.release() } catch (_: Exception) {}
                }
            }
            val srcName = when (t.src) { "cc" -> "ccMixter"; "wc" -> "Wikimedia Commons"; else -> "Internet Archive" }
            Track(t.key, t.title, t.artist, f.absolutePath, dur, srcName, "")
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
