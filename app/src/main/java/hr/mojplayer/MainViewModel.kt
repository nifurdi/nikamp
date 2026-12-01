package hr.mojplayer

import android.app.Application
import android.content.Context
import android.os.PowerManager
import androidx.media3.common.MimeTypes
import kotlinx.coroutines.CancellationException
import android.net.Uri
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.File

class MainViewModel(app: Application) : AndroidViewModel(app) {
    val lib = Library(app)

    // ---- reprodukcija ----
    private var controller: MediaController? = null
    var nowId by mutableStateOf<String?>(null)
        private set
    var nowTitle by mutableStateOf("")
        private set
    var nowArtist by mutableStateOf("")
        private set
    var isPlaying by mutableStateOf(false)
        private set
    var position by mutableLongStateOf(0L)
        private set
    var duration by mutableLongStateOf(0L)
        private set
    var shuffle by mutableStateOf(false)
        private set
    var repeat by mutableIntStateOf(Player.REPEAT_MODE_OFF)
        private set
    var sleepLabel by mutableStateOf<String?>(null)
        private set
    var message by mutableStateOf<String?>(null)

    // ---- pretraga ----
    var query by mutableStateOf("")
    var results by mutableStateOf<List<IaItem>>(emptyList())
        private set
    var searching by mutableStateOf(false)
        private set
    var searchError by mutableStateOf<String?>(null)
        private set
    var searchProgress by mutableIntStateOf(0)
        private set
    var openItem by mutableStateOf<String?>(null)
    val itemFiles = mutableStateMapOf<String, List<IaFile>>()
    val itemLoading = mutableStateMapOf<String, Boolean>()
    val downloading = mutableStateMapOf<String, Int>()
    var importing by mutableStateOf(false)
        private set

    // ---- ažuriranje ----
    var update by mutableStateOf<Updater.Release?>(null)
        private set
    var updateProgress by mutableStateOf<Int?>(null)
        private set
    private var updateFile: File? = null

    private var poll: Job? = null
    private val listener = object : Player.Listener {
        override fun onEvents(player: Player, events: Player.Events) = sync(player)
    }

    /** Poziva se kad je aplikacija na zaslonu. */
    fun attach(c: MediaController) {
        controller = c
        c.addListener(listener)
        sync(c)
        poll?.cancel()
        poll = viewModelScope.launch {
            while (isActive) {
                controller?.let {
                    position = it.currentPosition
                    duration = it.duration.coerceAtLeast(0L)
                }
                updateSleep()
                delay(500)
            }
        }
    }

    /** Kad aplikacija ode u pozadinu ili se zaslon ugasi: sučelje se više ne osvježava (štedi bateriju). */
    fun detach() {
        poll?.cancel()
        poll = null
        controller?.removeListener(listener)
        controller = null
    }

    private fun sync(p: Player) {
        isPlaying = p.isPlaying
        nowId = p.currentMediaItem?.mediaId
        nowTitle = p.mediaMetadata.title?.toString() ?: ""
        nowArtist = p.mediaMetadata.artist?.toString() ?: ""
        shuffle = p.shuffleModeEnabled
        repeat = p.repeatMode
    }

    private fun updateSleep() {
        sleepLabel = when {
            AudioEngine.sleepAtEnd -> "Glazba staje nakon ove pjesme"
            AudioEngine.sleepAt > 0 -> "Glazba staje za ${(AudioEngine.sleepAt - System.currentTimeMillis()) / 60000 + 1} min"
            else -> null
        }
    }

    private fun toItem(t: Track): MediaItem {
        val ai = Separator.hasStems(getApplication(), t.id)
        val uri = if (ai) stemsUri(t.id) else Uri.fromFile(File(t.file))
        return MediaItem.Builder()
            .setMediaId(t.id)
            .setUri(uri)
            .setMimeType(if (ai) MimeTypes.AUDIO_WAV else null)
            .setRequestMetadata(MediaItem.RequestMetadata.Builder().setMediaUri(uri).build())
            .setMediaMetadata(MediaMetadata.Builder().setTitle(t.title).setArtist(t.artist).build())
            .build()
    }

    fun play(list: List<Track>, index: Int) {
        val c = controller ?: run { message = "Player se još pokreće, pokušaj ponovno"; return }
        if (list.isEmpty()) return
        c.setMediaItems(list.map { toItem(it) }, index.coerceIn(0, list.size - 1), 0L)
        c.prepare()
        c.play()
    }

    fun playPlaylist(p: Playlist) {
        val ts = p.ids.mapNotNull { id -> lib.tracks.find { it.id == id } }
        if (ts.isEmpty()) { message = "Playlista je prazna"; return }
        play(ts, if (shuffle) ts.indices.random() else 0)
    }

    fun playDownloaded(key: String) {
        val all = lib.tracks.toList()
        val i = all.indexOfFirst { it.id == key }
        if (i >= 0) play(all, i)
    }

