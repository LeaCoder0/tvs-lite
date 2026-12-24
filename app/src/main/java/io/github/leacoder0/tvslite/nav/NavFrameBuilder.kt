package io.github.leacoder0.tvslite.nav

import io.github.leacoder0.tvslite.ble.ApacheCodec
import java.util.Locale
import kotlin.math.roundToInt

/**
 * [NavState] -> U449 navigation frames (plaintext; BikeConnection applies the XOR). Pure.
 * Source: report §11.3-§11.6, each rule re-checked against the cited stock
 * smali (NavigationViewModel.sendNavigationDataToCluster, U400ClusterNavigationData,
 * BluetoothUtil.addChecksum / apacheCustomTextLineOneArray).
 */
object NavFrameBuilder {
    const val CMD_NAV = 0x4E
    const val CMD_TEXT = ApacheCodec.CMD_NAV_TEXT
    const val CMD_CUSTOM_TEXT = ApacheCodec.CMD_CUSTOM_TEXT

    /**
     * Our cap: the largest multiple of 50 whose BigInteger form is 2 bytes. Stock writes 3 bytes
     * from 32768 m and overruns the 20-byte buffer (no frame at all).
     */
    const val MAX_MANEUVER_M = 32_750
    const val MAX_REMAINING_M = 0xFFFFFF
    const val NEAR_DESTINATION_M = 50
    const val TEXT_MAX = 17
    /** Stock R.string.dest_arrived. */
    const val ARRIVED_TEXT = "Dst. Arrived"

    private const val UTURN = "Take U-Turn"
    private const val REROUTE = "Re routing"
    private const val NO_DATA = "Mobile Data"
    private const val NO_GPS = "GPS Signal"
    private const val ARRIVED = "You Arrived"
    private const val STAY = "STAY SAME RD"

    /**
     * Stock getFormattedDistanceForCluster: < 0 -> 0; < 1000 unchanged; else rounded to 0.1 km by
     * String.format("%.1f") (Locale.ROOT here: stock uses the default locale and would crash on a
     * comma decimal).
     */
    fun formattedRemaining(m: Int): Int = when {
        m < 0 -> 0
        m < 1000 -> m
        else -> (String.format(Locale.ROOT, "%.1f", m / 1000.0).toDouble() * 1000).roundToInt()
    }.coerceAtMost(MAX_REMAINING_M)

    /** z2 = distanceToDestination <= 50 (after formatting). Unknown remaining is never "near". */
    fun isNearDestination(s: NavState): Boolean =
        s.remainingM?.let { formattedRemaining(it) <= NEAR_DESTINATION_M } == true

    /** distanceToByteU449: rint(d / 50) * 50 (half-even), big-endian in 2 bytes, capped. */
    fun maneuverDistance(d: Int): Int = (Math.rint(d.coerceIn(0, MAX_MANEUVER_M) / 50.0) * 50).toInt()

    private fun isUTurn(m: Maneuver) = m == Maneuver.UTURN_LHT || m == Maneuver.UTURN_RHT

