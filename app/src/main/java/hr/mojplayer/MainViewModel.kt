package hr.mojplayer

import android.app.Application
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
    var clientId by mutableStateOf(lib.clientId)
        private set
    var query by mutableStateOf("")
    var results by mutableStateOf<List<JamTrack>>(emptyList())
        private set
    var searching by mutableStateOf(false)
        private set
    var searchError by mutableStateOf<String?>(null)
        private set
    val downloading = mutableStateMapOf<String, Int>()
    var importing by mutableStateOf(false)
        private set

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
        val uri = Uri.fromFile(File(t.file))
        return MediaItem.Builder()
            .setMediaId(t.id)
            .setUri(uri)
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

    fun playDownloaded(jamId: String) {
        val all = lib.tracks.toList()
        val i = all.indexOfFirst { it.id == "jam_$jamId" }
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
        lib.delete(t)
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
    fun saveClientId(v: String) {
        lib.clientId = v
        clientId = lib.clientId
        if (clientId.isNotBlank() && query.isNotBlank()) search()
    }

    fun search() {
        val q = query.trim()
        if (q.isEmpty()) return
        if (clientId.isBlank()) { message = "Prvo upiši Jamendo ključ"; return }
        searching = true
        searchError = null
        viewModelScope.launch {
            try {
                results = Jamendo.search(clientId, q)
                if (results.isEmpty()) searchError = "Nema besplatnih pjesama za „$q”. Pokušaj s drugim imenom ili žanrom."
            } catch (e: Exception) {
                results = emptyList()
                searchError = "Pretraga nije uspjela. Provjeri internet i ključ.\n(${e.message ?: "nepoznata greška"})"
            } finally {
                searching = false
            }
        }
    }

    fun download(r: JamTrack) {
        if (downloading.containsKey(r.id) || lib.has(r.id)) return
        downloading[r.id] = 0
        viewModelScope.launch {
            try {
                lib.download(r) { p -> viewModelScope.launch { if (downloading.containsKey(r.id)) downloading[r.id] = p } }
                message = "Skinuto: ${r.name}"
            } catch (e: Exception) {
                message = "Skidanje nije uspjelo: ${r.name}"
            } finally {
                downloading.remove(r.id)
            }
        }
    }
}
