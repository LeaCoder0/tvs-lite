package io.github.leacoder0.tvslite.nav

import android.content.Context
import android.content.SharedPreferences
import android.location.LocationManager
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.service.notification.StatusBarNotification
import io.github.leacoder0.tvslite.ble.BikeRepository
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.time.ZoneId

/**
 * Cluster cadence for navigation (report §11.2/§11.4). Pure Kotlin, clock- and scheduler-injected,
 * single-threaded (BikeConnection's handler thread), like CallAlertMachine.
 * - A navigating state is sent on change and re-sent every [RESEND_MS] (stock Timer(0, 400)); each
 *   `5A 4E` is followed [TEXT_DELAY_MS] later by its `5B 4F` instruction text (stock delay(400)).
 *   Within 50 m of the destination each tick first sends `5B 4C` "Dst. Arrived".
 * - STARTING sends nothing (stock waits for the first route progress).
 * - ENDED (or [stop]) runs the end sequence once frames were sent: the 0x22 "destination reached"
 *   frame, then [END_FRAME_DELAY_MS] later the all-zero `5A 4E` (stock destinationReached ->
 *   delay(2000) -> finish -> sendEndNavigationArray).
 * - Nothing is sent unless the bike is live; live again resumes the current state.
 */
class NavCadence(
    private val scheduler: Scheduler,
    private val noGps: () -> Boolean,
    private val out: (ByteArray) -> Unit,
) {
    companion object {
        const val RESEND_MS = 400L
        const val TEXT_DELAY_MS = 400L
        const val END_FRAME_DELAY_MS = 2_000L
    }

    fun interface Cancellable {
        fun cancel()
    }

    fun interface Scheduler {
        fun schedule(delayMs: Long, task: () -> Unit): Cancellable
    }

    /** The state being shown; null = no navigation. */
    var current: NavState? = null
        private set
    private var live = false
    /** Frames of the current navigation reached the queue (so an end sequence is owed). */
    private var sentAny = false
    private var tick: Cancellable? = null
    private val texts = LinkedHashSet<Cancellable>()
    private var endTask: Cancellable? = null

    val ending: Boolean get() = endTask != null

    /** STARTING keeps whatever is shown; nothing new to send. */
    fun onState(s: NavState) {
        when (s.phase) {
            NavPhase.ENDED -> end()
            NavPhase.STARTING -> {}
            else -> {
                cancelEnd()
                val changed = s != current
                current = s
                if (live && (changed || tick == null)) send()
            }
        }
    }

    /** Going not-live also cancels a pending end: the cluster is gone, so there is nothing to clear. */
    fun onLive(isLive: Boolean) {
        if (isLive == live) return
        live = isLive
        if (live) {
            if (current != null) send()
        } else {
            cancelSends()
            cancelEnd()
        }
    }

    /** The user turned the feature off: clear the cluster as on a normal end. */
    fun stop() = end()

    /** Stock order: branch 5 writes `5B 4C` synchronously before the tick's `5A 4E`. */
    private fun send() {
        val s = current ?: return
        cancelTick()
        if (NavFrameBuilder.isNearDestination(s)) out(NavFrameBuilder.arrivedTextFrame())
        out(NavFrameBuilder.navFrame(s, noGps()))
        sentAny = true
        val text = NavFrameBuilder.instructionFrame(s.instructionText)
        var c: Cancellable? = null
        c = scheduler.schedule(TEXT_DELAY_MS) {
            c?.let(texts::remove)
            if (live) out(text)
        }
        texts += c
        tick = scheduler.schedule(RESEND_MS) {
            tick = null
            if (live) send()
        }
    }

    private fun end() {
        cancelSends()
        val owed = sentAny && current != null
        current = null
        sentAny = false
        if (!owed || !live) return
        out(NavFrameBuilder.destinationReachedFrame())
        endTask = scheduler.schedule(END_FRAME_DELAY_MS) {
            endTask = null
            if (live) out(NavFrameBuilder.endFrame())
        }
    }

    private fun cancelTick() {
        tick?.cancel()
        tick = null
    }

    private fun cancelSends() {
        cancelTick()
        texts.forEach { it.cancel() }
        texts.clear()
    }

    private fun cancelEnd() {
        endTask?.cancel()
        endTask = null
    }
}

