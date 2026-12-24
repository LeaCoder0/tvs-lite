package io.github.leacoder0.tvslite.nav

import java.time.Instant
import java.time.ZoneId
import kotlin.math.ceil
import kotlin.math.roundToInt

/**
 * The fields of one Google Maps navigation notification that the parser reads. Built from a
 * StatusBarNotification by [MapsNotificationListener]; pure data, so the parser is JVM-testable.
 * Source: captured notifications of one English navigation, Android 16.
 */
data class MapsNotification(
    /** `android.title`: `[DIST " · "] BODY`. */
    val title: String?,
    /** `android.text`: null except `at <place>` on "Arriving". */
    val text: String?,
    /** `android.subText`: `Arrive HH:MM`, `Arrive ` while rerouting, else null. */
    val subText: String?,
    /** `android.progress` / `android.progressMax`: metres travelled / route length. */
    val progress: Int?,
    val progressMax: Int?,
    /** StatusBarNotification.postTime, epoch ms. */
    val postTime: Long,
    /** The phone's zone, for the local `Arrive HH:MM` clock. */
    val zone: ZoneId,
    /** dHash (CaptureCodec) of the large icon; null when there is none. */
    val largeIconHash: String?,
    /** A removed event (onNotificationRemoved) rather than a post. */
    val removed: Boolean = false,
)

enum class NavPhase { NAVIGATING, STARTING, REROUTING, ARRIVING, ENDED }

data class NavState(
    val phase: NavPhase,
    /** Metres to the next manoeuvre; 0 when the title has no DIST (turn imminent); null = unknown. */
    val distanceToManeuverM: Int?,
    val maneuver: Maneuver,
    /** progressMax - progress; null when unknown (starting, rerouting in a single record). */
    val remainingM: Int?,
    /** ETA clock minus postTime, rounded up; null when unknown. */
    val remainingMin: Int?,
    /** The instruction body (title without DIST); may contain road names: never log it. */
    val instructionText: String?,
    /** [NavPhase.ENDED] only: the last state before the removal was "Arriving". */
    val arrived: Boolean = false,
    /** Explicit GPS/data loss only (no time-based staleness; see [MapsNavTracker]). Nothing sets it yet. */
    val stale: Boolean = false,
) {
    companion object {
        fun ended(arrived: Boolean) = NavState(NavPhase.ENDED, null, Maneuver.UNKNOWN, null, null, null, arrived)
    }
}

/** Stateless: one notification -> one [NavState]. */
object MapsParser {
    /** Filter on package + category + ongoing, never on the channel. */
    fun isNavigationNotification(packageName: String, category: String?, ongoing: Boolean): Boolean =
        packageName == MapsCapture.MAPS_PACKAGE && category == "navigation" && ongoing

    /** Distance prefix, widened to any (no-break) space around the unit and the middle dot. */
    private val DIST = Regex("""^(\d+(?:[.,]\d+)?)[\s  ]*(m|km|ft|mi|yd)[\s  ]+·[\s  ]+(.*)$""")
    private const val SP = """[\s\u00A0\u202F]"""
    private val ETA = Regex("""^Arrive$SP+(\d{1,2}):(\d{2})$SP*([AaPp])?\.?$SP*[Mm]?\.?$SP*$""")

    /**
     * Observed dHashes. A tiebreak only: text wins (hashes may change with a Maps update).
     * The STRAIGHT hash is the depart arrow; "Head <dir>" text gives DEPART_<dir>.
     */
    val ICONS: Map<String, Maneuver> = mapOf(
        "0010373131110100" to Maneuver.TURN_LEFT,
        "0006036343464000" to Maneuver.TURN_RIGHT,
        "000c0e2a08080800" to Maneuver.STRAIGHT,
        "030d0a2d154b4c00" to Maneuver.DESTINATION,
    )

