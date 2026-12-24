package io.github.leacoder0.tvslite.calls

import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.database.ContentObserver
import android.net.Uri
import android.os.Handler
import android.os.HandlerThread
import android.provider.CallLog
import android.provider.ContactsContract
import android.telephony.TelephonyCallback
import android.telephony.TelephonyManager
import io.github.leacoder0.tvslite.ble.ApacheCodec
import java.util.concurrent.Executor

/**
 * Phone side of the call alerts, alive only while the user enabled them (BikeService owns it).
 * - Call state: [TelephonyCallback.CallStateListener] (READ_PHONE_STATE).
 * - Incoming number: the PHONE_STATE broadcast's EXTRA_INCOMING_NUMBER (needs READ_CALL_LOG); the
 *   name from [ContactsContract.PhoneLookup] (READ_CONTACTS), else the number.
 * - New missed calls: [CallLog.Calls] TYPE = MISSED AND NEW = 1, refreshed by a ContentObserver.
 *
 * Privacy: numbers and names are only handed to [Sink.ringing] (bike-bound frames). Nothing here
 * logs or stores them. All work runs on one background thread.
 *
 * MissingPermission is suppressed because CallAlertSettings only starts this with all permissions
 * granted.
 */
@SuppressLint("MissingPermission")
class CallAlertMonitor(context: Context, private val sink: Sink) {
    interface Sink {
        fun ringing(text: String)
        fun ended()
        fun missedCalls(count: Int)
    }

    private val ctx = context.applicationContext
    private val thread = HandlerThread("call-alerts").apply { start() }
    private val handler = Handler(thread.looper)
    private val telephony = ctx.getSystemService(TelephonyManager::class.java)

    private var ringing = false
    private var number: String? = null
    private var announced = false
    private var lastMissed = -1
    private var started = false

    private val callback = object : TelephonyCallback(), TelephonyCallback.CallStateListener {
        override fun onCallStateChanged(state: Int) = onState(state)
    }

    /**
     * PHONE_STATE receiver. The deprecated EXTRA_INCOMING_NUMBER is still the only source of the
     * number for a non-dialer app. While ringing the broadcast is sent twice: without the number,
     * then with it (READ_CALL_LOG).
     */
    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val state = intent.getStringExtra(TelephonyManager.EXTRA_STATE)
            @Suppress("DEPRECATION")
            val incoming = intent.getStringExtra(TelephonyManager.EXTRA_INCOMING_NUMBER)
            if (state == TelephonyManager.EXTRA_STATE_RINGING) {
                if (!incoming.isNullOrBlank()) {
                    number = incoming
                    announce()
                }
            } else {
                number = null
            }
        }
    }

    private val observer = object : ContentObserver(handler) {
        override fun onChange(selfChange: Boolean) = refreshMissed()
    }

    /**
     * Registers the call-state callback, PHONE_STATE receiver and call-log observer. The receiver
     * is exported safely: PHONE_STATE is a protected system broadcast, only the system can send it.
     */
    fun start() = handler.post {
        if (started) return@post
        started = true
        try {
            telephony?.registerTelephonyCallback(Executor { handler.post(it) }, callback)
        } catch (_: SecurityException) {
        }
        ctx.registerReceiver(
            receiver, IntentFilter(TelephonyManager.ACTION_PHONE_STATE_CHANGED), null, handler, Context.RECEIVER_EXPORTED,
        )
        try {
            ctx.contentResolver.registerContentObserver(CallLog.Calls.CONTENT_URI, true, observer)
        } catch (_: SecurityException) {
        }
        refreshMissed()
    }

    /** Unregisters everything, stops any caller frames and resets the missed count to 0. */
    fun close() {
        handler.post {
            if (started) {
                started = false
                runCatching { telephony?.unregisterTelephonyCallback(callback) }
                runCatching { ctx.unregisterReceiver(receiver) }
                runCatching { ctx.contentResolver.unregisterContentObserver(observer) }
            }
            if (announced) sink.ended()
            ringing = false; number = null; announced = false
            sink.missedCalls(0)
            lastMissed = -1
            thread.quitSafely()
        }
    }

    /** Any state other than RINGING is OFFHOOK (answered) or IDLE (ended, rejected, missed). */
    private fun onState(state: Int) {
        when (state) {
            TelephonyManager.CALL_STATE_RINGING -> {
                ringing = true
                announce()
            }
            else -> {
                if (announced) sink.ended()
                ringing = false; number = null; announced = false
                refreshMissed()
            }
        }
    }

    /** Ringing and the number is known (the two events arrive in either order). */
    private fun announce() {
        val n = number ?: return
        if (!ringing || announced) return
        announced = true
        sink.ringing(ApacheCodec.callerText(lookupName(n), n))
    }

    /** Contact name for [number]; null on SecurityException or provider errors, so the caller falls back to the number. */
    private fun lookupName(number: String): String? = try {
        val uri = Uri.withAppendedPath(ContactsContract.PhoneLookup.CONTENT_FILTER_URI, Uri.encode(number))
        ctx.contentResolver.query(uri, arrayOf(ContactsContract.PhoneLookup.DISPLAY_NAME), null, null, null)
            ?.use { c -> if (c.moveToFirst()) c.getString(0) else null }
    } catch (_: Exception) {
        null
    }

    private fun refreshMissed() {
        val count = try {
            ctx.contentResolver.query(
                CallLog.Calls.CONTENT_URI,
                arrayOf(CallLog.Calls._ID),
                "${CallLog.Calls.TYPE} = ? AND ${CallLog.Calls.NEW} = ?",
                arrayOf(CallLog.Calls.MISSED_TYPE.toString(), "1"),
                null,
            )?.use { it.count } ?: 0
        } catch (_: Exception) {
            0
        }
        val clamped = ApacheCodec.clampMissedCalls(count)
        if (clamped != lastMissed) {
            lastMissed = clamped
            sink.missedCalls(clamped)
        }
    }
}
