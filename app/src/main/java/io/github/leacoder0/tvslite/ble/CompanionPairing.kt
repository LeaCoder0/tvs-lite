package io.github.leacoder0.tvslite.ble

import android.bluetooth.le.ScanFilter
import android.companion.AssociationInfo
import android.companion.AssociationRequest
import android.companion.BluetoothDeviceFilter
import android.companion.BluetoothLeDeviceFilter
import android.companion.CompanionDeviceManager
import android.companion.ObservingDevicePresenceRequest
import android.content.Context
import android.content.IntentSender
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
import androidx.annotation.RequiresApi
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Companion Device Manager association for the remembered bike, and presence observing, so
 * [BikePresenceService] is woken when the bike powers on (even after the app was swiped away or
 * the phone rebooted; the system persists both).
 *
 * The association dialog needs an Activity: [associate] hands its IntentSender to [pending],
 * which MainActivity launches with StartIntentSenderForResult and reports back via [onDialogResult].
 */
object CompanionPairing {
    private const val TAG = "CompanionPairing"

    private val _associated = MutableStateFlow(false)
    /** The remembered bike has a CDM association (last [refresh]). */
    val associated: StateFlow<Boolean> = _associated.asStateFlow()

    private val _pending = MutableSharedFlow<IntentSender>(extraBufferCapacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    /** Association dialogs to launch from the foreground Activity. */
    val pending: SharedFlow<IntentSender> = _pending.asSharedFlow()

    private val _setupRequests = MutableSharedFlow<Unit>(extraBufferCapacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    /** "Set up auto-connect" taps; MainActivity answers with [associate] on its own context. */
    val setupRequests: SharedFlow<Unit> = _setupRequests.asSharedFlow()

    fun requestSetup() { _setupRequests.tryEmit(Unit) }

    fun isSupported(ctx: Context): Boolean =
        ctx.packageManager.hasSystemFeature(PackageManager.FEATURE_COMPANION_DEVICE_SETUP)

    private fun cdm(ctx: Context): CompanionDeviceManager? =
        if (isSupported(ctx)) ctx.getSystemService(CompanionDeviceManager::class.java) else null

    /** Re-reads the association for [mac] and (idempotently) makes sure presence is observed. */
    fun refresh(ctx: Context, mac: String?) {
        val ok = mac != null && cdm(ctx)?.let { isAssociated(it, mac) } == true
        _associated.value = ok
        if (ok) startObserving(ctx, checkNotNull(mac))
    }

    /** [mac] has a companion association (fresh CDM query, unlike [associated]). */
    fun isAssociated(ctx: Context, mac: String): Boolean = cdm(ctx)?.let { isAssociated(it, mac) } == true

    private fun isAssociated(cdm: CompanionDeviceManager, mac: String): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) association(cdm, mac) != null
        else @Suppress("DEPRECATION") cdm.associations.any { it.equals(mac, ignoreCase = true) }

    @RequiresApi(Build.VERSION_CODES.TIRAMISU)
    private fun association(cdm: CompanionDeviceManager, mac: String): AssociationInfo? =
        cdm.myAssociations.firstOrNull { it.deviceMacAddress?.toString().equals(mac, ignoreCase = true) }

    /** MAC of association [id], for presence events that carry only the id. */
    @RequiresApi(Build.VERSION_CODES.TIRAMISU)
    fun macOf(ctx: Context, id: Int): String? =
        cdm(ctx)?.myAssociations?.firstOrNull { it.id == id }?.deviceMacAddress?.toString()?.uppercase()

    /**
     * Exact-MAC request (never a name match). The LE filter matches the bike's
     * advertisements; the classic address filter also lets the chooser match it as a bonded
     * device in case the bike does not advertise while it is connected to us.
     */
    private fun request(mac: String): AssociationRequest =
        AssociationRequest.Builder()
            .addDeviceFilter(
                BluetoothLeDeviceFilter.Builder()
                    .setScanFilter(ScanFilter.Builder().setDeviceAddress(mac).build())
                    .build(),
            )
            .addDeviceFilter(BluetoothDeviceFilter.Builder().setAddress(mac).build())
            .setSingleDevice(true)
            .build()

    /**
     * Starts the association; the dialog is delivered on [pending]. Call with an Activity context.
     * API 31-32 deliver the dialog through the deprecated onDeviceFound.
     */
    fun associate(ctx: Context, mac: String, onError: (String) -> Unit) {
        val cdm = cdm(ctx) ?: return onError("Companion devices are not supported on this phone")
        val callback = object : CompanionDeviceManager.Callback() {
            override fun onAssociationPending(intentSender: IntentSender) { _pending.tryEmit(intentSender) }

            @Suppress("OVERRIDE_DEPRECATION")
            override fun onDeviceFound(intentSender: IntentSender) { _pending.tryEmit(intentSender) }

            override fun onAssociationCreated(associationInfo: AssociationInfo) { onAssociated(ctx, mac) }

            override fun onFailure(error: CharSequence?) {
                Log.w(TAG, "associate failed: $error")
                onError(error?.toString() ?: "Association failed")
            }
        }
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                cdm.associate(request(mac), ctx.mainExecutor, callback)
            } else {
                @Suppress("DEPRECATION")
                cdm.associate(request(mac), callback, null)
            }
        } catch (e: RuntimeException) {
            Log.w(TAG, "associate threw", e)
            onError(e.message ?: "Association failed")
        }
    }

    /** Dialog result. On API 31-32 a RESULT_OK is the only signal that the association exists. */
    fun onDialogResult(ctx: Context, mac: String, ok: Boolean) {
        if (ok) onAssociated(ctx, mac) else refresh(ctx, mac)
    }

    private fun onAssociated(ctx: Context, mac: String) {
        startObserving(ctx, mac)
        refresh(ctx, mac)
    }

    /** Failures (DeviceNotAssociatedException, SecurityException) are logged, not thrown. */
    private fun startObserving(ctx: Context, mac: String) {
        val cdm = cdm(ctx) ?: return
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.BAKLAVA) {
                val id = association(cdm, mac)?.id ?: return
                cdm.startObservingDevicePresence(ObservingDevicePresenceRequest.Builder().setAssociationId(id).build())
            } else {
                @Suppress("DEPRECATION")
                cdm.startObservingDevicePresence(mac)
            }
        } catch (e: Exception) {
            Log.w(TAG, "startObservingDevicePresence failed", e)
        }
    }

    /** Forget: stop observing and remove the association for [mac]. */
    fun forget(ctx: Context, mac: String) {
        val cdm = cdm(ctx) ?: return
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                val info = association(cdm, mac)
                if (info != null) {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.BAKLAVA) {
                        cdm.stopObservingDevicePresence(ObservingDevicePresenceRequest.Builder().setAssociationId(info.id).build())
                    } else {
                        @Suppress("DEPRECATION")
                        cdm.stopObservingDevicePresence(mac)
                    }
                    cdm.disassociate(info.id)
                }
            } else {
                @Suppress("DEPRECATION")
                if (cdm.associations.any { it.equals(mac, ignoreCase = true) }) {
                    cdm.stopObservingDevicePresence(mac)
                    cdm.disassociate(mac)
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "forget failed", e)
        }
        _associated.value = false
    }
}