    /** No DIST on a navigating title = the turn is under ~50 m away [I], so the distance is 0. */
    fun parse(n: MapsNotification): NavState {
        if (n.removed) return NavState.ended(arrived = n.title?.trim() == "Arriving")
        val title = n.title?.trim().orEmpty()
        val phase = when {
            title.startsWith("Starting navigation") -> NavPhase.STARTING
            title.startsWith("Rerouting") -> NavPhase.REROUTING
            title == "Arriving" -> NavPhase.ARRIVING
            else -> NavPhase.NAVIGATING
        }
        return when (phase) {
            NavPhase.STARTING, NavPhase.REROUTING -> NavState(phase, null, Maneuver.UNKNOWN, null, null, title)
            NavPhase.ARRIVING -> NavState(phase, 0, Maneuver.DESTINATION, 0, 0, title)
            else -> {
                val m = DIST.find(title)
                val body = m?.groupValues?.get(3)?.trim() ?: title
                val dist = m?.let { metres(it.groupValues[1], it.groupValues[2]) } ?: 0
                val pm = n.progressMax ?: 0
                val remaining = if (pm > 0) (pm - (n.progress ?: 0)).coerceAtLeast(0) else null
                NavState(
                    phase, dist, maneuverOf(body, n.largeIconHash), remaining,
                    remainingMinutes(n.subText, n.postTime, n.zone), body,
                )
            }
        }
    }

    private fun metres(num: String, unit: String): Int {
        val v = num.replace(',', '.').toDouble()
        val f = when (unit) {
            "km" -> 1000.0
            "mi" -> 1609.344
            "yd" -> 0.9144
            "ft" -> 0.3048
            else -> 1.0
        }
        return (v * f).roundToInt()
    }

    /**
     * `Arrive HH:MM` (optional am/pm) minus the post time in the phone's zone, rounded up, never
     * negative; an ETA more than 12 h "in the past" is tomorrow (day wrap). Null when absent.
     */
    fun remainingMinutes(subText: String?, postTime: Long, zone: ZoneId): Int? {
        val m = ETA.find(subText?.trim() ?: return null) ?: return null
        var h = m.groupValues[1].toInt()
        val min = m.groupValues[2].toInt()
        when (m.groupValues[3].lowercase()) {
            "a" -> if (h == 12) h = 0
            "p" -> if (h < 12) h += 12
        }
        if (h > 23 || min > 59) return null
        val now = Instant.ofEpochMilli(postTime).atZone(zone)
        val nowMin = now.hour * 60 + now.minute + (now.second + now.nano / 1e9) / 60.0
        var diff = h * 60 + min - nowMin
        if (diff < -720) diff += 1440
        return maxOf(0, ceil(diff).toInt())
    }

    private val DIRS = mapOf(
        "north" to Maneuver.DEPART_N, "northeast" to Maneuver.DEPART_NE, "east" to Maneuver.DEPART_E,
        "southeast" to Maneuver.DEPART_SE, "south" to Maneuver.DEPART_S, "southwest" to Maneuver.DEPART_SW,
        "west" to Maneuver.DEPART_W, "northwest" to Maneuver.DEPART_NW,
    )
    private val ORDINALS = mapOf(
        "1st" to 1, "first" to 1, "2nd" to 2, "second" to 2, "3rd" to 3, "third" to 3,
        "4th" to 4, "fourth" to 4, "5th" to 5, "fifth" to 5, "6th" to 6, "sixth" to 6,
    )

    /**
     * English verb table. Seen: Turn left/right (… onto / to stay on), Head
     * <dir>, the verb-less destination step. The rest are the unseen fallbacks [I]. An unknown
     * body falls back to the icon, else UNKNOWN. India is left-hand traffic: U-turns and
     * roundabouts use the LHT ids.
     */
    fun maneuverOf(body: String, largeIconHash: String?): Maneuver =
        fromText(body.lowercase().replace(' ', ' ').trim())
            ?: largeIconHash?.let(ICONS::get)
            ?: Maneuver.UNKNOWN

    /** The first side word wins ("turn right onto Left Bank Rd"). */
    private fun side(s: String): String? {
        val l = Regex("""\bleft\b""").find(s)?.range?.first
        val r = Regex("""\bright\b""").find(s)?.range?.first
        return when {
            l == null && r == null -> null
            r == null -> "l"
            l == null -> "r"
            else -> if (l < r) "l" else "r"
        }
    }

    private fun lr(s: String, left: Maneuver, right: Maneuver, none: Maneuver?): Maneuver? =
        when (side(s)) { "l" -> left; "r" -> right; else -> none }

