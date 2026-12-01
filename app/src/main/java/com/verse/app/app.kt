package com.verse.app

import android.app.Application
import com.verse.app.data.SettingsStore

class VerseApp : Application() {
    override fun onCreate() {
        super.onCreate()
        SettingsStore.init(this)
    }
}
