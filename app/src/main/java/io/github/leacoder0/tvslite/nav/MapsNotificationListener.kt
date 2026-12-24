package io.github.leacoder0.tvslite.nav

import android.app.NotificationManager
import android.content.ComponentName
import android.content.Context
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification

/**
 * Notification access for navigation. Google Maps notifications go to [NavBridge] while
 * "Navigation on cluster" is on and to [MapsCapture] while the capture debug switch is on (both
 * may be on); otherwise everything is ignored. Never logs notification content.
 */
class MapsNotificationListener : NotificationListenerService() {
    override fun onNotificationPosted(sbn: StatusBarNotification) {
        if (sbn.packageName != MapsCapture.MAPS_PACKAGE) return
        if (NavBridge.enabled.value) NavBridge.onEvent(sbn, removed = false)
        if (MapsCapture.enabled.value) MapsCapture.onEvent("posted", sbn)
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification) {
        if (sbn.packageName != MapsCapture.MAPS_PACKAGE) return
        if (NavBridge.enabled.value) NavBridge.onEvent(sbn, removed = true)
        if (MapsCapture.enabled.value) MapsCapture.onEvent("removed", sbn)
    }

    companion object {
        fun component(context: Context) = ComponentName(context, MapsNotificationListener::class.java)

        fun isAccessGranted(context: Context): Boolean =
            context.getSystemService(NotificationManager::class.java).isNotificationListenerAccessGranted(component(context))
    }
}
