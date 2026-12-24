package io.github.leacoder0.tvslite.ble

import android.companion.AssociationInfo
import android.companion.CompanionDeviceService
import android.companion.DevicePresenceEvent
import android.os.Build
import android.util.Log
import androidx.annotation.RequiresApi

/**
 * Bound by the system when the associated bike appears (CDM presence, [CompanionPairing]). Starts
 * [BikeService] and the autoConnect link unless the user disconnected; [BikeRepository.autoConnect]
 * owns that gate and ignores any device but the remembered bike.
 *
 * All three callback generations funnel into [appeared]; a duplicate is a no-op (an open or
 * pending link is never disturbed by an automatic start).
 */
class BikePresenceService : CompanionDeviceService() {
    private companion object {
        const val TAG = "BikePresence"
    }

    private fun appeared(mac: String?) {
        val started = BikeRepository.autoConnect(mac)
        Log.i(TAG, "bike appeared ($mac): ${if (started) "connecting" else "ignored (intent off / not the bike)"}")
    }

    /** API 31-32. */
    @Deprecated("Replaced by onDeviceAppeared(AssociationInfo) on API 33")
    override fun onDeviceAppeared(address: String) = appeared(address)

    /** API 33-35. */
    @Deprecated("Replaced by onDevicePresenceEvent on API 36")
    override fun onDeviceAppeared(associationInfo: AssociationInfo) =
        appeared(associationInfo.deviceMacAddress?.toString())

    /**
     * API 36 (ObservingDevicePresenceRequest). Disappearance is ignored: the pending autoConnect
     * link waits for the bike by itself.
     */
    @RequiresApi(Build.VERSION_CODES.BAKLAVA)
    override fun onDevicePresenceEvent(event: DevicePresenceEvent) {
        when (event.event) {
            DevicePresenceEvent.EVENT_BLE_APPEARED, DevicePresenceEvent.EVENT_BT_CONNECTED ->
                appeared(CompanionPairing.macOf(this, event.associationId))
            else -> Unit
        }
    }
}
