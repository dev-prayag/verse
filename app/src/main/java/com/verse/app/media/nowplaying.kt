package com.verse.app.media

import android.graphics.Bitmap
import android.media.session.MediaController
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import com.verse.app.data.LyricLine
import com.verse.app.data.LyricsState
import com.verse.app.data.spreadWords
import kotlinx.coroutines.flow.MutableStateFlow
import kotlin.math.max

data class Track(
    val key: String,
    val title: String,
    val artist: String,
    val album: String,
    val durationMs: Long,
    val art: Bitmap?,
    val pkg: String
)

data class NowPlaying(
    val track: Track? = null,
    val playing: Boolean = false,
    val anchorPosMs: Long = 0L,
    val anchorTime: Long = 0L,
    val speed: Float = 1f,
    val lyrics: LyricsState = LyricsState.Idle
) {
    val active: Boolean get() = track != null

    fun positionMs(now: Long = SystemClock.elapsedRealtime()): Long {
        val raw = if (playing) anchorPosMs + ((now - anchorTime) * speed).toLong() else anchorPosMs
        val dur = track?.durationMs ?: 0L
        return if (dur > 0L) raw.coerceIn(0L, dur) else max(raw, 0L)
    }
}

object NowPlayingStore {
    private const val DEMO_LENGTH_MS = 30_000L
    private const val DEMO_HOLD_MS = 31_000L

    private val demoScript = listOf(
        Triple(1_500L, "The city hums beneath the rain", 3_400L),
        Triple(5_500L, "Neon rivers in my veins", 3_400L),
        Triple(9_500L, "I follow every light you leave", 3_600L),
        Triple(13_500L, "Until the dark forgets my name", 3_600L),
        Triple(18_000L, "Hold on, hold on, we're almost home", 4_000L),
        Triple(22_500L, "Singing to the static glow", 4_000L)
    )

    val state = MutableStateFlow(NowPlaying())

    @Volatile var controller: MediaController? = null
    @Volatile var demoUntil = 0L
    var refresh: (() -> Unit)? = null

    private val handler = Handler(Looper.getMainLooper())
    private val endDemoRunnable = Runnable { endDemo() }

    fun prev() {
        controller?.transportControls?.skipToPrevious()
    }

    fun next() {
        controller?.transportControls?.skipToNext()
    }

    fun togglePlay() {
        val c = controller ?: return
        if (state.value.playing) c.transportControls.pause() else c.transportControls.play()
    }

    fun startDemo() {
        val now = SystemClock.elapsedRealtime()
        demoUntil = now + DEMO_HOLD_MS
        val track = Track("demo", "Neon Tide", "Aurora Keys", "Demo", DEMO_LENGTH_MS, null, "demo")
        state.value = NowPlaying(track, true, 0L, now, 1f, demoLyrics())
        handler.removeCallbacks(endDemoRunnable)
        handler.postDelayed(endDemoRunnable, DEMO_HOLD_MS)
    }

    fun endDemo() {
        handler.removeCallbacks(endDemoRunnable)
        if (demoUntil == 0L) return
        demoUntil = 0L
        state.value = NowPlaying()
        refresh?.invoke()
    }

    private fun demoLyrics(): LyricsState {
        val lines = demoScript.map { (start, text, sing) ->
            LyricLine(start, text, spreadWords(text, start, sing))
        }
        return LyricsState.Ready(lines + LyricLine(27_000L, "", emptyList()))
    }
}

object DisplayState {
    val active = MutableStateFlow(false)
    val tick = MutableStateFlow(0)
    @Volatile var dismissed = false
}

fun Bitmap.limited(maxSide: Int = 512): Bitmap {
    val m = max(width, height)
    if (m <= maxSide) return this
    val f = maxSide.toFloat() / m
    return Bitmap.createScaledBitmap(
        this,
        (width * f).toInt().coerceAtLeast(1),
        (height * f).toInt().coerceAtLeast(1),
        true
    )
}
