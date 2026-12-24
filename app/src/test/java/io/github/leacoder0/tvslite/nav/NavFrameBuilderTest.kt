package io.github.leacoder0.tvslite.nav

import io.github.leacoder0.tvslite.ble.ApacheCodec
import io.github.leacoder0.tvslite.ble.toHex
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 5A 4E / 5B 4F / 5B 4C bytes against report §11 worked examples and the stock branch table. */
class NavFrameBuilderTest {
    private fun nav(
        d: Int?, m: Maneuver = Maneuver.TURN_LEFT, rem: Int? = 4_300, min: Int? = 7,
        text: String? = "Turn left", phase: NavPhase = NavPhase.NAVIGATING, stale: Boolean = false,
    ) = NavState(phase, d, m, rem, min, text, stale = stale)

    private fun wire(f: ByteArray) = ApacheCodec.xor(f, ApacheCodec.MASK_U449).toHex()
    private fun u(f: ByteArray, i: Int) = f[i].toInt() and 0xFF

    /** [9] pictogram, [10] string count, [13] alert, [14] prefix. */
    private fun fields(f: ByteArray) = listOf(u(f, 9), u(f, 10), u(f, 13), u(f, 14))

    /** §11.3: 180 m to a left turn, 420 s, 4.3 km, "Turn left onto MG Road" (22 chars). */
    @Test fun reportExample180mLeft() {
        val f = NavFrameBuilder.navFrame(nav(180, text = "Turn left onto MG Road"), noGps = false)
        assertEquals("5A 4E 00 C8 00 07 00 10 CC 00 02 FF 00 00 01 00 00 00 AA FF", f.toHex())
        assertEquals("5A 4E EB 23 EB EC EB FB 27 EB E9 14 EB EB EA EB EB EB 41 FF", wire(f))
        assertTrue(ApacheCodec.isChecksumValid(f))
    }

    @Test fun noGpsFrame() {
        val f = NavFrameBuilder.navFrame(nav(300, rem = 1_122, min = 4), noGps = true)
        assertEquals("5A 4E 01 2C 00 04 00 04 4C FF 01 FF 00 01 06 00 00 00 D0 FF", f.toHex())
        assertEquals("5A 4E EA C7 EB EF EB EF A7 14 EA 14 EB EA ED EB EB EB 3B FF", wire(f))
    }

    @Test fun rightTurnUnder65m() {
        val f = NavFrameBuilder.navFrame(nav(25, Maneuver.TURN_RIGHT, rem = 62, min = 0, text = "Turn right"), false)
        assertEquals("5A 4E 00 00 00 00 00 00 3E 03 01 FF 00 00 04 00 00 00 12 FF", f.toHex())
    }

    /**
     * Stock branch table, in order:
     * - 1 U-turn under 1 km: prefix 0, pictogram 41 (LHT), "Take U-Turn" -> count 1. A U-turn at
     *   >= 1 km falls through to prefix 5.
     * - 2 reroute: prefix 0, default pictogram.
     * - 3 no data (stale) beats no GPS and near-destination: pictogram FF, alert 1, prefix 0.
     * - 4 no GPS: FF, alert 1, prefix 6.
     * - 5 within 50 m of the destination: prefix 8; the pictogram stays MMIv2 (8 for the destination
     *   step). It beats U-turn and reroute (both need !z2).
     * - 6 under 65 m: "left" -> 3, "right" -> 4, neither -> 0 (case-sensitive; left tested first).
     * - 7 65 m .. < 1 km: prefix 1.
     * - 8 >= 1 km: prefix 5, "STAY SAME RD" -> count 1 even for a long text.
     */
    @Test fun everyPrefixBranch() {
        fun b(s: NavState, noGps: Boolean = false) = fields(NavFrameBuilder.navFrame(s, noGps))
        assertEquals(listOf(41, 1, 0, 0), b(nav(300, Maneuver.UTURN_LHT, text = "Make a U-turn at the next junction")))
        assertEquals(listOf(41, 1, 0, 5), b(nav(1_500, Maneuver.UTURN_LHT)))
        assertEquals(listOf(7, 1, 0, 0), b(nav(null, Maneuver.UNKNOWN, phase = NavPhase.REROUTING, text = "Rerouting...")))
        assertEquals(listOf(0xFF, 1, 1, 0), b(nav(100, stale = true), noGps = true))
        assertEquals(listOf(0xFF, 1, 1, 0), b(nav(0, Maneuver.DESTINATION, rem = 20, stale = true)))
        assertEquals(listOf(0xFF, 1, 1, 6), b(nav(100), noGps = true))
        assertEquals(listOf(8, 1, 0, 8), b(nav(0, Maneuver.DESTINATION, rem = 0, min = 0, text = "Arriving", phase = NavPhase.ARRIVING)))
        assertEquals(listOf(3, 1, 0, 8), b(nav(30, Maneuver.TURN_RIGHT, rem = 50, text = "Turn right")))
        assertEquals(listOf(41, 1, 0, 8), b(nav(30, Maneuver.UTURN_LHT, rem = 40)))
        assertEquals(listOf(7, 1, 0, 8), b(nav(null, Maneuver.UNKNOWN, rem = 40, phase = NavPhase.REROUTING)))
        assertEquals(listOf(0, 1, 0, 3), b(nav(64, text = "Turn left")))
        assertEquals(listOf(3, 1, 0, 4), b(nav(10, Maneuver.TURN_RIGHT, text = "Turn right")))
        assertEquals(listOf(7, 1, 0, 0), b(nav(10, Maneuver.STRAIGHT, text = "Continue")))
        assertEquals(listOf(0, 1, 0, 0), b(nav(10, text = "Turn Left")))
        assertEquals(listOf(5, 2, 0, 3), b(nav(10, Maneuver.TURN_SLIGHT_RIGHT, text = "Slight left then right turn")))
        assertEquals(listOf(0, 1, 0, 1), b(nav(65)))
        assertEquals(listOf(0, 1, 0, 1), b(nav(999)))
        assertEquals(listOf(0, 1, 0, 5), b(nav(1_000, text = "Turn left onto a long road name")))
    }

