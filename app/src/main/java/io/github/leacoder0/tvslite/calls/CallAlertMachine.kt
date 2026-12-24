package io.github.leacoder0.tvslite.calls

/**
 * Incoming-call alert sequencing for the cluster. Pure Kotlin, clock- and scheduler-injected,
 * single-threaded (BikeConnection's handler thread), like LinkSupervisor.
 *
 * Mirrors the stock U449 path (report §10):
 * - Ringing while the bike is live: `5B 4A` status now, again after [RING_STATUS_GAP_MS], then the
 *   `5B 43` caller frame at a fixed rate of [CALLER_PERIOD_MS] (Timer.scheduleAtFixedRate(0, 500)).
 *   [O] BleEngine.updateApacheMissedCall + processingApacheIncomingCallDataToCluster.
 * - Answered or ended: the caller frames stop and one `5B 4A` status is sent. There is no "clear"
 *   `5B 43`. [O] BleEngine.processIncomingCallState
 * - Nothing is sent unless the bike is live. A live link that drops mid-ring stops the frames
 *   without an end frame; one that comes back while the phone still rings restarts the sequence.
 *
 * The caller text is held in memory only and never logged.
 *
 * Not implemented (5A F1): the stock app also writes the `5A F1`
 * vehicle-control frame on every 2 s cycle while there are missed calls ([12] = 0) and once
 * when the count falls to 0 ([12] = 1). That frame also carries the illumination, speedo and
 * TSL settings bytes (report §10.4), so it is never sent. Add it only if the live test shows
 * that `5B 4A` [10] alone does not light the missed-call icon.
 */
class CallAlertMachine(
    private val now: () -> Long,
    private val scheduler: Scheduler,
    private val out: Output,
) {
    companion object {
        const val CALLER_PERIOD_MS = 500L
        const val RING_STATUS_GAP_MS = 400L
    }

    interface Output {
        /** Write a `5B 43` frame with [text] (the codec applies the cluster text rules). */
        fun sendCaller(text: String)

        /** Write a `5B 4A` mobile status frame now. */
        fun sendStatus()
    }

    fun interface Cancellable {
        fun cancel()
    }

    fun interface Scheduler {
        fun schedule(delayMs: Long, task: () -> Unit): Cancellable
    }

    /** The phone is ringing with this caller text; null = not ringing. */
    private var callerText: String? = null
    private var live = false
    /** Frames for the current ring are going out (at least the first status was written). */
    var sending = false
        private set
    private var pending: Cancellable? = null
    private var nextDueAt = 0L

    val ringing: Boolean get() = callerText != null

    /** The phone rings. A later text (e.g. once the contact name is known) replaces it in place. */
    fun onRinging(text: String) {
        val wasRinging = callerText != null
        callerText = text
        if (!wasRinging) start()
    }

    /** OFFHOOK or IDLE: stop the caller frames; if any went out, send the end status. */
    fun onCallEnded() {
        callerText = null
        val wasSending = sending
        stop()
        if (wasSending) out.sendStatus()
    }

    /** The bike is Connected with live data (true) or not (false). */
    fun onLive(isLive: Boolean) {
        if (isLive == live) return
        live = isLive
        if (live) start() else stop()
    }

    private fun start() {
        stop()
        if (!live || callerText == null) return
        sending = true
        out.sendStatus()
        pending = scheduler.schedule(RING_STATUS_GAP_MS) {
            pending = null
            out.sendStatus()
            nextDueAt = now()
            fire()
        }
    }

    /** Fixed rate: the next write is due [CALLER_PERIOD_MS] after the previous due time, not after now. */
    private fun fire() {
        val text = callerText ?: return
        out.sendCaller(text)
        nextDueAt += CALLER_PERIOD_MS
        pending = scheduler.schedule((nextDueAt - now()).coerceAtLeast(0)) {
            pending = null
            fire()
        }
    }

    private fun stop() {
        pending?.cancel()
        pending = null
        sending = false
    }
}
