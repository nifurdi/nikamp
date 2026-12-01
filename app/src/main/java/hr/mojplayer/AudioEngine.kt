package hr.mojplayer

import android.content.Context
import android.media.AudioManager
import android.media.audiofx.BassBoost
import android.media.audiofx.Equalizer
import android.os.Handler
import android.os.Looper
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.Renderer
import androidx.media3.exoplayer.RenderersFactory
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.audio.MediaCodecAudioRenderer
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.common.MediaItem

/**
 * Jedan zajednički player za cijelu aplikaciju, s equalizerom i timerom za spavanje.
 * Živi u PlaybackService-u, pa svira i kad je zaslon ugašen.
 */
@OptIn(UnstableApi::class)
object AudioEngine {
    private var player: ExoPlayer? = null
    var equalizer: Equalizer? = null
        private set
    var bass: BassBoost? = null
        private set

    private val handler = Handler(Looper.getMainLooper())
    var sleepAt = 0L
        private set
    var sleepAtEnd = false
        private set
    private val sleepRunnable = Runnable {
        player?.pause()
        sleepAt = 0L
    }

    fun get(ctx: Context): ExoPlayer {
        player?.let { return it }
        val app = ctx.applicationContext
        val am = app.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val sessionId = am.generateAudioSessionId()
        val attrs = AudioAttributes.Builder()
            .setUsage(C.USAGE_MEDIA)
            .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
            .build()
        Stems.load(app)
        // zvuk prolazi kroz StemProcessor (izbornik Instrumenti) prije nego ode u zvučnik
        val sink = DefaultAudioSink.Builder(app)
            .setAudioProcessors(arrayOf<AudioProcessor>(StemProcessor()))
            .build()
        val renderers = RenderersFactory { handler, _, audioListener, _, _ ->
            arrayOf<Renderer>(MediaCodecAudioRenderer(app, MediaCodecSelector.DEFAULT, handler, audioListener, sink))
        }
        AiStems.load(app)
        val p = ExoPlayer.Builder(app, renderers)
            .setMediaSourceFactory(DefaultMediaSourceFactory(RoutingDataSource.Factory(app)))
            .setAudioAttributes(attrs, true)        // pauzira kad zazvoni telefon
            .setHandleAudioBecomingNoisy(true)      // pauzira kad izvučeš slušalice
            .setWakeMode(C.WAKE_MODE_LOCAL)         // CPU budan samo dok svira
            .build()
        p.setAudioSessionId(sessionId)
        p.addListener(object : Player.Listener {
            override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                // pjesma razdvojena AI-jem ne ide kroz brzo razdvajanje
                Stems.bypass = mediaItem?.localConfiguration?.uri?.scheme == "stems"
            }

            override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                if (!playWhenReady && reason == Player.PLAY_WHEN_READY_CHANGE_REASON_END_OF_MEDIA_ITEM && sleepAtEnd) {
                    sleepAtEnd = false
                    p.pauseAtEndOfMediaItems = false
                }
            }
        })
        player = p
        equalizer = try { Equalizer(0, sessionId) } catch (e: Exception) { null }
        bass = try { BassBoost(0, sessionId).takeIf { it.strengthSupported } } catch (e: Exception) { null }
        applySettings(EqSettings.load(app))
        return p
    }

    fun applySettings(s: EqSettings) {
        equalizer?.let { eq ->
            try {
                eq.setEnabled(s.enabled)
                if (s.preset >= 0 && s.preset < eq.numberOfPresets) {
                    eq.usePreset(s.preset.toShort())
                } else {
                    s.levels.forEachIndexed { i, v ->
                        if (i < eq.numberOfBands) eq.setBandLevel(i.toShort(), v.toShort())
                    }
                }
            } catch (_: Exception) {
            }
        }
        bass?.let { b ->
            try {
                b.setEnabled(s.enabled && s.bass > 0)
                b.setStrength(s.bass.toShort())
            } catch (_: Exception) {
            }
        }
    }

    /** minutes > 0: pauza nakon toliko minuta; -1: na kraju pjesme; 0: isključi. */
    fun sleep(minutes: Int) {
        handler.removeCallbacks(sleepRunnable)
        sleepAt = 0L
        sleepAtEnd = false
        player?.pauseAtEndOfMediaItems = false
        if (minutes > 0) {
            sleepAt = System.currentTimeMillis() + minutes * 60_000L
            handler.postDelayed(sleepRunnable, minutes * 60_000L)
        } else if (minutes == -1) {
            sleepAtEnd = true
            player?.pauseAtEndOfMediaItems = true
        }
    }

    fun release() {
        handler.removeCallbacks(sleepRunnable)
        sleepAt = 0L
        sleepAtEnd = false
        try { equalizer?.release() } catch (_: Exception) {}
        try { bass?.release() } catch (_: Exception) {}
        equalizer = null
        bass = null
        player?.release()
        player = null
    }
}

data class EqSettings(
    val enabled: Boolean,
    val preset: Int,          // -1 = ručne postavke
    val levels: List<Int>,    // u milibelima, po pojasu
    val bass: Int             // 0..1000
) {
    fun save(ctx: Context) {
        ctx.getSharedPreferences("eq", Context.MODE_PRIVATE).edit()
            .putBoolean("on", enabled)
            .putInt("preset", preset)
            .putString("levels", levels.joinToString(","))
            .putInt("bass", bass)
            .apply()
    }

    companion object {
        fun load(ctx: Context): EqSettings {
            val p = ctx.getSharedPreferences("eq", Context.MODE_PRIVATE)
            return EqSettings(
                enabled = p.getBoolean("on", true),
                preset = p.getInt("preset", -1),
                levels = (p.getString("levels", "") ?: "").split(",").mapNotNull { it.toIntOrNull() },
                bass = p.getInt("bass", 0)
            )
        }
    }
}
