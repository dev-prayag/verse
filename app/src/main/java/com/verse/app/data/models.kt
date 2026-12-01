package com.verse.app.data

data class LyricWord(
    val text: String,
    val startMs: Long,
    val endMs: Long,
    val joined: Boolean = false
)

data class LyricLine(val startMs: Long, val text: String, val words: List<LyricWord>)

sealed interface LyricsState {
    data object Idle : LyricsState
    data object Loading : LyricsState
    data object Missing : LyricsState
    data class Unsynced(val lines: List<String>, val durationMs: Long) : LyricsState
    data class Ready(val lines: List<LyricLine>) : LyricsState
}

enum class AnimMode(val label: String) {
    SWEEP("Word sweep"), POP("Pop"), GLOW("Glow"), BOUNCE("Bounce"), BLUR("Blur reveal")
}

enum class OverlayOrientation(val label: String) { HORIZONTAL("Horizontal"), VERTICAL("Vertical") }

enum class AutoStart(val label: String) { OFF("Off"), CHARGING("While charging") }

enum class DisplayStyle(val label: String) { STANDBY("Standby"), AOD("Always-on") }

enum class StandbyBg(val label: String) { BLACK("Pure black"), ALBUM("Album glow") }

enum class ClockFont(val label: String, val family: String) {
    MODERN("Modern", "sans-serif-medium"),
    LIGHT("Light", "sans-serif-light"),
    THIN("Thin", "sans-serif-thin"),
    CONDENSED("Condensed", "sans-serif-condensed"),
    SERIF("Serif", "serif"),
    MONO("Mono", "monospace")
}

data class VerseSettings(
    val overlayEnabled: Boolean = true,
    val overlayOrientation: OverlayOrientation = OverlayOrientation.HORIZONTAL,
    val animMode: AnimMode = AnimMode.SWEEP,
    val overlayScale: Float = 1f,
    val overlayOpacity: Float = 0.85f,
    val overlayCx: Float = 0.5f,
    val overlayCy: Float = 0.065f,
    val syncOffsetMs: Int = 0,
    val autoStart: AutoStart = AutoStart.OFF,
    val autoStyle: DisplayStyle = DisplayStyle.STANDBY,
    val onlyWithMusic: Boolean = true,
    val clockFont: ClockFont = ClockFont.MODERN,
    val use24h: Boolean = false,
    val brightness: Float = 0.2f,
    val standbyBg: StandbyBg = StandbyBg.BLACK,
    val standbyDim: Float = 0.35f,
    val lockLandscape: Boolean = true,
    val aodDim: Float = 0.45f
)

fun spreadWords(text: String, startMs: Long, singMs: Long): List<LyricWord> {
    val parts = text.split(' ').filter { it.isNotEmpty() }
    if (parts.isEmpty()) return emptyList()
    val units = parts.sumOf { it.length + 2 }
    var t = startMs.toDouble()
    return parts.map { p ->
        val d = singMs.toDouble() * (p.length + 2) / units
        LyricWord(p, t.toLong(), (t + d).toLong()).also { t += d }
    }
}
