package com.aiutil.videoplayer

import android.app.Application
import com.aiutil.videoplayer.ai.OnDeviceModelManager
import com.aiutil.videoplayer.data.BookmarkStore
import com.aiutil.videoplayer.data.PlaybackHistoryStore
import com.aiutil.videoplayer.data.SettingsStore
import com.aiutil.videoplayer.update.AppUpdater
import java.io.File

class App : Application() {

    override fun onCreate() {
        super.onCreate()
        instance = this
        settings = SettingsStore(this)
        history = PlaybackHistoryStore(this)
        bookmarks = BookmarkStore(File(filesDir, "bookmarks.json"))
        updater = AppUpdater(applicationContext)
        OnDeviceModelManager.refreshState(this)
        if (settings.settings.value.autoCheckUpdateOnLaunch) {
            updater.checkForUpdate(silentIfUpToDate = true)
        }
    }

    companion object {
        lateinit var instance: App
            private set

        lateinit var settings: SettingsStore
            private set

        lateinit var history: PlaybackHistoryStore
            private set

        lateinit var bookmarks: BookmarkStore
            private set

        lateinit var updater: AppUpdater
            private set
    }
}