    /**
     * Rounding is rint, half-even: rint(0.5) = 0, rint(1.5) = 2, rint(2.5) = 2. Up to 255 the field
     * is [00, r]. The cap at 32 750 stops the overrun: stock would write 3 bytes and overrun the frame.
     */
    @Test fun distanceRoundingAndCap() {
        fun dist(d: Int) = NavFrameBuilder.navFrame(nav(d), false).let { (u(it, 2) shl 8) or u(it, 3) }
        assertEquals(0, dist(25))
        assertEquals(100, dist(75))
        assertEquals(100, dist(125))
        assertEquals(250, dist(240))
        assertEquals(300, dist(290))
        assertEquals(32_750, dist(32_760))
        assertEquals(32_750, dist(40_000))
        assertEquals(32_750, dist(Int.MAX_VALUE))
        assertEquals(0, dist(-10))
        val f = NavFrameBuilder.navFrame(nav(1_000_000, rem = 50_000_000, min = 100_000), false)
        assertEquals(20, f.size)
        assertEquals("7F EE FF FF FF FF FF", f.copyOfRange(2, 9).toHex())
        assertTrue(ApacheCodec.isChecksumValid(f))
    }

    @Test fun remainingDistanceUsesStockFormatting() {
        assertEquals(999, NavFrameBuilder.formattedRemaining(999))
        assertEquals(1_800, NavFrameBuilder.formattedRemaining(1_849))
        assertEquals(1_900, NavFrameBuilder.formattedRemaining(1_877))
        assertEquals(0, NavFrameBuilder.formattedRemaining(-5))
        assertTrue(NavFrameBuilder.isNearDestination(nav(0, rem = 50)))
        assertEquals(false, NavFrameBuilder.isNearDestination(nav(0, rem = 51)))
        assertEquals(false, NavFrameBuilder.isNearDestination(nav(0, rem = null)))
    }

    /** 17 chars at [2..18], then the checksum overwrites [18] ("G"): 16 survive. */
    @Test fun instructionTextFrame() {
        val f = NavFrameBuilder.instructionFrame("Turn left onto MG Road")
        assertEquals("5B 4F 54 75 72 6E 20 6C 65 66 74 20 6F 6E 74 6F 20 4D 94 FF", f.toHex())
        assertEquals("5B 4F BF 9E 99 85 CB 87 8E 8D 9F CB 84 85 9F 84 CB A6 7F FF", wire(f))
        val short = NavFrameBuilder.instructionFrame("Turn left é")
        assertEquals("5B 4F 54 75 72 6E 20 6C 65 66 74 20", short.copyOfRange(0, 12).toHex())
        assertEquals(0, u(short, 12))
        assertTrue(ApacheCodec.isChecksumValid(short))
        assertTrue(ApacheCodec.isChecksumValid(NavFrameBuilder.instructionFrame(null)))
    }

    @Test fun arrivedTextFrame() {
        val f = NavFrameBuilder.arrivedTextFrame()
        assertEquals("5B 4C 00 40 44 73 74 2E 20 41 72 72 69 76 65 64 00 00 00 FF", f.toHex())
        assertEquals("5B 4C EB AB AF 98 9F C5 CB AA 99 99 82 9D 8E 8F EB EB EB FF", wire(f))
    }

    @Test fun endSequenceFrames() {
        val reached = NavFrameBuilder.destinationReachedFrame()
        assertEquals("5A 4E 00 00 00 00 00 00 00 22 01 FF 00 00 00 00 00 00 35 FF", reached.toHex())
        assertEquals("5A 4E EB EB EB EB EB EB EB C9 EA 14 EB EB EB EB EB EB DE FF", wire(reached))
        val end = NavFrameBuilder.endFrame()
        assertEquals("5A 4E 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 57 FF", end.toHex())
        assertEquals("5A 4E EB EB EB EB EB EB EB EB EB EB EB EB EB EB EB EB BC FF", wire(end))
    }
}