    /** "At the end of the road, turn left" -> the turn after the comma. */
    private fun fromText(s: String): Maneuver? {
        if (s.isEmpty()) return null
        Regex("""^head\s+(north|south|east|west)[\s-]?(east|west)?\b""").find(s)?.let {
            val dir = it.groupValues[1] + it.groupValues[2]
            return DIRS[dir]
        }
        if (Regex("""^head\b""").containsMatchIn(s)) return Maneuver.STRAIGHT
        if (s.contains("roundabout") || s.contains("rotary") || s.contains("traffic circle")) return roundabout(s)
        if (s.contains("u-turn") || s.contains("u turn") || s.contains("uturn")) return Maneuver.UTURN_LHT
        if (s.startsWith("your destination") || s.startsWith("you have arrived") || s.startsWith("arrive")) {
            return Maneuver.DESTINATION
        }
        if (s.contains("ferry")) return Maneuver.FERRY
        val core = s.removePrefix("at the end of the road,").removePrefix("at the end of the road").trim()
        return when {
            Regex("""^(turn\s+)?sharp(ly)?\b""").containsMatchIn(core) ->
                lr(core, Maneuver.TURN_SHARP_LEFT, Maneuver.TURN_SHARP_RIGHT, null)
            Regex("""^(turn\s+)?(slight(ly)?|bear)\b""").containsMatchIn(core) ->
                lr(core, Maneuver.TURN_SLIGHT_LEFT, Maneuver.TURN_SLIGHT_RIGHT, null)
            core.startsWith("turn") -> lr(core, Maneuver.TURN_LEFT, Maneuver.TURN_RIGHT, null)
            core.startsWith("keep") -> lr(core, Maneuver.KEEP_LEFT, Maneuver.KEEP_RIGHT, Maneuver.STRAIGHT)
            core.startsWith("merge") -> lr(core, Maneuver.MERGE_LEFT, Maneuver.MERGE_RIGHT, Maneuver.MERGE_STRAIGHT)
            Regex("""\b(ramp|exit)\b""").containsMatchIn(core) &&
                Regex("""^(take|exit|use)\b""").containsMatchIn(core) ->
                lr(core, Maneuver.RAMP_LEFT, Maneuver.RAMP_RIGHT, Maneuver.RAMP_STRAIGHT)
            Regex("""^(continue|go straight|straight)\b""").containsMatchIn(core) -> Maneuver.STRAIGHT
            else -> null
        }
    }

    /**
     * "At the roundabout, take the Nth exit": exit number -> angle heuristic (1st 90, 2nd 180,
     * 3rd 270, 4th+ 315); "continue straight" -> 180; "enter" -> the roundabout-entry glyph [I].
     */
    private fun roundabout(s: String): Maneuver {
        val n = Regex("""\b(\d+(?:st|nd|rd|th)|first|second|third|fourth|fifth|sixth)\s+exit\b""").find(s)
            ?.let { ORDINALS[it.groupValues[1]] ?: it.groupValues[1].takeWhile(Char::isDigit).toIntOrNull() }
        val angle = when {
            n != null -> when (n) { 1 -> 90.0; 2 -> 180.0; 3 -> 270.0; else -> 315.0 }
            s.contains("straight") -> 180.0
            s.startsWith("exit the roundabout") -> 180.0
            else -> return Maneuver.ROUNDABOUT_ENTER_LHT
        }
        return PictogramTable.roundabout(angle, leftHandTraffic = true)
    }
}

/**
 * Stateful layer over [MapsParser], clock-polled and single-threaded.
 * - Dedupe on (title, text, subText, progress, progressMax, icon hash): a repeat only refreshes
 *   the post time.
 * - Step-jitter hysteresis: a post that flips back to the step just left, on the same route, is
 *   held until it persists for [JITTER_CONFIRM_MS].
 * - New route: Rerouting, or any progressMax change (the silent reroute), clears the step history.
 * - Rerouting carries the last remaining distance/time forward (progress reads 0 then).
 * - Removal is debounced by [END_DEBOUNCE_MS]: a post in between cancels it (Maps re-posts at start).
 * - No time-based staleness: while Maps' navigation notification exists, silence means the rider is
 *   stopped (a 60 s parked gap raised a false no-data frame). [NavState.stale] is kept
 *   for an explicit GPS-loss signal, should Maps ever expose one.
 * - Arrival: Maps can keep "Arriving" posted indefinitely (seen live), so after
 *   [ARRIVED_HOLD_MS] of ARRIVING the tracker ends navigation itself; further "Arriving" posts are
 *   ignored until any other phase starts a new navigation.
 * Returns a new state only when it changed.
 */
