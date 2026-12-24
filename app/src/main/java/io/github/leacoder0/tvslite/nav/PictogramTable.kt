package io.github.leacoder0.tvslite.nav

/**
 * Neutral manoeuvre vocabulary for the cluster arrow. The parser produces these
 * names; [PictogramTable] maps them to the U449 cluster pictogram byte (5A 4E [9]).
 *
 * Source: TVS Connect 8.14.2, static analysis. On U449 the cluster
 * byte is the Mappls (MMI v2) manoeuvre id after
 * BleNavigationSendData.Companion.getMMIv2PictogramIdsForCluster. The Mappls id comes
 * from DirectionsUtils.getManeuverId and assets/translations/mappls-directions-en_short_instructions.json.
 * Roundabout ids encode the exit ANGLE (45-degree buckets, plugin.directions.c.a), not the exit number.
 * LHT = left-hand traffic (India, clockwise roundabouts). RHT = right-hand traffic.
 */
enum class Maneuver {
    TURN_LEFT, TURN_SHARP_LEFT, TURN_SLIGHT_LEFT,
    TURN_RIGHT, TURN_SHARP_RIGHT, TURN_SLIGHT_RIGHT,
    STRAIGHT,
    UTURN_LHT, UTURN_RHT,
    KEEP_LEFT, KEEP_RIGHT,
    FORK_SHARP_LEFT, FORK_SHARP_RIGHT,
    MERGE_LEFT, MERGE_RIGHT, MERGE_STRAIGHT,
    RAMP_STRAIGHT, RAMP_LEFT, RAMP_RIGHT,
    FERRY,
    ROUNDABOUT_ENTER_LHT, ROUNDABOUT_ENTER_RHT,
    ROUNDABOUT_LHT_45, ROUNDABOUT_LHT_90, ROUNDABOUT_LHT_135, ROUNDABOUT_LHT_180,
    ROUNDABOUT_LHT_225, ROUNDABOUT_LHT_270, ROUNDABOUT_LHT_315,
    ROUNDABOUT_RHT_45, ROUNDABOUT_RHT_90, ROUNDABOUT_RHT_135, ROUNDABOUT_RHT_180,
    ROUNDABOUT_RHT_225, ROUNDABOUT_RHT_270, ROUNDABOUT_RHT_315,
    DEPART_N, DEPART_NE, DEPART_E, DEPART_SE, DEPART_S, DEPART_SW, DEPART_W, DEPART_NW,
    DESTINATION,
    UNKNOWN,
}

object PictogramTable {
    /** NavigationViewModel.destinationReached(): the one-shot "destination reached" frame, pictogram 0x22 [O]. */
    const val ARRIVED = 0x22

    /**
     * Our choice, not stock behaviour. Stock has no default: getMMIv2PictogramIdsForCluster
     * passes unknown ids through, and a Mappls template without "$N" yields 0 (= left).
     * Straight is the least misleading arrow.
     */
    const val DEFAULT = 7

    /** No-data / no-GPS branches send 0xFF (mapPictoIdForUpdatedModule(MAPPLS, -1)) [O]. */
    const val NO_ARROW = 0xFF

