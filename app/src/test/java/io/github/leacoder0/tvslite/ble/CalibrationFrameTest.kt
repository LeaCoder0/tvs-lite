package io.github.leacoder0.tvslite.ble

import org.junit.Assert.assertEquals
import org.junit.Test

/** `5B 73` calibration write. */
class CalibrationFrameTest {
    private fun hex(s: String) = s.split(" ").map { it.toInt(16).toByte() }.toByteArray()

    /** Worked example, plain and on the wire. */
    @Test fun reportWorkedExampleFollowMe10sPlainAndWire() {
        val plain = ApacheCodec.buildCalibrationWrite(ApacheCodec.CAL_ID_FOLLOW_ME, 10_000)
        assertEquals("5B 73 08 12 02 00 00 10 27 AB 00 00 00 00 00 00 00 00 00 FF", plain.toHex())
        assertEquals("5B 73 E3 F9 E9 EB EB FB CC 40 EB EB EB EB EB EB EB EB EB FF", ApacheCodec.xor(plain, ApacheCodec.MASK_U449).toHex())
    }

    @Test fun reportWorkedExamplesOtherValues() {
        assertEquals(
            "5B 73 08 12 02 00 00 30 75 3D 00 00 00 00 00 00 00 00 00 FF",
            ApacheCodec.buildCalibrationWrite(0x12, 30_000).toHex(),
        )
        assertEquals(
            "5B 73 08 09 02 00 00 B8 0B 28 00 00 00 00 00 00 00 00 00 FF",
            ApacheCodec.buildCalibrationWrite(0x09, 3_000).toHex(),
        )
        assertEquals(
            "5B 73 08 09 02 00 00 10 27 B4 00 00 00 00 00 00 00 00 00 FF",
            ApacheCodec.buildCalibrationWrite(0x09, 10_000).toHex(),
        )
    }

    /**
     * 40000 = 0x9C40 needs a sign byte: BigInteger bytes 00 9C 40 -> LEN 3, data 00 40 9C 00.
     * 20000 = 0x4E20 -> LEN 2, data 00 00 20 4E.
     */
    @Test fun lengthIsMinimalTwosComplementAndDataIsZeroPaddedThenLittleEndian() {
        val f = ApacheCodec.buildCalibrationWrite(0x12, 40_000)
        assertEquals("5B 73 08 12 03 00 40 9C 00", f.copyOfRange(0, 9).toHex())
        assertEquals("02 00 00 20 4E", ApacheCodec.buildCalibrationWrite(0x12, 20_000).copyOfRange(4, 9).toHex())
        assertEquals(20, f.size)
    }

    /**
     * - 10000: sub 8 + id 0x12 + 4 + 0x10 + 0x27 = 85 -> 256 - 85 = 0xAB. With LEN (2) it would be 0xAD.
     * - 40000 (LEN 3): 8 + 0x12 + 4 + 0x40 + 0x9C = 250 -> 6.
     * - A sum that is 0 mod 256 gives 0, not 256 (the & 0xFF).
     */
    @Test fun innerChecksumUsesConstantFourNotLen() {
        assertEquals(0xAB, ApacheCodec.calibrationChecksum(0x08, 0x12, hex("00 00 10 27")))
        assertEquals(0x06, ApacheCodec.buildCalibrationWrite(0x12, 40_000)[9].toInt() and 0xFF)
        assertEquals(0x00, ApacheCodec.calibrationChecksum(0x08, 0x12, hex("00 00 00 E2")))
    }

    @Test fun noOuterChecksumByte18StaysZero() {
        val f = ApacheCodec.buildCalibrationWrite(0x09, 3_000)
        for (i in 10..18) assertEquals("byte $i", 0, f[i].toInt())
        assertEquals(0xFF, f[19].toInt() and 0xFF)
    }
}
