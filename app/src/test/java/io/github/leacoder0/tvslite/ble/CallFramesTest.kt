package io.github.leacoder0.tvslite.ble

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDateTime

/** `5B 43` caller frame, missed-call byte in `5B 4A`, text-frame redaction (report §10). */
class CallFramesTest {
    private fun bytes(vararg v: Int) = ByteArray(v.size) { v[it].toByte() }

    /** 5B 43, [2..18] text zero-padded, [19] FF. */
    private fun textFrame(cmd: Int, text: String): ByteArray {
        val f = ByteArray(20)
        f[0] = 0x5B; f[1] = cmd.toByte()
        text.forEachIndexed { i, c -> f[2 + i] = c.code.toByte() }
        f[19] = 0xFF.toByte()
        return f
    }

    /** On the wire, bytes 0-1 are kept, 2..18 are XORed with 0xEB and [19] is FF. */
    @Test fun callerFrameExactLayoutForAContactName() {
        val f = ApacheCodec.buildCallerName(ApacheCodec.callerText("Ravi Kumar", "+919876543210"))
        val expected = bytes(
            0x5B, 0x43, 0x52, 0x61, 0x76, 0x69, 0x20, 0x4B, 0x75, 0x6D, 0x61, 0x72,
            0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0xFF,
        )
        assertArrayEquals(expected, f)
        val wire = ApacheCodec.xor(f, 0xEB)
        assertEquals(0x43, wire[1].toInt() and 0xFF)
        assertEquals(0x52 xor 0xEB, wire[2].toInt() and 0xFF)
        assertEquals(0xEB, wire[18].toInt() and 0xFF)
        assertEquals(0xFF, wire[19].toInt() and 0xFF)
    }

    /**
     * Stock replaces every "+91", in a name too (TelephonyUtils.writeApacheCallerInformationToCluster).
     * Non-Indian numbers keep their prefix; '+' is outside [A-Za-z0-9 ] so it becomes 'X'.
     */
    @Test fun unknownCallerShowsTheNumberWithoutPlus91() {
        assertEquals("9876543210", ApacheCodec.callerText(null, "+919876543210"))
        assertEquals("9876543210", ApacheCodec.callerText("", "+919876543210"))
        assertEquals("Office ", ApacheCodec.callerText("Office +91", "+914422334455"))
        assertArrayEquals(textFrame(0x43, "X447700900123"), ApacheCodec.buildCallerName(ApacheCodec.callerText(null, "+447700900123")))
        assertArrayEquals(textFrame(0x43, "9876543210"), ApacheCodec.buildCallerName("9876543210"))
    }

    /** At most 17 chars: they fill [2..18]; [19] stays FF. */
    @Test fun callerTextRulesEmojiOtherCharsAndLength() {
        assertArrayEquals(textFrame(0x43, "Amma @"), ApacheCodec.buildCallerName("Amma ❤️"))
        assertArrayEquals(textFrame(0x43, "DrX Rao"), ApacheCodec.buildCallerName("Dr. Rao"))
        assertArrayEquals(textFrame(0x43, "Ravi @"), ApacheCodec.buildCallerName("Ravi 😀"))
        val long = ApacheCodec.buildCallerName("Venkatanarasimharajuvaripeta Office")
        assertArrayEquals(textFrame(0x43, "Venkatanarasimhar"), long)
        assertEquals('r'.code, long[18].toInt()); assertEquals(0xFF, long[19].toInt() and 0xFF)
    }

    /**
     * Clamped to 99 like stock getMissedCalls. The default (call alerts off) is 0, with the rest
     * of the frame unchanged.
     */
    @Test fun missedCallCountGoesInto5B4AByte10Clamped() {
        val at = LocalDateTime.of(2026, 10, 20, 9, 0, 0)
        fun byte10(n: Int) = ApacheCodec.buildMobileStatus(
            ApacheCodec.MobileStatus.at(at, signal = 3, batteryPercent = 50, missedCalls = n),
        )[10].toInt() and 0xFF
        assertEquals(0, byte10(0))
        assertEquals(3, byte10(3))
        assertEquals(99, byte10(99))
        assertEquals(99, byte10(300))
        assertEquals(0, byte10(-1))
        val off = ApacheCodec.buildMobileStatus(ApacheCodec.MobileStatus.at(at, signal = 3, batteryPercent = 50))
        val on = ApacheCodec.buildMobileStatus(ApacheCodec.MobileStatus.at(at, signal = 3, batteryPercent = 50, missedCalls = 4))
        assertEquals(0, off[10].toInt())
        assertEquals(off.size, on.size)
        for (i in off.indices) if (i != 10) assertEquals("byte $i", off[i], on[i])
    }

    /** Non-text frames are still logged in full. */
    @Test fun textFramesAreRedactedInLogs() {
        val plain = ApacheCodec.buildCallerName("Ravi Kumar")
        val wire = ApacheCodec.xor(plain, 0xEB)
        assertTrue(ApacheCodec.isTextFrame(wire))
        assertEquals("5B 43 <redacted 18 bytes>", ApacheCodec.logHex(wire))
        assertEquals("5B 43 <redacted 18 bytes>", ApacheCodec.logHex(plain))
        assertEquals("5B 52 <redacted 18 bytes>", ApacheCodec.logHex(ApacheCodec.buildRiderName("Rider")))
        val status = ApacheCodec.buildMobileStatus(ApacheCodec.MobileStatus.at(LocalDateTime.now(), 3, 50))
        assertFalse(ApacheCodec.isTextFrame(status))
        assertEquals(status.toHex(), ApacheCodec.logHex(status))
        val rx = bytes(0x5A, 0x43, 1, 2)
        assertEquals("5A 43 01 02", ApacheCodec.logHex(rx))
    }

    @Test fun rawFrameCaptureRedactsWireAndDecoded() {
        val plain = ApacheCodec.buildCallerName("Ravi Kumar")
        val f = RawFrame.capture(1L, Direction.TX, ApacheCodec.xor(plain, 0xEB), plain, 0L)
        assertEquals("5B 43 <redacted 18 bytes>", f.rawHex)
        assertEquals("5B 43 <redacted 18 bytes>", f.decodedHex)
        assertFalse(f.rawHex.contains(ApacheCodec.xor(plain, 0xEB).toHex().substring(6)))
        val st = ApacheCodec.buildMobileStatus(ApacheCodec.MobileStatus.at(LocalDateTime.now(), 3, 50))
        val g = RawFrame.capture(2L, Direction.TX, ApacheCodec.xor(st, 0xEB), st, 0L)
        assertEquals(ApacheCodec.xor(st, 0xEB).toHex(), g.rawHex)
        assertEquals(st.toHex(), g.decodedHex)
    }
}