    fun togglePlay() {
        val c = controller ?: return
        when {
            c.isPlaying -> c.pause()
            c.mediaItemCount == 0 -> {
                val all = lib.tracks.toList()
                if (all.isEmpty()) message = "Prvo potraži i skini neku pjesmu" else play(all, 0)
            }
            else -> {
                if (c.playbackState == Player.STATE_ENDED) c.seekTo(0, 0L)
                if (c.playbackState == Player.STATE_IDLE) c.prepare()
                c.play()
            }
        }
    }

    fun next() { controller?.seekToNext() }
    fun prev() { controller?.seekToPrevious() }
    fun seekTo(ms: Long) { controller?.seekTo(ms) }
    fun toggleShuffle() { controller?.let { it.shuffleModeEnabled = !it.shuffleModeEnabled } }
    fun cycleRepeat() {
        controller?.let {
            it.repeatMode = when (it.repeatMode) {
                Player.REPEAT_MODE_OFF -> Player.REPEAT_MODE_ALL
                Player.REPEAT_MODE_ALL -> Player.REPEAT_MODE_ONE
                else -> Player.REPEAT_MODE_OFF
            }
        }
    }

    fun sleep(minutes: Int) {
        AudioEngine.sleep(minutes)
        updateSleep()
        message = when {
            minutes > 0 -> "Glazba će stati za $minutes min"
            minutes == -1 -> "Glazba će stati nakon ove pjesme"
            else -> "Timer isključen"
        }
    }

    fun deleteTrack(t: Track) {
        controller?.let { c ->
            for (i in c.mediaItemCount - 1 downTo 0) if (c.getMediaItemAt(i).mediaId == t.id) c.removeMediaItem(i)
        }
        Separator.deleteStems(getApplication(), t.id)
        lib.delete(t)
    }

    // ---- AI razdvajanje ----
    var stemsVersion by mutableIntStateOf(0)
        private set
    var aiVersion by mutableIntStateOf(0)
        private set
    var aiBusyId by mutableStateOf<String?>(null)
        private set
    var aiStatus by mutableStateOf("")
        private set
    var aiProgress by mutableIntStateOf(0)
        private set
    var aiEta by mutableIntStateOf(-1)
        private set
    var crashText by mutableStateOf<String?>(null)
    private var aiJob: Job? = null
    private val prefs = app.getSharedPreferences("settings", Context.MODE_PRIVATE)

    fun hasStems(id: String?): Boolean = id != null && Separator.hasStems(getApplication(), id)

