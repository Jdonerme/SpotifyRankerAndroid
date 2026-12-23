package com.example

import android.app.Application
import com.example.domain.HistorySyncWorker
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

class SpotifyRankerApp : Application() {
    lateinit var container: AppContainer
        private set

    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onCreate() {
        super.onCreate()
        container = AppContainer(this)
        appScope.launch {
            val interval = runCatching { container.settingsStore.current().backgroundSyncMinutes }
                .getOrDefault(com.example.data.store.AppSettings.DEFAULT_BACKGROUND_SYNC_MINUTES)
            HistorySyncWorker.schedulePeriodic(this@SpotifyRankerApp, interval)
        }
    }
}
