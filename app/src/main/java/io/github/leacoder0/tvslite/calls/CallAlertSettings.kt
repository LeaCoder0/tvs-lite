package io.github.leacoder0.tvslite.calls

import android.Manifest
import android.content.Context
import android.content.SharedPreferences
import android.content.pm.PackageManager
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * The "Call alerts on cluster" opt-in. Off by default. It is on only while the user enabled it and
 * all of [PERMISSIONS] are granted; a denial (or a later revocation) turns it off with a [reason].
 */
object CallAlertSettings {
    private const val PREFS = "call_alerts"
    private const val KEY_ENABLED = "enabled"

    /** Call state, the incoming number (PHONE_STATE extra), missed-call count, contact names. */
    val PERMISSIONS = arrayOf(
        Manifest.permission.READ_PHONE_STATE,
        Manifest.permission.READ_CALL_LOG,
        Manifest.permission.READ_CONTACTS,
    )

    private val LABELS = mapOf(
        Manifest.permission.READ_PHONE_STATE to "Phone",
        Manifest.permission.READ_CALL_LOG to "Call logs",
        Manifest.permission.READ_CONTACTS to "Contacts",
    )

    private lateinit var prefs: SharedPreferences

    private val _enabled = MutableStateFlow(false)
    val enabled: StateFlow<Boolean> = _enabled.asStateFlow()

    /** Why call alerts are off although the user asked for them; null = nothing to report. */
    private val _reason = MutableStateFlow<String?>(null)
    val reason: StateFlow<String?> = _reason.asStateFlow()

    @Synchronized
    fun init(context: Context) {
        if (::prefs.isInitialized) return
        prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        _enabled.value = prefs.getBoolean(KEY_ENABLED, false)
        revalidate(context)
    }

    fun missing(context: Context): List<String> =
        PERMISSIONS.filter { context.checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }

    /** The user turned the switch off. */
    fun disable() {
        _reason.value = null
        save(false)
    }

    /** Result of the runtime permission request made when the user turned the switch on. */
    fun onPermissionResult(context: Context) {
        val denied = missing(context)
        if (denied.isEmpty()) {
            _reason.value = null
            save(true)
        } else {
            _reason.value = "Off: ${labels(denied)} permission denied. " +
                "Allow it in Android Settings > Apps > TVS Lite > Permissions, then turn this on again."
            save(false)
        }
    }

    /** A permission revoked in system settings turns call alerts off (checked at start and on screen). */
    fun revalidate(context: Context) {
        if (!_enabled.value) return
        val denied = missing(context)
        if (denied.isEmpty()) return
        _reason.value = "Turned off: ${labels(denied)} permission was revoked."
        save(false)
    }

    private fun labels(perms: List<String>) = perms.joinToString(", ") { LABELS[it] ?: it.substringAfterLast('.') }

    private fun save(on: Boolean) {
        prefs.edit().putBoolean(KEY_ENABLED, on).apply()
        _enabled.value = on
    }
}
