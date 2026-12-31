package me.vwave.onefinder

import android.app.Application
import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob

class OneFinderApp : Application() {
    lateinit var tracker: TrackerController
        private set

    override fun onCreate() {
        super.onCreate()
        val alerts = Alerts(this)
        tracker = TrackerController(
            context = this,
            store = TrackerStore(this),
            alerts = alerts,
            places = Places(this),
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate),
        )
    }
}

val Context.trackerController: TrackerController
    get() = (applicationContext as OneFinderApp).tracker