    /**
     * Plain `5A 4E` with checksum. Branches, first match wins (§11.3):
     * U-turn < 1 km, reroute (both not near) -> prefix 0; no data (stale) -> pictogram FF, alert 1;
     * no GPS -> FF, prefix 6, alert 1; near destination -> prefix 8; < 65 m -> 3 if the display
     * string contains "left", 4 if "right" (case-sensitive, left first), else 0; < 1 km -> 1; else 5.
     * The pictogram stays the manoeuvre's MMIv2 byte near the destination too (stock does not force 8).
     * The branch texts ([UTURN], [REROUTE], [NO_DATA], [NO_GPS], [ARRIVED], [STAY]) are the stock
     * default-locale display strings [O]. Byte 11 (status) is always FF, stock setNavStatus(-1);
     * byte 12 is the unit.
     */
    fun navFrame(s: NavState, noGps: Boolean): ByteArray {
        val d = s.distanceToManeuverM ?: 0
        val near = isNearDestination(s)
        var display = s.instructionText.orEmpty()
        if (display.contains("Turn Left")) display = "Turn Left"
        if (display.contains("TURN RIGHT")) display = "TURN RIGHT"
        var picto = PictogramTable.pictogramFor(s.maneuver)
        var prefix = 0
        var alert = 0
        when {
            !near && isUTurn(s.maneuver) && d < 1000 -> display = UTURN
            !near && s.phase == NavPhase.REROUTING -> display = REROUTE
            s.stale -> { picto = PictogramTable.NO_ARROW; alert = 1; display = NO_DATA }
            noGps -> { picto = PictogramTable.NO_ARROW; prefix = 6; alert = 1; display = NO_GPS }
            near -> { prefix = 8; display = ARRIVED }
            d < 1000 -> prefix = when {
                d >= 65 -> 1
                display.contains("left") -> 3
                display.contains("right") -> 4
                else -> 0
            }
            else -> { prefix = 5; display = STAY }
        }
        val f = ByteArray(ApacheCodec.FRAME_LEN)
        f[0] = ApacheCodec.START_VEHICLE.toByte()
        f[1] = CMD_NAV.toByte()
        val r = maneuverDistance(d)
        f[2] = (r shr 8).toByte(); f[3] = r.toByte()
        val min = (s.remainingMin ?: 0).coerceIn(0, 0xFFFF)
        f[4] = (min shr 8).toByte(); f[5] = min.toByte()
        val rem = formattedRemaining(s.remainingM ?: 0)
        f[6] = (rem shr 16).toByte(); f[7] = (rem shr 8).toByte(); f[8] = rem.toByte()
        f[9] = picto.toByte()
        f[10] = (if (display.length > TEXT_MAX) 2 else 1).toByte()
        f[11] = 0xFF.toByte()
        f[12] = 0
        f[13] = alert.toByte()
        f[14] = prefix.toByte()
        return ApacheCodec.withChecksum(f)
    }

    /**
     * `5B 4F` + the first 17 chars of the instruction + zero padding + FF, then the checksum, which
     * overwrites [18]: 16 characters reach the cluster. Stock sends raw UTF-8 (and throws on a long
     * non-ASCII text); we keep printable ASCII only (no-break spaces become spaces).
     */
    fun instructionFrame(text: String?): ByteArray {
        val f = ByteArray(ApacheCodec.FRAME_LEN)
        f[0] = ApacheCodec.START_MOBILE.toByte()
        f[1] = CMD_TEXT.toByte()
        asciiText(text.orEmpty()).take(TEXT_MAX).forEachIndexed { i, c -> f[2 + i] = c.code.toByte() }
        return ApacheCodec.withChecksum(f)
    }

    /** `5B 4C 00 40 "Dst. Arrived" 00.. FF`, no checksum (apacheCustomTextLineOneArray(text, 64, 0x4C)). */
    fun arrivedTextFrame(): ByteArray {
        val f = ByteArray(ApacheCodec.FRAME_LEN)
        f[0] = ApacheCodec.START_MOBILE.toByte()
        f[1] = CMD_CUSTOM_TEXT.toByte()
        f[3] = 0x40
        val t = if (ARRIVED_TEXT.length > 15) ARRIVED_TEXT.take(14) else ARRIVED_TEXT
        t.forEachIndexed { i, c -> f[4 + i] = c.code.toByte() }
        f[19] = ApacheCodec.END_BYTE.toByte()
        return f
    }

    /** destinationReached(): defaults (string count 1), pictogram 0x22, status FF, checksum 0x35. */
    fun destinationReachedFrame(): ByteArray {
        val f = ByteArray(ApacheCodec.FRAME_LEN)
        f[0] = ApacheCodec.START_VEHICLE.toByte()
        f[1] = CMD_NAV.toByte()
        f[9] = PictogramTable.ARRIVED.toByte()
        f[10] = 1
        f[11] = 0xFF.toByte()
        return ApacheCodec.withChecksum(f)
    }

    /** sendEndNavigationArray: `5A 4E` + zeros + checksum 0x57 + FF; clears the cluster. */
    fun endFrame(): ByteArray {
        val f = ByteArray(ApacheCodec.FRAME_LEN)
        f[0] = ApacheCodec.START_VEHICLE.toByte()
        f[1] = CMD_NAV.toByte()
        return ApacheCodec.withChecksum(f)
    }

    private fun asciiText(s: String): String = buildString {
        for (c in s) {
            when {
                c == ' ' || c == ' ' -> append(' ')
                c.code in 0x20..0x7E -> append(c)
            }
        }
    }
}
