package io.github.leacoder0.tvslite.ble

/**
 * Link state machine for one bike: the user's intent, the session phase and the blank-frame
 * watchdog. Pure Kotlin, clock-injected, single-threaded (BikeConnection's handler thread); every
 * event returns the [Action]s that [BikeConnection] must execute.
 *
 * - The user's Connect sets the intent on, Disconnect sets it off. While the intent is on, a lost
 *   link is always followed by [Action.Reconnect]; while it is off nothing reconnects.
 * - A session starts when notifications are enabled: telemetry is cleared ([Action.NewSession]) and
 *   the initial sequence is sent. It is [Phase.WAITING_FOR_DATA] until a decodable telemetry frame
 *   arrives; all-zero frames mean "bike not ready".
 * - Watchdog while waiting: resend the initial sequence at [RESEND_AFTER_MS], drop the link and
 *   reconnect at [RECONNECT_AFTER_MS] (the automated form of the user's manual Disconnect/Connect).
 * - A live session without telemetry for [DATA_LOST_AFTER_MS] goes back to waiting (telemetry is
 *   cleared, the watchdog counts from the last telemetry frame).
 * - Parked: once the bike has been away (AWAITING_BIKE with the intent on) for [PARK_AFTER_MS],
 *   [onParkTimer] returns [Action.Park] once per wait, so the foreground service stops while the
 *   bike is off; the intent and the pending link stay.
 */
class LinkSupervisor(private val now: () -> Long) {
    companion object {
        const val RESEND_AFTER_MS = 8_000L
        const val RECONNECT_AFTER_MS = 20_000L
        /** Same freshness bound as RideRecorder.STALE_AFTER_MS. */
        const val DATA_LOST_AFTER_MS = 5_000L
        /**
         * Bike away this long: park (stop the foreground service). Longer than
         * RideRecorder.END_AFTER_MS (120 s) so an open ride still ends "disconnected", not "stopped".
         */
        const val PARK_AFTER_MS = 180_000L

        fun classify(t: Telemetry): FrameKind = when (t) {
            Telemetry.NotReady -> FrameKind.NOT_READY
            is Telemetry.Unknown -> FrameKind.OTHER
            else -> FrameKind.TELEMETRY
        }
    }

    enum class Phase {
        /** Intent off (or a fatal error): no link, nothing reconnects. */
        STOPPED,
        /** Intent on, no link: a pending autoConnect connection (or a first-pairing scan). */
        AWAITING_BIKE,
        /** GATT connected; services / MTU / notifications being set up. */
        LINKING,
        WAITING_FOR_DATA,
        LIVE,
    }

    enum class FrameKind {
        /** All-zero frame: the cluster is not ready. */
        NOT_READY,
        /** A decodable telemetry frame (known id). */
        TELEMETRY,
        /** Any other frame (unknown id, short); neither proves nor disproves readiness. */
        OTHER,
    }

    sealed interface Action {
        /** Open a link (known bike: autoConnect; none yet: first-pairing scan). */
        data object OpenLink : Action
        /** Close the link and any pending connection. */
        data object CloseLink : Action
        /**
         * Close the link and open a new one. [backoff]: the previous attempt never got a link
         * (a pending connection failed), so wait before retrying; otherwise reopen at once.
         */
        data class Reconnect(val reason: String, val backoff: Boolean = false) : Action
        /** A session started: clear telemetry and start the connection raw-capture window. */
        data object NewSession : Action
        /** Send rider name x3 (400 ms apart), then status, then the 2 s cyclic status. */
        data class SendInitial(val reason: String) : Action
        /** Live data stopped: clear the telemetry snapshot so nothing stale is shown. */
        data object ClearTelemetry : Action
        /**
         * The bike has been away [PARK_AFTER_MS]: stop the foreground service. The pending link
         * stays, and the next session (or CDM presence) starts the service again.
         */
        data object Park : Action
    }

    var intent: Boolean = false
        private set
    var phase: Phase = Phase.STOPPED
        private set