    /**
     * Cluster pictogram byte for [m]. Each value is the Mappls id that
     * getMMIv2PictogramIdsForCluster sends, either passed through unchanged or collapsed:
     * - Turns: 0 "turn/left" (end of road left 11,13 -> 0), 1 "sharp left", 2 "slight left"
     *   (continue slight left 15 -> 2), 3 "turn/right" (end of road right 12,14 -> 3),
     *   4 "sharp right", 5 "slight right" (continue slight right 16 -> 5),
     *   7 straight (continue straight 21 -> 7).
     * - Pass-through: 41 "U-turn" (LHT), 6 (c.a(int) RHT remap of 41), 19 "fork/left: Keep left",
     *   20 "fork/right: Keep right", 17 "fork/sharp left", 18 "fork/sharp right", 36 "Take ferry",
     *   72 "Enter roundabout/rotary", 49 (c.a(int) RHT remap of 72).
     * - Merges: 26..28 merge left -> 2, 29..31 merge right -> 5, 32 fork straight / 33 merge straight -> 7.
     * - Ramps: 44 on-ramp -> 73 (73 off-ramp passes through); 42,45,48 on-ramp left and
     *   74,76,77 off-ramp left -> 74; 43,46,47 on-ramp right and 75,78,79 off-ramp right -> 75.
     * - Roundabout exits: c.a angle buckets (<=45, <=90, <=135, <=180, <=225, <=270, >270) give
     *   65..71 for LHT and 58..64 for RHT; 65 and 58 are pass-through. 68 (LHT, <=180) is also
     *   the Mappls default when the degree is null.
     * - Depart: 50..57 "Head north" .. northwest (constants/direction), pass-through.
     * - Destination: Mappls 8/9/10 arrive -> 8, sent with prefix 8 while <=50 m remain.
     */
    fun pictogramFor(m: Maneuver): Int = when (m) {
        Maneuver.TURN_LEFT -> 0
        Maneuver.TURN_SHARP_LEFT -> 1
        Maneuver.TURN_SLIGHT_LEFT -> 2
        Maneuver.TURN_RIGHT -> 3
        Maneuver.TURN_SHARP_RIGHT -> 4
        Maneuver.TURN_SLIGHT_RIGHT -> 5
        Maneuver.STRAIGHT -> 7
        Maneuver.UTURN_LHT -> 41
        Maneuver.UTURN_RHT -> 6
        Maneuver.KEEP_LEFT -> 19
        Maneuver.KEEP_RIGHT -> 20
        Maneuver.FORK_SHARP_LEFT -> 17
        Maneuver.FORK_SHARP_RIGHT -> 18
        Maneuver.MERGE_LEFT -> 2
        Maneuver.MERGE_RIGHT -> 5
        Maneuver.MERGE_STRAIGHT -> 7
        Maneuver.RAMP_STRAIGHT -> 73
        Maneuver.RAMP_LEFT -> 74
        Maneuver.RAMP_RIGHT -> 75
        Maneuver.FERRY -> 36
        Maneuver.ROUNDABOUT_ENTER_LHT -> 72
        Maneuver.ROUNDABOUT_ENTER_RHT -> 49
        Maneuver.ROUNDABOUT_LHT_45 -> 65
        Maneuver.ROUNDABOUT_LHT_90 -> 66
        Maneuver.ROUNDABOUT_LHT_135 -> 67
        Maneuver.ROUNDABOUT_LHT_180 -> 68
        Maneuver.ROUNDABOUT_LHT_225 -> 69
        Maneuver.ROUNDABOUT_LHT_270 -> 70
        Maneuver.ROUNDABOUT_LHT_315 -> 71
        Maneuver.ROUNDABOUT_RHT_45 -> 58
        Maneuver.ROUNDABOUT_RHT_90 -> 59
        Maneuver.ROUNDABOUT_RHT_135 -> 60
        Maneuver.ROUNDABOUT_RHT_180 -> 61
        Maneuver.ROUNDABOUT_RHT_225 -> 62
        Maneuver.ROUNDABOUT_RHT_270 -> 63
        Maneuver.ROUNDABOUT_RHT_315 -> 64
        Maneuver.DEPART_N -> 50
        Maneuver.DEPART_NE -> 51
        Maneuver.DEPART_E -> 52
        Maneuver.DEPART_SE -> 53
        Maneuver.DEPART_S -> 54
        Maneuver.DEPART_SW -> 55
        Maneuver.DEPART_W -> 56
        Maneuver.DEPART_NW -> 57
        Maneuver.DESTINATION -> 8
        Maneuver.UNKNOWN -> DEFAULT
    }

    /** Roundabout exit for a given exit angle in degrees, using the same buckets as plugin.directions.c.a. */
    fun roundabout(angleDeg: Double, leftHandTraffic: Boolean = true): Maneuver {
        val i = when {
            angleDeg <= 45.0 -> 0
            angleDeg <= 90.0 -> 1
            angleDeg <= 135.0 -> 2
            angleDeg <= 180.0 -> 3
            angleDeg <= 225.0 -> 4
            angleDeg <= 270.0 -> 5
            else -> 6
        }
        val lht = arrayOf(
            Maneuver.ROUNDABOUT_LHT_45, Maneuver.ROUNDABOUT_LHT_90, Maneuver.ROUNDABOUT_LHT_135,
            Maneuver.ROUNDABOUT_LHT_180, Maneuver.ROUNDABOUT_LHT_225, Maneuver.ROUNDABOUT_LHT_270,
            Maneuver.ROUNDABOUT_LHT_315,
        )
        val rht = arrayOf(
            Maneuver.ROUNDABOUT_RHT_45, Maneuver.ROUNDABOUT_RHT_90, Maneuver.ROUNDABOUT_RHT_135,
            Maneuver.ROUNDABOUT_RHT_180, Maneuver.ROUNDABOUT_RHT_225, Maneuver.ROUNDABOUT_RHT_270,
            Maneuver.ROUNDABOUT_RHT_315,
        )
        return if (leftHandTraffic) lht[i] else rht[i]
    }
}