    fun separateCurrent() {
        val id = nowId ?: run { message = "Prvo pusti pjesmu"; return }
        val t = lib.tracks.find { it.id == id } ?: run { message = "Ova pjesma nije u tvojim pjesmama"; return }
        if (aiBusyId != null) return
        val ctx = getApplication<Application>()
        aiBusyId = id
        aiStatus = "Pripremam…"
        aiProgress = 0
        aiJob = viewModelScope.launch {
            val pm = ctx.getSystemService(Context.POWER_SERVICE) as PowerManager
            val wl = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "nikamp:razdvajanje")
            wl.acquire(2 * 60 * 60 * 1000L)
            try {
                if (!Separator.hasModel(ctx)) {
                    aiStatus = "Skidam AI model (98 MB, samo prvi put)"
                    Separator.downloadModel(ctx) { p -> viewModelScope.launch { aiProgress = p } }
                }
                val safe = prefs.getBoolean("ai_safe2", false)
                Separator.separate(ctx, t, safe) { st, p, eta ->
                    viewModelScope.launch { aiStatus = st; aiProgress = p; aiEta = eta }
                }
                stemsVersion++
                swapToStems(t)
                message = "Razdvojeno! Sad možeš paliti i gasiti instrumente."
            } catch (e: CancellationException) {
                message = "Razdvajanje prekinuto"
            } catch (e: OutOfMemoryError) {
                message = "Mobitel nema dovoljno memorije za AI razdvajanje"
            } catch (e: Throwable) {
                message = "Razdvajanje nije uspjelo: ${e.message ?: e.javaClass.simpleName}"
            } finally {
                if (wl.isHeld) wl.release()
                aiBusyId = null
                aiStatus = ""
                aiProgress = 0
                aiEta = -1
            }
        }
    }

    fun cancelSeparation() {
        aiJob?.cancel()
    }

    private fun swapToStems(t: Track) {
        val c = controller ?: return
        for (i in 0 until c.mediaItemCount) {
            if (c.getMediaItemAt(i).mediaId == t.id) {
                val isCur = i == c.currentMediaItemIndex
                val p = c.currentPosition
                val was = c.isPlaying
                c.replaceMediaItem(i, toItem(t))
                if (isCur) {
                    c.seekTo(i, p)
                    if (was) c.play()
                }
            }
        }
    }

    fun setAi(values: List<Boolean>) {
        values.forEachIndexed { i, v -> AiStems.on[i] = v }
        AiStems.save(getApplication())
        aiVersion++
        // isprazni međuspremnik da se promjena čuje odmah
        controller?.let { c -> if (hasStems(nowId)) c.seekTo(c.currentPosition) }
    }

    fun importAll(uris: List<Uri>) {
        importing = true
        viewModelScope.launch {
            var ok = 0
            for (u in uris) if (lib.import(u)) ok++
            importing = false
            message = if (ok == uris.size) "Dodano pjesama: $ok" else "Dodano $ok od ${uris.size} (neke datoteke nisu glazba)"
        }
    }

    // ---- pretraga i skidanje ----
    fun search() {
        val q = query.trim()
        if (q.isEmpty()) return
        searching = true
        searchError = null
        openItem = null
        viewModelScope.launch {
            try {
                searchProgress = 0
                val found = FreeMusic.searchAvailable(q) { p -> viewModelScope.launch { searchProgress = p } }
                found.forEach { (item, files) -> itemFiles[item.id] = files }
                results = found.map { it.first }
                if (results.isEmpty()) searchError = "Nema pjesama za skidanje za „$q”. Pokušaj s drugim imenom, izvođačem ili žanrom (npr. jazz, rock, klavir)."
            } catch (e: Exception) {
                results = emptyList()
                searchError = "Pretraga nije uspjela. Provjeri internetsku vezu i pokušaj ponovno."
            } finally {
                searching = false
            }
        }
    }

    fun toggleItem(item: IaItem) {
        if (openItem == item.id) { openItem = null; return }
        openItem = item.id
        if (itemFiles.containsKey(item.id) || itemLoading[item.id] == true) return
        itemLoading[item.id] = true
        viewModelScope.launch {
            try {
                itemFiles[item.id] = FreeMusic.tracks(item)
            } catch (e: Exception) {
                message = "Popis pjesama se nije učitao, pokušaj ponovno"
            } finally {
                itemLoading.remove(item.id)
            }
        }
    }

    fun download(f: IaFile) {
        if (downloading.containsKey(f.key) || lib.has(f.key)) return
        downloading[f.key] = 0
        viewModelScope.launch {
            try {
                lib.download(f) { p -> viewModelScope.launch { if (downloading.containsKey(f.key)) downloading[f.key] = p } }
                message = "Skinuto: ${f.title}"
            } catch (e: Exception) {
                message = "Skidanje nije uspjelo: ${f.title}"
            } finally {
                downloading.remove(f.key)
            }
        }
    }

    fun downloadAll(itemId: String) {
        val list = itemFiles[itemId].orEmpty().filter { !lib.has(it.key) && !downloading.containsKey(it.key) }
        if (list.isEmpty()) return
        list.forEach { downloading[it.key] = 0 }
        message = "Skidam ${list.size} pjesama…"
        viewModelScope.launch {
            var ok = 0
            for (f in list) {
                try {
                    lib.download(f) { p -> viewModelScope.launch { if (downloading.containsKey(f.key)) downloading[f.key] = p } }
                    ok++
                } catch (_: Exception) {
                } finally {
                    downloading.remove(f.key)
                }
            }
            message = "Skinuto pjesama: $ok od ${list.size}"
        }
    }

    fun checkUpdate(manual: Boolean) {
        viewModelScope.launch {
            try {
                update = Updater.check(getApplication())
                if (manual && update == null) message = "Imaš najnoviju verziju"
            } catch (e: Exception) {
                if (manual) message = "Provjera nije uspjela, provjeri internet"
            }
        }
    }

    fun startUpdate() {
        val r = update ?: return
        val ctx = getApplication<Application>()
        val ready = updateFile
        if (ready != null && ready.exists()) {
            if (!Updater.install(ctx, ready)) message = "Uključi „Dopusti iz ovog izvora” za nikamp, vrati se i ponovno dodirni Ažuriraj"
            return
        }
        if (updateProgress != null) return
        updateProgress = 0
        viewModelScope.launch {
            try {
                val f = Updater.download(ctx, r) { p -> viewModelScope.launch { if (updateProgress != null) updateProgress = p } }
                updateFile = f
                updateProgress = null
                if (!Updater.install(ctx, f)) message = "Uključi „Dopusti iz ovog izvora” za nikamp, vrati se i ponovno dodirni Ažuriraj"
            } catch (e: Exception) {
                updateProgress = null
                message = "Skidanje nove verzije nije uspjelo"
            }
        }
    }

    init {
        val crash = File(app.filesDir, "crash.txt")
        if (crash.exists()) { crashText = crash.readText(); crash.delete() }
        val flag = Separator.busyFlag(app)
        if (flag.exists()) {
            // prošli put se srušilo usred AI razdvajanja: idući put štedljivije
            flag.delete()
            prefs.edit().putBoolean("ai_safe2", true).apply()
            message = "Prošli put je AI razdvajanje zatvorilo aplikaciju (premalo memorije). Sada će raditi štedljivije, malo sporije."
        }
        AiStems.load(app)
        checkUpdate(false)
    }
}