    /** Start of the current wait for data (session start or last telemetry frame). */
    private var waitingSince = 0L
    private var lastTelemetryAt = 0L
    private var resent = false
    /** When the current wait for the bike (AWAITING_BIKE) began. */
    private var awaitingSince = 0L
    /** [Action.Park] was returned for the current wait. */
    private var parked = false

    /**
     * User Connect ([manual]) or an automatic start (presence, app launch). A manual tap while
     * waiting for the bike is an immediate retry; an automatic start never disturbs an open link.
     * Either one while waiting restarts the park wait (the service was just started again).
     */
    fun start(manual: Boolean): List<Action> {
        intent = true
        return when (phase) {
            Phase.STOPPED -> {
                awaitBike()
                listOf(Action.OpenLink)
            }
            Phase.AWAITING_BIKE -> {
                awaitBike()
                if (manual) listOf(Action.Reconnect("manual retry")) else emptyList()
            }
            else -> emptyList()
        }
    }

    /** User Disconnect: intent off until the next [start]. */
    fun stop(): List<Action> {
        intent = false
        phase = Phase.STOPPED
        return listOf(Action.CloseLink)
    }

    /** A non-retryable failure (e.g. missing permission): stop without changing the intent. */
    fun halt(): List<Action> {
        phase = Phase.STOPPED
        return listOf(Action.CloseLink)
    }

    fun onLinkUp(): List<Action> {
        if (phase == Phase.AWAITING_BIKE) phase = Phase.LINKING
        return emptyList()
    }

    /** Notifications enabled: a new session. */
    fun onSessionReady(): List<Action> {
        if (phase != Phase.LINKING && phase != Phase.AWAITING_BIKE) return emptyList()
        phase = Phase.WAITING_FOR_DATA
        waitingSince = now()
        resent = false
        return listOf(Action.NewSession, Action.SendInitial("session start"))
    }

    fun onFrame(kind: FrameKind): List<Action> {
        if (kind != FrameKind.TELEMETRY) return emptyList()
        if (phase != Phase.WAITING_FOR_DATA && phase != Phase.LIVE) return emptyList()
        phase = Phase.LIVE
        lastTelemetryAt = now()
        return emptyList()
    }

    fun onLinkLost(reason: String): List<Action> {
        if (!intent || phase == Phase.STOPPED) {
            phase = Phase.STOPPED
            return emptyList()
        }
        val neverLinked = phase == Phase.AWAITING_BIKE
        if (!neverLinked) awaitBike()
        return listOf(Action.Reconnect(reason, backoff = neverLinked))
    }

    /** Call about once a second while a session is open. */
    fun tick(): List<Action> {
        val t = now()
        if (phase == Phase.LIVE && t - lastTelemetryAt >= DATA_LOST_AFTER_MS) {
            phase = Phase.WAITING_FOR_DATA
            waitingSince = lastTelemetryAt
            resent = false
            return listOf(Action.ClearTelemetry) + watchdog(t)
        }
        return if (phase == Phase.WAITING_FOR_DATA) watchdog(t) else emptyList()
    }

    /**
     * The park timer fired (BikeConnection arms it on entering AWAITING_BIKE). [Action.Park] once
     * the bike has been away [PARK_AFTER_MS] with the intent on, at most once per wait.
     */
    fun onParkTimer(): List<Action> {
        if (phase != Phase.AWAITING_BIKE || !intent || parked) return emptyList()
        if (now() - awaitingSince < PARK_AFTER_MS) return emptyList()
        parked = true
        return listOf(Action.Park)
    }

    private fun awaitBike() {
        phase = Phase.AWAITING_BIKE
        awaitingSince = now()
        parked = false
    }

    private fun watchdog(t: Long): List<Action> {
        val waited = t - waitingSince
        return when {
            waited >= RECONNECT_AFTER_MS -> {
                awaitBike()
                listOf(Action.Reconnect("no bike data for ${waited / 1000} s"))
            }
            waited >= RESEND_AFTER_MS && !resent -> {
                resent = true
                listOf(Action.SendInitial("no bike data for ${waited / 1000} s"))
            }
            else -> emptyList()
        }
    }
}