/**
 * "Navigation on cluster" (opt-in, default off): Google Maps notification -> [MapsNavTracker] ->
 * BikeRepository -> [NavCadence] on the BLE thread. Notification content never reaches logcat;
 * the bike frames that carry text are redacted in the raw log (ApacheCodec.logHex).
 */
object NavBridge {
    private const val PREFS = "nav_bridge"
    private const val KEY_ENABLED = "enabled"
    private const val POLL_MS = 500L

    private lateinit var app: Context
    private lateinit var prefs: SharedPreferences
    private val handler: Handler by lazy { Handler(HandlerThread("maps-nav").apply { start() }.looper) }

    private val _enabled = MutableStateFlow(false)
    val enabled: StateFlow<Boolean> = _enabled.asStateFlow()

    /** Phase of the tracked navigation (no content), for the setup card. */
    private val _phase = MutableStateFlow<NavPhase?>(null)
    val phase: StateFlow<NavPhase?> = _phase.asStateFlow()

    /** Used on the maps-nav thread only, like [polling] and [lastNoGps]. */
    private var tracker = MapsNavTracker()
    private var polling = false
    private var lastNoGps: Boolean? = null

    @Synchronized
    fun init(context: Context) {
        if (::prefs.isInitialized) return
        app = context.applicationContext
        prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        _enabled.value = prefs.getBoolean(KEY_ENABLED, false)
    }

    fun setEnabled(on: Boolean) {
        if (on == _enabled.value) return
        prefs.edit().putBoolean(KEY_ENABLED, on).apply()
        _enabled.value = on
        if (!on) handler.post {
            tracker = MapsNavTracker()
            _phase.value = null
            BikeRepository.stopNavigation()
        }
    }

    /** From [MapsNotificationListener] (main thread), only while [enabled]. */
    fun onEvent(sbn: StatusBarNotification, removed: Boolean) {
        val n = sbn.notification ?: return
        if (!MapsParser.isNavigationNotification(sbn.packageName, n.category, sbn.isOngoing)) return
        val now = SystemClock.elapsedRealtime()
        handler.post {
            if (!_enabled.value) return@post
            val e = n.extras
            val mn = MapsNotification(
                title = e?.getCharSequence(android.app.Notification.EXTRA_TITLE)?.toString(),
                text = e?.getCharSequence(android.app.Notification.EXTRA_TEXT)?.toString(),
                subText = e?.getCharSequence(android.app.Notification.EXTRA_SUB_TEXT)?.toString(),
                progress = e?.getInt(android.app.Notification.EXTRA_PROGRESS, 0),
                progressMax = e?.getInt(android.app.Notification.EXTRA_PROGRESS_MAX, 0),
                postTime = sbn.postTime,
                zone = ZoneId.systemDefault(),
                largeIconHash = if (removed) null else MapsIcons.largeIconHash(app, n),
                removed = removed,
            )
            tracker.onNotification(mn, now)?.let(::forward)
            if (!polling) {
                polling = true
                handler.postDelayed(poll, POLL_MS)
            }
        }
    }

    /** Keeps polling while a navigation (or its debounced end) is pending. */
    private val poll = object : Runnable {
        override fun run() {
            if (!_enabled.value) {
                polling = false
                return
            }
            tracker.tick(SystemClock.elapsedRealtime())?.let(::forward)
            val active = tracker.state?.let { it.phase != NavPhase.ENDED } == true
            if (active) {
                val noGps = !locationEnabled()
                if (noGps != lastNoGps) {
                    lastNoGps = noGps
                    BikeRepository.setNavNoGps(noGps)
                }
            }
            if (active) handler.postDelayed(this, POLL_MS) else polling = false
        }
    }

    private fun forward(s: NavState) {
        _phase.value = s.phase.takeIf { it != NavPhase.ENDED }
        BikeRepository.setNavState(s)
    }

    private fun locationEnabled(): Boolean =
        runCatching { app.getSystemService(LocationManager::class.java)?.isLocationEnabled }.getOrNull() ?: true
}
