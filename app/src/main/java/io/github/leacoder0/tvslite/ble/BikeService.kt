package io.github.leacoder0.tvslite.ble

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import android.util.Log
import io.github.leacoder0.tvslite.calls.CallAlertMonitor
import io.github.leacoder0.tvslite.calls.CallAlertSettings
import io.github.leacoder0.tvslite.data.Rides
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.sample
import kotlinx.coroutines.launch

/**
 * Foreground service (type connectedDevice) that keeps the process, and so [BikeRepository]'s
 * connection, alive while riding. Shows live speed / fuel in an ongoing notification. Stopped once
 * the bike has been away [LinkSupervisor.PARK_AFTER_MS] (parked) if it has a companion association;
 * the next session or CDM presence starts it again.
 */
class BikeService : Service() {
    companion object {
        private const val TAG = "BikeService"
        private const val CHANNEL_ID = "bike_link"
        private const val NOTIFICATION_ID = 1
        private const val ACTION_DISCONNECT = "io.github.leacoder0.tvslite.ble.DISCONNECT"

        /** Failures are logged, not thrown: ForegroundServiceStartNotAllowedException when backgrounded. */
        fun start(context: Context) {
            try {
                context.startForegroundService(Intent(context, BikeService::class.java))
            } catch (e: Exception) {
                Log.w(TAG, "Cannot start foreground service", e)
            }
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, BikeService::class.java))
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var observing = false
    /** Non-null while call alerts are enabled (CallAlertSettings) and the service runs. */
    private var callMonitor: CallAlertMonitor? = null

    override fun onBind(intent: Intent?): IBinder? = null

    /**
     * startForeground throws SecurityException if BLUETOOTH_CONNECT is not granted (API 34+); the
     * service then stops. Not sticky: CDM presence (BikePresenceService) restarts it when the bike
     * appears.
     */
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_DISCONNECT) {
            BikeRepository.disconnect()
            return START_NOT_STICKY
        }
        createChannel()
        try {
            startForeground(NOTIFICATION_ID, build(text(BikeRepository.state.value)), ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
        } catch (e: Exception) {
            Log.w(TAG, "startForeground failed", e)
            stopSelf()
            return START_NOT_STICKY
        }
        if (!observing) {
            observing = true
            Rides.startRecording()
            scope.launch {
                @OptIn(kotlinx.coroutines.FlowPreview::class)
                BikeRepository.state
                    .map { text(it) }
                    .distinctUntilChanged()
                    .sample(1_000)
                    .collect { getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, build(it)) }
            }
            scope.launch {
                CallAlertSettings.revalidate(this@BikeService)
                CallAlertSettings.enabled.collect { on -> if (on) startCallAlerts() else stopCallAlerts() }
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        scope.cancel()
        stopCallAlerts()
        if (observing) Rides.stopRecording()
        super.onDestroy()
    }

    private fun startCallAlerts() {
        if (callMonitor != null) return
        callMonitor = CallAlertMonitor(this, object : CallAlertMonitor.Sink {
            override fun ringing(text: String) = BikeRepository.sendCaller(text)
            override fun ended() = BikeRepository.stopCaller()
            override fun missedCalls(count: Int) = BikeRepository.setMissedCalls(count)
        }).also { it.start() }
    }

    /** Off: no caller frames and `5B 4A` [10] back to 0, exactly as before call alerts existed. */
    private fun stopCallAlerts() {
        callMonitor?.close()
        callMonitor = null
    }

    private fun createChannel() {
        val nm = getSystemService(NotificationManager::class.java)
        if (nm.getNotificationChannel(CHANNEL_ID) == null) {
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "Bike connection", NotificationManager.IMPORTANCE_LOW).apply {
                    description = "Live link to the motorcycle cluster"
                    setShowBadge(false)
                },
            )
        }
    }

    private fun text(s: BikeState): Pair<String, String> {
        val title = when (val c = s.connection) {
            ConnectionStatus.Connected -> "Connected to ${s.deviceName ?: s.mac ?: "bike"}"
            ConnectionStatus.WaitingForData -> "Waiting for bike data…"
            ConnectionStatus.AwaitingBike -> "Bike off — reconnects automatically"
            ConnectionStatus.Scanning -> "Searching for bike…"
            ConnectionStatus.Connecting -> "Connecting…"
            ConnectionStatus.Idle -> "Idle"
            is ConnectionStatus.Disconnected -> "Disconnected: ${c.reason}"
        }
        val speed = s.main?.speedKmh?.let { "$it km/h" } ?: "— km/h"
        val fuel = s.main?.fuelRaw?.let { "fuel $it %?" } ?: "fuel —"
        return title to "$speed · $fuel"
    }

    private fun build(content: Pair<String, String>): Notification {
        val (title, body) = content
        val launch = packageManager.getLaunchIntentForPackage(packageName)?.let {
            PendingIntent.getActivity(this, 0, it, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        }
        val disconnect = PendingIntent.getService(
            this, 1, Intent(this, BikeService::class.java).setAction(ACTION_DISCONNECT),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .setContentTitle(title)
            .setContentText(body)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(launch)
            .addAction(Notification.Action.Builder(null, "Disconnect", disconnect).build())
            .build()
    }
}
