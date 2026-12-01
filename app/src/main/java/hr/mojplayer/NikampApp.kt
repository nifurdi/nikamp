package hr.mojplayer

import android.app.Application
import java.io.File

/** Ako se aplikacija sruši, zapiše razlog da ga korisnik može poslati. */
class NikampApp : Application() {
    override fun onCreate() {
        super.onCreate()
        val prev = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { t, e ->
            try {
                File(filesDir, "crash.txt").writeText(
                    "nikamp ${Updater.currentVersion(this)}\n" + e.stackTraceToString().take(4000)
                )
            } catch (_: Throwable) {
            }
            prev?.uncaughtException(t, e)
        }
    }
}
