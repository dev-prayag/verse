package com.verse.app.media

import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.net.Uri
import android.os.BatteryManager
import android.os.SystemClock
import android.service.notification.NotificationListenerService
import androidx.core.content.ContextCompat
import com.verse.app.data.AutoStart
import com.verse.app.data.LyricsRepository
import com.verse.app.data.LyricsState
import com.verse.app.data.SettingsStore
import com.verse.app.overlay.OverlayController
import com.verse.app.ui.DisplayActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.net.URL

class VerseListenerService : NotificationListenerService() {

    private var scope: CoroutineScope? = null
    private var overlay: OverlayController? = null
    private var sessions: MediaSessionManager? = null
    private var controllers: List<MediaController> = emptyList()
    private var lyricsJob: Job? = null
    private var connected = false

    private val component by lazy { ComponentName(this, VerseListenerService::class.java) }

    private val controllerCallback = object : MediaController.Callback() {
        override fun onMetadataChanged(metadata: MediaMetadata?) {
            refresh()
        }

        override fun onPlaybackStateChanged(state: PlaybackState?) {
            refresh()
        }

        override fun onSessionDestroyed() {
            loadSessions()
        }
    }

    private val sessionsListener =
        MediaSessionManager.OnActiveSessionsChangedListener { list -> setControllers(list.orEmpty()) }

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                Intent.ACTION_SCREEN_ON -> {
                    overlay?.setScreenOn(true)
                    evaluateAutoStart()
                }
                Intent.ACTION_SCREEN_OFF -> {
                    overlay?.setScreenOn(false)
                    DisplayState.dismissed = false
                }
                Intent.ACTION_POWER_CONNECTED -> evaluateAutoStart()
                Intent.ACTION_POWER_DISCONNECTED -> DisplayState.dismissed = false
            }
        }
    }

    override fun onListenerConnected() {
        if (connected) return
        connected = true
        val sc = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        scope = sc

        NowPlayingStore.refresh = { refresh() }
        sessions = getSystemService(MediaSessionManager::class.java)
        runCatching { sessions?.addOnActiveSessionsChangedListener(sessionsListener, component) }
        loadSessions()

        overlay = OverlayController(this, sc).also { it.start() }

        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_POWER_CONNECTED)
            addAction(Intent.ACTION_POWER_DISCONNECTED)
        }
        ContextCompat.registerReceiver(this, receiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)

        sc.launch { NowPlayingStore.state.map { it.active }.distinctUntilChanged().collect { evaluateAutoStart() } }
        sc.launch { SettingsStore.flow.map { it.autoStart }.distinctUntilChanged().collect { evaluateAutoStart() } }
    }

    override fun onListenerDisconnected() = teardown()

    override fun onDestroy() {
        teardown()
        super.onDestroy()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        overlay?.onConfigChanged()
    }

    private fun teardown() {
        if (!connected) return
        connected = false
        runCatching { sessions?.removeOnActiveSessionsChangedListener(sessionsListener) }
        controllers.forEach { runCatching { it.unregisterCallback(controllerCallback) } }
        controllers = emptyList()
        runCatching { unregisterReceiver(receiver) }
        overlay?.stop()
        overlay = null
        scope?.cancel()
        scope = null
        NowPlayingStore.refresh = null
        NowPlayingStore.controller = null
        if (NowPlayingStore.demoUntil == 0L) NowPlayingStore.state.value = NowPlaying()
    }

    private fun loadSessions() {
        runCatching { setControllers(sessions?.getActiveSessions(component).orEmpty()) }
    }

    private fun setControllers(list: List<MediaController>) {
        controllers.forEach { runCatching { it.unregisterCallback(controllerCallback) } }
        controllers = list
        list.forEach { it.registerCallback(controllerCallback) }
        refresh()
    }

    private fun stateOf(c: MediaController) = c.playbackState?.state ?: PlaybackState.STATE_NONE

    private fun titleOf(md: MediaMetadata?): String? =
        md?.getString(MediaMetadata.METADATA_KEY_TITLE)
            ?: md?.getString(MediaMetadata.METADATA_KEY_DISPLAY_TITLE)

    private fun pick(): MediaController? {
        val usable = controllers.filter { !titleOf(it.metadata).isNullOrBlank() }
        return usable.firstOrNull { stateOf(it) == PlaybackState.STATE_PLAYING }
            ?: usable.firstOrNull {
                stateOf(it) == PlaybackState.STATE_PAUSED || stateOf(it) == PlaybackState.STATE_BUFFERING
            }
    }

    private fun refresh() {
        if (SystemClock.elapsedRealtime() < NowPlayingStore.demoUntil) return
        val best = pick()
        NowPlayingStore.controller = best
        val md = best?.metadata
        val title = titleOf(md)
        if (best == null || md == null || title.isNullOrBlank()) {
            lyricsJob?.cancel()
            if (NowPlayingStore.state.value.active) NowPlayingStore.state.value = NowPlaying()
            return
        }

        val artist = md.getString(MediaMetadata.METADATA_KEY_ARTIST)
            ?: md.getString(MediaMetadata.METADATA_KEY_ALBUM_ARTIST)
            ?: md.getString(MediaMetadata.METADATA_KEY_DISPLAY_SUBTITLE) ?: ""
        val album = md.getString(MediaMetadata.METADATA_KEY_ALBUM) ?: ""
        val duration = md.getLong(MediaMetadata.METADATA_KEY_DURATION)
        val key = "${best.packageName}|$title|$artist|${duration / 1000}"

        val ps = best.playbackState
        val playing = ps?.state == PlaybackState.STATE_PLAYING
        val pos = ps?.position?.takeIf { it >= 0 } ?: 0L
        val at = ps?.lastPositionUpdateTime?.takeIf { it > 0 } ?: SystemClock.elapsedRealtime()
        val speed = (ps?.playbackSpeed ?: 1f).let { if (it == 0f) 1f else it }

        val prev = NowPlayingStore.state.value
        val prevTrack = prev.track
        if (prevTrack == null || prevTrack.key != key) {
            val art = artOf(md)
            val track = Track(key, title, artist, album, duration, art, best.packageName)
            NowPlayingStore.state.value = NowPlaying(track, playing, pos, at, speed, LyricsState.Loading)
            if (art == null) artUriOf(md)?.let { loadArtUri(track, it) }
            fetchLyrics(track)
        } else {
            var track: Track = prevTrack
            if (track.art == null) artOf(md)?.let { track = track.copy(art = it) }
            NowPlayingStore.state.value =
                prev.copy(track = track, playing = playing, anchorPosMs = pos, anchorTime = at, speed = speed)
        }
    }

    private fun artOf(md: MediaMetadata): Bitmap? =
        (md.getBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART)
            ?: md.getBitmap(MediaMetadata.METADATA_KEY_ART)
            ?: md.getBitmap(MediaMetadata.METADATA_KEY_DISPLAY_ICON))?.limited()

    private fun artUriOf(md: MediaMetadata): String? =
        md.getString(MediaMetadata.METADATA_KEY_ALBUM_ART_URI)
            ?: md.getString(MediaMetadata.METADATA_KEY_ART_URI)
            ?: md.getString(MediaMetadata.METADATA_KEY_DISPLAY_ICON_URI)

    private fun loadArtUri(t: Track, uri: String) {
        scope?.launch {
            val bmp = withContext(Dispatchers.IO) { runCatching { decodeUri(uri) }.getOrNull() } ?: return@launch
            NowPlayingStore.state.update { cur ->
                val tr = cur.track
                if (tr != null && tr.key == t.key) cur.copy(track = tr.copy(art = bmp)) else cur
            }
        }
    }

    private fun decodeUri(s: String): Bitmap? {
        val uri = Uri.parse(s)
        val stream = if (uri.scheme == "http" || uri.scheme == "https") URL(s).openStream()
        else contentResolver.openInputStream(uri)
        return stream?.use { BitmapFactory.decodeStream(it) }?.limited()
    }

    private fun fetchLyrics(t: Track) {
        lyricsJob?.cancel()
        lyricsJob = scope?.launch {
            delay(METADATA_SETTLE_MS)
            val result = LyricsRepository.load(applicationContext, t)
            NowPlayingStore.state.update { cur ->
                if (cur.track?.key == t.key) cur.copy(lyrics = result) else cur
            }
        }
    }

    private fun isCharging(): Boolean {
        val i = registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        return (i?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0) != 0
    }

    private fun evaluateAutoStart() {
        val s = SettingsStore.value
        if (s.autoStart != AutoStart.CHARGING) return
        if (DisplayState.active.value || DisplayState.dismissed) return
        if (!isCharging()) return
        if (s.onlyWithMusic && !NowPlayingStore.state.value.active) return
        val km = getSystemService(KeyguardManager::class.java)
        if (km == null || !km.isKeyguardLocked) return
        runCatching { DisplayActivity.launch(this, s.autoStyle, auto = true) }
    }

    private companion object {
        const val METADATA_SETTLE_MS = 350L
    }
}