class MapsNavTracker {
    companion object {
        const val END_DEBOUNCE_MS = 2_000L
        const val ARRIVED_HOLD_MS = 10_000L
        const val JITTER_CONFIRM_MS = 3_000L
    }

    private data class Key(val title: String?, val text: String?, val subText: String?, val progress: Int?, val progressMax: Int?, val icon: String?)
    private data class Step(val maneuver: Maneuver, val body: String?)

    var state: NavState? = null
        private set
    private var lastKey: Key? = null
    private var routeMax: Int? = null
    private var step: Step? = null
    private var previousStep: Step? = null
    /** First time a flip back to [previousStep] was seen; null = none pending. */
    private var flipSince: Long? = null
    private var removedAt: Long? = null
    private var arrivingSince: Long? = null
    /** Set when the tracker ended navigation after arrival; suppresses repeated "Arriving" posts. */
    private var arrivalDone = false

    /**
     * A post or removal at [now] (the receiving clock; not postTime). A repeat of the accepted post
     * clears [flipSince]: the current step holds. A flip back to [previousStep] holds the current
     * step; lastKey stays, so repeats of the flip count towards confirming it.
     */
    fun onNotification(n: MapsNotification, now: Long): NavState? {
        if (n.removed) {
            if (state != null && state?.phase != NavPhase.ENDED) removedAt = now
            return null
        }
        removedAt = null
        val key = Key(n.title, n.text, n.subText, n.progress, n.progressMax, n.largeIconHash)
        if (key == lastKey) {
            flipSince = null
            return null
        }
        var s = MapsParser.parse(n)
        if (s.phase == NavPhase.ARRIVING) {
            if (arrivalDone) {
                lastKey = key
                return null
            }
            if (arrivingSince == null) arrivingSince = now
        } else {
            arrivingSince = null
            arrivalDone = false
        }
        when (s.phase) {
            NavPhase.REROUTING -> {
                newRoute(null)
                val prev = state
                s = s.copy(remainingM = prev?.remainingM, remainingMin = prev?.remainingMin)
            }
            NavPhase.NAVIGATING -> {
                val pm = n.progressMax?.takeIf { it > 0 }
                if (pm != null && pm != routeMax) newRoute(pm)
                val st = Step(s.maneuver, s.instructionText)
                if (st != step) {
                    if (st == previousStep) {
                        val since = flipSince ?: now.also { flipSince = it }
                        if (now - since < JITTER_CONFIRM_MS) return null
                    }
                    previousStep = step
                    step = st
                }
                flipSince = null
            }
            NavPhase.STARTING -> newRoute(null)
            NavPhase.ARRIVING, NavPhase.ENDED -> {}
        }
        lastKey = key
        return emit(s)
    }

    /** Poll (the bridge's tick): the debounced end and staleness. */
    fun tick(now: Long): NavState? {
        val r = removedAt
        if (r != null && now - r >= END_DEBOUNCE_MS) {
            val arrived = state?.phase == NavPhase.ARRIVING
            reset()
            return emit(NavState.ended(arrived))
        }
        val since = arrivingSince
        if (state?.phase == NavPhase.ARRIVING && since != null && now - since >= ARRIVED_HOLD_MS) {
            arrivalDone = true
            arrivingSince = null
            reset()
            return emit(NavState.ended(arrived = true))
        }
        return null
    }


    private fun emit(s: NavState): NavState? {
        if (s == state) return null
        state = s
        return s
    }

    private fun newRoute(max: Int?) {
        routeMax = max
        step = null
        previousStep = null
        flipSince = null
    }

    private fun reset() {
        newRoute(null)
        lastKey = null
        removedAt = null
    }
}
