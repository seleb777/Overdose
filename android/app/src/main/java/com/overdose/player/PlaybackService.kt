package com.overdose.player

import android.app.*
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioManager
import android.media.MediaMetadata
import android.media.session.MediaSession
import android.media.session.PlaybackState
import androidx.core.content.ContextCompat
import com.overdose.player.audio.AlbumArtLoader
import com.overdose.player.audio.PlayerUiState
import com.overdose.player.ui.PlayerController
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

class OverdoseApplication : Application() {
    val player by lazy { PlayerController(this) }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= TRIM_MEMORY_UI_HIDDEN) AlbumArtLoader.trim()
    }
}

class PlaybackService : Service() {
    private val player get() = (application as OverdoseApplication).player
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private lateinit var session: MediaSession
    private var foreground = false
    private val noisy = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == AudioManager.ACTION_AUDIO_BECOMING_NOISY) player.pause()
        }
    }

    override fun onBind(intent: Intent?) = null

    override fun onCreate() {
        super.onCreate()
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL, "Воспроизведение", NotificationManager.IMPORTANCE_LOW)
        )
        session = MediaSession(this, "Overdose").apply {
            setCallback(object : MediaSession.Callback() {
                override fun onPlay() = player.resume()
                override fun onPause() = player.pause()
                override fun onSeekTo(pos: Long) = player.seekToMs(pos)
                override fun onSkipToNext() = player.playNext()
                override fun onSkipToPrevious() = player.playPrevious()
                override fun onStop() = endSession()
            })
            setSessionActivity(openApp())
            isActive = true
        }
        ContextCompat.registerReceiver(this, noisy, IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY),
            ContextCompat.RECEIVER_NOT_EXPORTED)
        scope.launch {
            player.uiState.distinctUntilChangedBy {
                listOf(it.currentTrack, it.isPlaying, it.isLoading, it.durationMs, it.playbackSpeed)
            }.collect { state ->
                val t = state.currentTrack ?: return@collect
                session.setMetadata(MediaMetadata.Builder()
                    .putString(MediaMetadata.METADATA_KEY_TITLE, t.title)
                    .putString(MediaMetadata.METADATA_KEY_ARTIST, t.artist)
                    .putString(MediaMetadata.METADATA_KEY_ALBUM, t.album)
                    .putLong(MediaMetadata.METADATA_KEY_DURATION, state.durationMs).build())
                publishPosition(state)
                if (state.isLoading || state.isPlaying) promote(state)
                else if (foreground) {
                    promote(state)
                    stopForeground(STOP_FOREGROUND_DETACH)
                    foreground = false
                }
            }
        }
        scope.launch {
            var last = 0L
            player.positionMs.collect { ms ->
                val state = player.uiState.value
                if (!state.isPlaying || (last == 0L && ms > 0) || kotlin.math.abs(ms - last) > 1000) publishPosition(state)
                last = ms
            }
        }
    }

    private fun publishPosition(state: PlayerUiState) {
        val status = when {
            state.isLoading -> PlaybackState.STATE_BUFFERING
            state.isPlaying -> PlaybackState.STATE_PLAYING
            else -> PlaybackState.STATE_PAUSED
        }
        session.setPlaybackState(PlaybackState.Builder()
            .setActions(PlaybackState.ACTION_PLAY or PlaybackState.ACTION_PAUSE or
                PlaybackState.ACTION_PLAY_PAUSE or PlaybackState.ACTION_SKIP_TO_NEXT or
                PlaybackState.ACTION_SKIP_TO_PREVIOUS or PlaybackState.ACTION_SEEK_TO or PlaybackState.ACTION_STOP)
            .setState(status, player.positionMs.value, if (state.isPlaying) state.playbackSpeed else 0f)
            .build())
    }

    private fun openApp() = PendingIntent.getActivity(this, 0,
        Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
        PendingIntent.FLAG_IMMUTABLE)

    private fun command(action: String) = PendingIntent.getService(this, 0,
        Intent(this, PlaybackService::class.java).setAction(action), PendingIntent.FLAG_IMMUTABLE)

    @Suppress("DEPRECATION")
    private fun notification(state: PlayerUiState): Notification {
        val playing = state.isPlaying || state.isLoading
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_playback)
            .setContentTitle(state.currentTrack?.title ?: "Overdose")
            .setContentText(state.currentTrack?.artist)
            .setContentIntent(openApp()).setDeleteIntent(command("stop"))
            .setOnlyAlertOnce(true).setOngoing(playing).setShowWhen(false)
            .setStyle(Notification.MediaStyle().setMediaSession(session.sessionToken).setShowActionsInCompactView(0, 1, 2))
            .addAction(android.R.drawable.ic_media_previous, "Назад", command("previous"))
            .addAction(if (playing) android.R.drawable.ic_media_pause else android.R.drawable.ic_media_play,
                if (playing) "Пауза" else "Играть", command("toggle"))
            .addAction(android.R.drawable.ic_media_next, "Далее", command("next")).build()
    }

    private fun promote(state: PlayerUiState) {
        startForeground(ID, notification(state))
        foreground = true
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            "previous" -> player.playPrevious()
            "next" -> player.playNext()
            "toggle" -> player.togglePlayPause()
            "stop" -> endSession()
            else -> {
                val state = player.uiState.value
                promote(state)
                if (!state.isPlaying && !state.isLoading) endSession()
            }
        }
        return START_NOT_STICKY
    }

    private fun endSession() {
        player.pause()
        stopSelf()
    }

    override fun onDestroy() {
        scope.cancel()
        unregisterReceiver(noisy)
        session.release()
        getSystemService(NotificationManager::class.java).cancel(ID)
        player.pause()
        super.onDestroy()
    }

    private companion object {
        const val CHANNEL = "playback"
        const val ID = 35
    }
}
