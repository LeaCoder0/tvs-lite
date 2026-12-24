package io.github.leacoder0.tvslite.data

import io.github.leacoder0.tvslite.ble.ApacheCodec
import io.github.leacoder0.tvslite.ble.Direction
import io.github.leacoder0.tvslite.ble.RawFrame
import io.github.leacoder0.tvslite.nav.Maneuver
import io.github.leacoder0.tvslite.nav.NavFrameBuilder
import io.github.leacoder0.tvslite.nav.NavPhase
import io.github.leacoder0.tvslite.nav.NavState
import org.junit.Assert.assertEquals
import org.junit.Test
import java.time.LocalDateTime

/** Privacy: text frames (5B 43 / 5B 52 / 5B 4F / 5B 4C) reach raw_frame as "5B 43 <redacted N bytes>", other frames unchanged. */
class RawCaptureRedactionTest {
    private class CapturingSink : RideSink {
        val frames = mutableListOf<FrameRow>()
        override fun open(ride: RideAggregate): Long = 1
        override fun update(ride: RideAggregate) {}
        override fun sample(row: SampleRow) {}
        override fun frame(row: FrameRow) { frames += row }
        override fun flush() {}
    }

    /** Same path as BikeRepository: wire bytes -> RawFrame.capture -> Rides -> RideRecorder.onFrame. */
    @Test fun textFramesAreStoredRedacted() {
        val sink = CapturingSink()
        val rec = RideRecorder(sink)
        val session = 1_000L
        val caller = ApacheCodec.buildCallerName("Ravi Kumar")
        val rider = ApacheCodec.buildRiderName("Rider")
        val status = ApacheCodec.buildMobileStatus(ApacheCodec.MobileStatus.at(LocalDateTime.of(2026, 10, 20, 9, 0), 3, 50))
        listOf(caller, rider, status).forEachIndexed { i, plain ->
            val f = RawFrame.capture(session + i, Direction.TX, ApacheCodec.xor(plain, 0xEB), plain, session)
            rec.onFrame(f.timestamp, f.direction.name, f.rawHex, f.sessionStartedAt)
        }
        assertEquals(
            listOf("5B 43 <redacted 18 bytes>", "5B 52 <redacted 18 bytes>", ApacheCodec.xor(status, 0xEB).toHexString()),
            sink.frames.map { it.hex },
        )
    }

    /** For the text frames the plaintext column is redacted too. */
    @Test fun navigationTextFramesAreRedactedAndNavFramesKept() {
        val sink = CapturingSink()
        val rec = RideRecorder(sink)
        val session = 1_000L
        val text = NavFrameBuilder.instructionFrame("Turn left onto MG Road")
        val arrived = NavFrameBuilder.arrivedTextFrame()
        val nav = NavFrameBuilder.navFrame(
            NavState(NavPhase.NAVIGATING, 180, Maneuver.TURN_LEFT, 4_300, 7, "Turn left onto MG Road"), noGps = false,
        )
        listOf(text, arrived, nav).forEachIndexed { i, plain ->
            val f = RawFrame.capture(session + i, Direction.TX, ApacheCodec.xor(plain, 0xEB), plain, session)
            rec.onFrame(f.timestamp, f.direction.name, f.rawHex, f.sessionStartedAt)
            if (i < 2) assertEquals(f.rawHex, f.decodedHex)
        }
        assertEquals(
            listOf("5B 4F <redacted 18 bytes>", "5B 4C <redacted 18 bytes>", ApacheCodec.xor(nav, 0xEB).toHexString()),
            sink.frames.map { it.hex },
        )
    }

    private fun ByteArray.toHexString() = joinToString(" ") { "%02X".format(it.toInt() and 0xFF) }
}
