package com.example

import android.app.Application
import com.example.domain.HistorySyncWorker

class SpotifyRankerApp : Application() {
    lateinit var container: AppContainer
        private set

    override fun onCreate() {
        super.onCreate()
        container = AppContainer(this)
        HistorySyncWorker.schedulePeriodic(this)
    }
}
