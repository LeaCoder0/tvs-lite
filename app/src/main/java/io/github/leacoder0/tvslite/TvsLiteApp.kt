package io.github.leacoder0.tvslite

import android.app.Application
import io.github.leacoder0.tvslite.ble.BikeRepository
import io.github.leacoder0.tvslite.calls.CallAlertSettings
import io.github.leacoder0.tvslite.cloud.CloudRepository
import io.github.leacoder0.tvslite.data.Rides
import io.github.leacoder0.tvslite.nav.MapsCapture
import io.github.leacoder0.tvslite.nav.NavBridge
import io.github.leacoder0.tvslite.settings.BikeSettings

class TvsLiteApp : Application() {
    /**
     * Init order matters: [BikeSettings] comes after [Rides] (history DB) and [BikeRepository]
     * (overspeed byte). [Rides.backfill] runs the fuel / refuel backfill off the main thread.
     */
    override fun onCreate() {
        super.onCreate()
        BikeRepository.init(this)
        CloudRepository.init(this)
        Rides.init(this)
        Rides.backfill()
        BikeSettings.init(this)
        CallAlertSettings.init(this)
        MapsCapture.init(this)
        NavBridge.init(this)
    }
}
