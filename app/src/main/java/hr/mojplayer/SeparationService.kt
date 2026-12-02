package hr.mojplayer

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

/** Stanje AI razdvajanja, vidljivo aplikaciji i obavijesti. */
object SepState {
    data class S(
        val trackId: String? = null,
        val title: String = "",
        val status: String = "",
        val progress: Int = 0,
        val eta: Int = -1,
        val doneId: String? = null,
        val doneSeq: Int = 0,
        val error: String? = null
    )

    private val _s = MutableStateFlow(S())
    val state: StateFlow<S> = _s
    fun update(f: (S) -> S) { _s.value = f(_s.value) }
}

/**
 * Razdvaja pjesmu u pozadini: radi i kad se aplikacija spusti ili ugasi zaslon.
 * Napredak se vidi u obavijesti.
 */
class SeparationService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var job: Job? = null
    private var lastNotify = 0L

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_CANCEL) {
            job?.cancel()
            return START_NOT_STICKY
        }
        val id = intent?.getStringExtra(EXTRA_ID)
        if (id == null || job?.isActive == true) {
            if (job?.isActive != true) stopSelf()
            return START_NOT_STICKY
        }
        val track = Library(this).tracks.find { it.id == id }
        if (track == null) { stopSelf(); return START_NOT_STICKY }

        createChannel()
        ServiceCompat.startForeground(
            this, NOTIF_ID, progressNotif(track.title, "Pripremam…", 0, true),
            if (Build.VERSION.SDK_INT >= 29) ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC else 0
        )
        SepState.update { it.copy(trackId = id, title = track.title, status = "Pripremam", progress = 0, eta = -1, error = null) }

        job = scope.launch {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            val wl = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "nikamp:razdvajanje")
            wl.acquire(3 * 60 * 60 * 1000L)
            var ok = false
            try {
                if (!Separator.hasModel(this@SeparationService)) {
                    report(track.title, "Skidam AI model (samo prvi put)", 0, -1)
                    Separator.downloadModel(this@SeparationService) { p -> report(track.title, "Skidam AI model (samo prvi put)", p, -1) }
                }
                val safe = getSharedPreferences("settings", MODE_PRIVATE).getBoolean("ai_safe2", false)
                Separator.separate(this@SeparationService, track, safe) { st, p, eta -> report(track.title, st, p, eta) }
                ok = true
                SepState.update { it.copy(trackId = null, doneId = id, doneSeq = it.doneSeq + 1, status = "", progress = 0, eta = -1) }
            } catch (e: CancellationException) {
                SepState.update { it.copy(trackId = null, status = "", error = "Razdvajanje prekinuto") }
            } catch (e: OutOfMemoryError) {
                SepState.update { it.copy(trackId = null, status = "", error = "Mobitel nema dovoljno memorije za AI razdvajanje") }
            } catch (e: Throwable) {
                SepState.update { it.copy(trackId = null, status = "", error = "Razdvajanje nije uspjelo: ${e.message ?: e.javaClass.simpleName}") }
            } finally {
                if (wl.isHeld) wl.release()
                ServiceCompat.stopForeground(this@SeparationService, ServiceCompat.STOP_FOREGROUND_REMOVE)
                finishedNotif(track.title, ok)
                stopSelf()
            }
        }
        return START_NOT_STICKY
    }

    private fun report(title: String, status: String, p: Int, eta: Int) {
        SepState.update { it.copy(status = status, progress = p, eta = eta) }
        val now = System.currentTimeMillis()
        if (now - lastNotify < 1000) return     // obavijest najviše jednom u sekundi
        lastNotify = now
        val etaTxt = when {
            eta < 0 -> ""
            eta < 60 -> " · još oko $eta s"
            else -> " · još oko ${(eta + 30) / 60} min"
        }
        val nm = getSystemService(NotificationManager::class.java)
        nm.notify(NOTIF_ID, progressNotif(title, "$status: $p %$etaTxt", p, status.startsWith("Učitavam") || status.startsWith("Pripremam")))
    }

    private fun openApp(): PendingIntent = PendingIntent.getActivity(
        this, 0, Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
    )

    private fun progressNotif(title: String, text: String, p: Int, indeterminate: Boolean) =
        NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle("Razdvajam: $title")
            .setContentText(text)
            .setProgress(100, p, indeterminate)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openApp())
            .addAction(0, "Prekini", PendingIntent.getService(
                this, 1, Intent(this, SeparationService::class.java).setAction(ACTION_CANCEL),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            ))
            .build()

    private fun finishedNotif(title: String, ok: Boolean) {
        val nm = getSystemService(NotificationManager::class.java)
        nm.notify(
            NOTIF_ID + 1,
            NotificationCompat.Builder(this, CHANNEL)
                .setSmallIcon(if (ok) android.R.drawable.stat_sys_download_done else android.R.drawable.stat_notify_error)
                .setContentTitle(if (ok) "Razdvojeno: $title" else "Razdvajanje nije uspjelo")
                .setContentText(if (ok) "Otvori nikamp i pali ili gasi instrumente." else title)
                .setAutoCancel(true)
                .setContentIntent(openApp())
                .build()
        )
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= 26) {
            getSystemService(NotificationManager::class.java).createNotificationChannel(
                NotificationChannel(CHANNEL, "AI razdvajanje", NotificationManager.IMPORTANCE_LOW)
            )
        }
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    companion object {
        const val CHANNEL = "razdvajanje"
        const val NOTIF_ID = 4711
        const val EXTRA_ID = "id"
        const val ACTION_CANCEL = "hr.mojplayer.CANCEL"

        fun start(ctx: Context, trackId: String) {
            val i = Intent(ctx, SeparationService::class.java).putExtra(EXTRA_ID, trackId)
            if (Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(i) else ctx.startService(i)
        }

        fun cancel(ctx: Context) {
            ctx.startService(Intent(ctx, SeparationService::class.java).setAction(ACTION_CANCEL))
        }
    }
}
