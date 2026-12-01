package com.verse.app.data

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update

private inline fun <reified E : Enum<E>> SharedPreferences.enumOf(key: String, def: E): E =
    runCatching { enumValueOf<E>(getString(key, def.name) ?: def.name) }.getOrDefault(def)

object SettingsStore {
    private var prefs: SharedPreferences? = null
    private val _flow = MutableStateFlow(VerseSettings())
    val flow: StateFlow<VerseSettings> = _flow
    val value: VerseSettings get() = _flow.value

    fun init(context: Context) {
        if (prefs != null) return
        val p = context.applicationContext.getSharedPreferences("verse", Context.MODE_PRIVATE)
        prefs = p
        _flow.value = read(p)
    }

    fun update(change: (VerseSettings) -> VerseSettings) {
        _flow.update(change)
        prefs?.let { write(it, _flow.value) }
    }

    private fun read(p: SharedPreferences): VerseSettings {
        val d = VerseSettings()
        return VerseSettings(
            overlayEnabled = p.getBoolean("overlayEnabled", d.overlayEnabled),
            overlayOrientation = p.enumOf("overlayOrientation", d.overlayOrientation),
            animMode = p.enumOf("animMode", d.animMode),
            overlayScale = p.getFloat("overlayScale", d.overlayScale),
            overlayOpacity = p.getFloat("overlayOpacity", d.overlayOpacity),
            overlayCx = p.getFloat("overlayCx", d.overlayCx),
            overlayCy = p.getFloat("overlayCy", d.overlayCy),
            syncOffsetMs = p.getInt("syncOffsetMs", d.syncOffsetMs),
            autoStart = p.enumOf("autoStart", d.autoStart),
            autoStyle = p.enumOf("autoStyle", d.autoStyle),
            onlyWithMusic = p.getBoolean("onlyWithMusic", d.onlyWithMusic),
            clockFont = p.enumOf("clockFont", d.clockFont),
            use24h = p.getBoolean("use24h", d.use24h),
            brightness = p.getFloat("brightness", d.brightness),
            standbyBg = p.enumOf("standbyBg", d.standbyBg),
            standbyDim = p.getFloat("standbyDim", d.standbyDim),
            lockLandscape = p.getBoolean("lockLandscape", d.lockLandscape),
            aodDim = p.getFloat("aodDim", d.aodDim)
        )
    }

    private fun write(p: SharedPreferences, s: VerseSettings) {
        p.edit()
            .putBoolean("overlayEnabled", s.overlayEnabled)
            .putString("overlayOrientation", s.overlayOrientation.name)
            .putString("animMode", s.animMode.name)
            .putFloat("overlayScale", s.overlayScale)
            .putFloat("overlayOpacity", s.overlayOpacity)
            .putFloat("overlayCx", s.overlayCx)
            .putFloat("overlayCy", s.overlayCy)
            .putInt("syncOffsetMs", s.syncOffsetMs)
            .putString("autoStart", s.autoStart.name)
            .putString("autoStyle", s.autoStyle.name)
            .putBoolean("onlyWithMusic", s.onlyWithMusic)
            .putString("clockFont", s.clockFont.name)
            .putBoolean("use24h", s.use24h)
            .putFloat("brightness", s.brightness)
            .putString("standbyBg", s.standbyBg.name)
            .putFloat("standbyDim", s.standbyDim)
            .putBoolean("lockLandscape", s.lockLandscape)
            .putFloat("aodDim", s.aodDim)
            .apply()
    }
}
