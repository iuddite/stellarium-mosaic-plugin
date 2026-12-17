package app.carshelf.player

import android.app.Application

class CarShelfApp : Application() {
    override fun onCreate() {
        super.onCreate()
        startedAt = android.os.SystemClock.elapsedRealtime()
        Library.load(this)
        if (Prefs(this).serverUrl.isNotEmpty()) SyncWorker.schedulePeriodic(this)
    }

    companion object {
        /** When this process started – roughly when the car woke up. */
        @Volatile var startedAt = 0L
    }
}
