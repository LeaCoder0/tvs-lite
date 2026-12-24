package io.github.leacoder0.tvslite.ble

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDateTime

/** Expected values are hand-derived from the frame layouts documented in [ApacheCodec]. */
class ApacheCodecTest {

    private fun bytes(vararg v: Int) = ByteArray(v.size) { v[it].toByte() }

    /** Plaintext 20-byte frame 5A <id> with the given (index -> value) payload and a checksum. */
    private fun frame(id: Int, vararg fields: Pair<Int, Int>): ByteArray {
        val f = ByteArray(20)
        f[0] = 0x5A
        f[1] = id.toByte()
        fields.forEach { (i, v) -> f[i] = v.toByte() }
        return ApacheCodec.withChecksum(f)
    }

    /** Synthetic TPMS frames (made-up sensor ids), XOR 0xEA as on the wire. */
    private val tpmsSample1 = tpms(0x01, 0x1F, 0x00, 0x01, 0x1A)
    private val tpmsSample2 = tpms(0x02, 0x1F, 0x00, 0x20, 0xFE)

    private fun tpms(sensor: Int, battery: Int, temp: Int, position: Int, pressure: Int) = ApacheCodec.xor(
        frame(
            0x5F, 4 to 0xAA, 5 to 0xBB, 6 to 0xCC, 7 to 0xDD, 8 to 0xEE, 9 to sensor,
            10 to battery, 11 to temp, 12 to position, 13 to pressure,
        ),
        0xEA,
    )

    @Test fun xorKeepsHeaderMasksPayloadAndForcesEnd() {
        val plain = ByteArray(20) { it.toByte() }
        val wire = ApacheCodec.xor(plain, 0xEB)
        assertEquals(0x00, wire[0].toInt() and 0xFF)
        assertEquals(0x01, wire[1].toInt() and 0xFF)
        assertEquals(0x02 xor 0xEB, wire[2].toInt() and 0xFF)
        assertEquals(18 xor 0xEB, wire[18].toInt() and 0xFF)
        assertEquals(0xFF, wire[19].toInt() and 0xFF)
    }

    @Test fun xorRoundTripsForBothMasks() {
        val plain = frame(0x10, 2 to 62, 9 to 98, 17 to 0x40)
        for (m in ApacheCodec.KNOWN_MASKS) {
            assertArrayEquals(plain, ApacheCodec.xor(ApacheCodec.xor(plain, m), m))
        }
    }

    /** sum = 0x5A + 0x10 + 0x10 = 122; cs = 255 - 122 = 133. */
    @Test fun checksumMath() {
        val f = ByteArray(20).also { it[0] = 0x5A; it[1] = 0x10; it[2] = 0x10 }
        assertEquals(133, ApacheCodec.checksum(f))
        val withCs = ApacheCodec.withChecksum(f)
        assertEquals(0x85, withCs[18].toInt() and 0xFF)
        assertEquals(0xFF, withCs[19].toInt() and 0xFF)
        assertTrue(ApacheCodec.isChecksumValid(withCs))
        withCs[5] = 1
        assertFalse(ApacheCodec.isChecksumValid(withCs))
    }

    /** sum = 18 * 255 = 4590; 4590 % 256 = 238; cs = 17. */
    @Test fun checksumWrapsModulo256() {
        val f = ByteArray(20) { 0xFF.toByte() }
        assertEquals(17, ApacheCodec.checksum(f))
    }

    @Test fun detectsEaFromTpmsSamples() {
        assertEquals(0xEA, ApacheCodec.detectMask(listOf(tpmsSample1, tpmsSample2)))
        assertEquals(0xEA, ApacheCodec.detectMask(listOf(tpmsSample1)))
    }

    @Test fun detectsEbFromU449Frames() {
        val wire = listOf(
            ApacheCodec.xor(frame(0x10, 2 to 40, 16 to 0x0B, 17 to 0xB8), 0xEB),
            ApacheCodec.xor(frame(0x11, 5 to 2, 13 to 100), 0xEB),
        )
        assertEquals(0xEB, ApacheCodec.detectMask(wire))
    }

    @Test fun detectMaskReturnsNullWithoutValidChecksums() {
        val noCs = ByteArray(20).also { it[0] = 0x5A; it[1] = 0x10; it[2] = 5; it[19] = -1 }
        assertNull(ApacheCodec.detectMask(listOf(ApacheCodec.xor(noCs, 0xEB))))
        assertNull(ApacheCodec.detectMask(emptyList()))
        assertNull(ApacheCodec.detectMask(listOf(ByteArray(5))))
    }

    /** A tie between masks detects nothing. */
    @Test fun detectMaskPrefersMajority() {
        val eb = ApacheCodec.xor(frame(0x10, 2 to 1), 0xEB)
        val eb2 = ApacheCodec.xor(frame(0x12, 3 to 7), 0xEB)
        assertEquals(0xEB, ApacheCodec.detectMask(listOf(eb, eb2, tpmsSample1)))
        assertNull(ApacheCodec.detectMask(listOf(eb, tpmsSample1)))
    }

    /**
     * Stock U449 = 18-byte body + {00} pad + {FF} end (BlePacketsProvider.sendApacheMobileData
     * :goto_271). Byte 17 is 0 under the mask, not the end byte.
     */
    @Test fun mobileStatusExactLayout() {
        val s = ApacheCodec.MobileStatus(
            signal = 3, batteryBucket = 5, overspeedLimitKmh = 120,
            hour12 = 9, minute = 5, second = 30, pm = true,
            missedCalls = 2, networkType = 4, day = 19, month = 10, year = 2026,
            voiceAssistStatus = 0x10,
        )
        val expected = bytes(
            0x5B, 0x4A, 0x35, 0x78, 0x00, 0x00, 0x09, 0x05, 0x1E, 0x01,
            0x02, 0x04, 0x13, 0x0A, 0x1A, 0x00, 0x10, 0x00, 0x00, 0xFF,
        )
        val plain = ApacheCodec.buildMobileStatus(s)
        assertArrayEquals(expected, plain)

        val wire = ApacheCodec.xor(plain, 0xEB)
        assertEquals(0x5B, wire[0].toInt() and 0xFF)
        assertEquals(0x4A, wire[1].toInt() and 0xFF)
        assertEquals(0x35 xor 0xEB, wire[2].toInt() and 0xFF)
        assertEquals(20, wire.size)
        assertEquals(0x10 xor 0xEB, wire[16].toInt() and 0xFF)
        assertEquals(0xEB, wire[17].toInt() and 0xFF)
        assertEquals(0xEB, wire[18].toInt() and 0xFF)
        assertEquals(0xFF, wire[19].toInt() and 0xFF)
    }

    @Test fun mobileStatusFromClock() {
        val pm = ApacheCodec.MobileStatus.at(LocalDateTime.of(2026, 10, 19, 21, 5, 30), signal = 3, batteryPercent = 85)
        assertEquals(9, pm.hour12); assertTrue(pm.pm); assertEquals(5, pm.batteryBucket)
        assertEquals(10, pm.month); assertEquals(19, pm.day)
        val f = ApacheCodec.buildMobileStatus(pm)
        assertEquals(26, f[14].toInt()); assertEquals(120, f[3].toInt() and 0xFF)

        val midnight = ApacheCodec.MobileStatus.at(LocalDateTime.of(2026, 1, 1, 0, 15), 0, 50)
        assertEquals(12, midnight.hour12); assertFalse(midnight.pm)
        val noon = ApacheCodec.MobileStatus.at(LocalDateTime.of(2026, 1, 1, 12, 0), 0, 50)
        assertEquals(12, noon.hour12); assertTrue(noon.pm)
    }

    @Test fun batteryBuckets() {
        assertEquals(listOf(0, 0, 1, 1, 2, 2, 3, 3, 4, 4, 5, 5, 0),
            listOf(0, 9, 10, 19, 20, 39, 40, 59, 60, 79, 80, 100, 101).map(ApacheCodec::batteryBucket))
    }

    @Test fun riderNameExactLayout() {
        val expected = ByteArray(20).also {
            it[0] = 0x5B; it[1] = 0x52
            "Rider".forEachIndexed { i, c -> it[2 + i] = c.code.toByte() }
            it[19] = -1
        }
        assertArrayEquals(expected, ApacheCodec.buildRiderName("Rider"))
    }

    @Test fun riderNameTextRules() {
        assertEquals("ZXraXK @", ApacheCodec.sanitizeText("Zāra-K 😀"))
        val long = ApacheCodec.buildRiderName("ABCDEFGHIJKLMNOPQRSTUV")
        assertEquals("ABCDEFGHIJKLMNOPQ", String(long.copyOfRange(2, 19), Charsets.US_ASCII))
        assertEquals(0xFF, long[19].toInt() and 0xFF)
    }

    /** Odometer 0x01E240 = 123456 / 10. */
    @Test fun decodeMain0x10() {
        val f = frame(
            0x10,
            2 to 62, 3 to 0x01, 4 to 0xE2, 5 to 0x40, 6 to 45, 7 to 40, 8 to 48, 9 to 98,
            10 to 23, 11 to 0x84, 12 to 90, 13 to 50, 14 to 0x01, 15 to 0x2C, 16 to 0x1F, 17 to 0x40,
        )
        val t = ApacheCodec.decodeWire(ApacheCodec.xor(f, 0xEB), 0xEB) as Telemetry.Main
        assertEquals(62, t.speedKmh)
        assertEquals(12345.6, t.odometerKm, 1e-9)
        assertEquals(45, t.fuelRaw)
        assertEquals(40, t.averageSpeedKmh)
        assertEquals(48, t.mileageKmpl)
        assertEquals(98, t.topSpeedKmh)
        assertEquals(23, t.throttlePct)
        assertEquals(0x84, t.switchStatus)
        assertTrue(t.ignitionOn); assertTrue(t.voiceAssistButton)
        assertEquals(9.0, t.zeroTo60s!!, 1e-9)
        assertEquals(50, t.averageMileageKmpl)
        assertEquals(300, t.tripFMeterRaw)
        assertEquals(8000, t.engineRpm)

        val none = ApacheCodec.decode(frame(0x10, 12 to 0xFF, 11 to 0x00)) as Telemetry.Main
        assertNull(none.zeroTo60s); assertFalse(none.ignitionOn)
    }

    /**
     * Engine temp 110 - 25 = 85, clamped to max(0, 20 - 25) when cold; backlight is hi nibble 5 * 10;
     * ride-mode nibble 10 -> 3.
     */
    @Test fun decodeStatus0x11() {
        val f = frame(
            0x11,
            2 to 0x50, 3 to 0x43, 4 to 12, 5 to 3, 6 to 128, 7 to 7, 8 to 0, 9 to 196,
            10 to 32, 12 to 0, 13 to 110, 14 to 0x20, 15 to 0, 16 to 0, 17 to 0x52,
        )
        val t = ApacheCodec.decode(f) as Telemetry.Status
        assertTrue(t.sideStandSensor); assertTrue(t.lowBatteryLegacy)
        assertTrue(t.sideStand); assertTrue(t.clutch); assertTrue(t.brake); assertFalse(t.eStartSwitch)
        assertEquals(12, t.serviceReminderRaw)
        assertEquals(3, t.gear)
        assertEquals(128, t.batteryVoltageRaw); assertEquals(12.8, t.batteryVoltsGuess, 1e-9)
        assertEquals(7, t.softwareVersion)
        assertEquals(196, t.vehicleModel)
        assertTrue(t.diagnosticsFault)
        assertEquals(85, t.engineTempC)
        assertTrue(t.generalWarningLegacy); assertFalse(t.sideStandTellTaleLegacy)
        assertEquals(50, t.backlightPct)
        assertEquals(2, t.rideMode)

        val cold = ApacheCodec.decode(frame(0x11, 13 to 20, 17 to 0x0A)) as Telemetry.Status
        assertEquals(0, cold.engineTempC)
        assertEquals(3, cold.rideMode)
        assertFalse(cold.diagnosticsFault)
    }

    @Test fun gearAndRideModeRules() {
        assertEquals(0, ApacheCodec.gearFromRaw(0))
        assertEquals(6, ApacheCodec.gearFromRaw(6))
        assertNull(ApacheCodec.gearFromRaw(7))
        assertEquals(0, ApacheCodec.gearFromRaw(8))
        assertNull(ApacheCodec.gearFromRaw(9))
        assertEquals(listOf(0, 1, 2, 3, 0, 0, 3, 3, 0), listOf(0, 1, 2, 3, 4, 8, 9, 12, 13).map(ApacheCodec::rideModeFromNibble))
    }

    /** Trip 1234 / 10 km; trip fuel 27 / 10 L. */
    @Test fun decodeRange0x12() {
        val f = frame(
            0x12,
            2 to 15, 3 to 0x00, 4 to 0xC8, 5 to 2, 6 to 4, 7 to 9, 8 to 0x04, 9 to 0xD2,
            10 to 1, 11 to 30, 12 to 45, 13 to 0x00, 14 to 0x1B, 15 to 100, 16 to 0x01,
        )
        val t = ApacheCodec.decode(f) as Telemetry.Range
        assertEquals(15, t.leanAngleRaw)
        assertEquals(200, t.rangeKm)
        assertEquals(2, t.wheelAngleOffset)
        assertEquals(4, t.acceleration)
        assertEquals(9, t.torqueRaw)
        assertEquals(123.4, t.tripKm, 1e-9)
        assertEquals(1, t.tripTimeHour); assertEquals(30, t.tripTimeMin)
        assertEquals(45, t.tripMileageKmpl)
        assertEquals(2.7, t.tripFuelL, 1e-9)
        assertEquals(100, t.overspeedThresholdKmh)
        assertTrue(t.overspeedEnabled)

        val noDte = ApacheCodec.decode(frame(0x12, 3 to 0xFF, 4 to 0xFF)) as Telemetry.Range
        assertNull(noDte.rangeKm); assertFalse(noDte.overspeedEnabled)
    }

    @Test fun decodeLap0x16() {
        val t = ApacheCodec.decode(
            frame(0x16, 2 to 1, 3 to 23, 4 to 45, 5 to 3, 6 to 1, 7 to 20, 8 to 10, 9 to 2, 10 to 1),
        )
        assertEquals(Telemetry.Lap(1, 23, 45, 3, 1, 20, 10, 2, 1), t)
    }

    @Test fun decodeEms0x18() {
        val f = frame(
            0x18,
            2 to 30, 3 to 0x01, 4 to 0x00, 5 to 95, 6 to 100, 7 to 35, 8 to 105, 9 to 0x00, 10 to 0x64,
            11 to 124, 12 to 0x0E, 13 to 0x10, 14 to 0x00, 15 to 0x0A, 16 to 0x00, 17 to 0x05,
        )
        val t = ApacheCodec.decode(f) as Telemetry.Ems
        assertEquals(30, t.engineLoad)
        assertEquals(256, t.accumulatedFuelInjectionTime)
        assertEquals(95, t.manifoldAirPressure)
        assertEquals(100, t.barometricPressure)
        assertEquals(35, t.intakeAirTemperature)
        assertEquals(105, t.engineTempRaw)
        assertEquals(100, t.fuelInjectionTime)
        assertEquals(12.4, t.batteryVolts, 1e-9)
        assertEquals(3600, t.runTimeSinceEngineStart)
        assertEquals(10, t.distanceTraveled)
        assertEquals(5, t.fuelInjectionVolume)
    }

    /**
     * - Front: battery 0x1F * 0.1; temp 0 - 40; b12 = 0x01, hi nibble 0; pressure (0x1 << 8) | 0x1A
     *   = 282 kPa, round(282 * 0.145038 = 40.90) psi.
     * - Rear: b12 = 0x20, hi nibble 2 -> (2 >> 1) & 1 = 1; pressure (0x0 << 8) | 0xFE, round(36.84) psi.
     */
    @Test fun decodeTpmsSamples() {
        val front = ApacheCodec.decodeWire(tpmsSample1, 0xEA) as Telemetry.Tpms
        assertEquals("AABBCCDDEE01", front.sensorMac)
        assertEquals(3.1, front.sensorBatteryV, 1e-9)
        assertEquals(-40, front.tyreTempC)
        assertEquals(TyrePosition.FRONT, front.position)
        assertEquals(282, front.pressureRawKpa)
        assertEquals(41, front.pressurePsi)

        val rear = ApacheCodec.decodeWire(tpmsSample2, 0xEA) as Telemetry.Tpms
        assertEquals("AABBCCDDEE02", rear.sensorMac)
        assertEquals(TyrePosition.REAR, rear.position)
        assertEquals(254, rear.pressureRawKpa)
        assertEquals(37, rear.pressurePsi)
    }

    /** Temp is signed: 0xF0 = -16, - 40. The pressure high bits are treated as 0 when b12 == 0xFF. */
    @Test fun decodeTpmsSignedTempAndUnknownPosition() {
        val warm = ApacheCodec.decode(frame(0x5F, 11 to 65, 12 to 0x12, 13 to 0x34)) as Telemetry.Tpms
        assertEquals(25, warm.tyreTempC)
        assertEquals(0x234, warm.pressureRawKpa)
        val cold = ApacheCodec.decode(frame(0x5F, 11 to 0xF0, 12 to 0xFF, 13 to 200)) as Telemetry.Tpms
        assertEquals(-56, cold.tyreTempC)
        assertNull(cold.position)
        assertEquals(200, cold.pressureRawKpa)
    }

    /**
     * Seen live: RX frames with all 20 bytes zero on the wire, ~4/s. Not the same as an
     * id-0x00 frame with content, or a short zero frame. A real frame whose payload happens to be
     * zero is still telemetry.
     */
    @Test fun allZeroFrameIsNotReadyNotUnknown() {
        val zeros = ByteArray(20)
        assertTrue(ApacheCodec.isNotReady(zeros))
        assertEquals(Telemetry.NotReady, ApacheCodec.decodeWire(zeros, ApacheCodec.MASK_U449))
        assertEquals(Telemetry.NotReady, ApacheCodec.decodeWire(zeros, ApacheCodec.MASK_APACHE))
        assertEquals(Telemetry.NotReady, ApacheCodec.decode(zeros))
        assertTrue(ApacheCodec.decode(frame(0x00, 2 to 1)) is Telemetry.Unknown)
        assertFalse(ApacheCodec.isNotReady(ByteArray(18)))
        assertTrue(ApacheCodec.decodeWire(ApacheCodec.xor(frame(0x10), 0xEB), 0xEB) is Telemetry.Main)
    }

    @Test fun decodeUnknownAndShort() {
        val u = ApacheCodec.decode(frame(0x29)) as Telemetry.Unknown
        assertEquals(0x29, u.id)
        assertTrue(ApacheCodec.decode(bytes(0x5A, 0x10, 0x01)) is Telemetry.Unknown)
    }

    /**
     * On-air 0x11 frames, XOR 0xEB, captured per step
     * (real frames from a key-on test).
     */
    private fun live(hex: String): Telemetry.Status {
        val wire = hex.split(' ').map { it.toInt(16).toByte() }.toByteArray()
        return ApacheCodec.decode(ApacheCodec.xor(wire, 0xEB)) as Telemetry.Status
    }

    /** Plain [10]=20 [13]=11. */
    @Test fun lampsAtRestKeyOnEngineOff() {
        val s = live("5A 11 EB EB E2 EB EA F9 EB 2F CB EB EB FA EB EB EB 9A F9 FF")
        assertTrue(s.milLamp); assertTrue(s.diagnosticsFault)
        assertFalse(s.absLamp); assertFalse(s.leftIndicator); assertFalse(s.rightIndicator); assertFalse(s.highBeamLamp)
        assertFalse(s.clutch); assertFalse(s.brake)
    }

    /** Plain [10]=A0 [13]=31. */
    @Test fun absLampWithMilStillCountsAsMil() {
        val s = live("5A 11 EB EB E2 EB EA F9 EB 2F 4B EB EB DA EB EB EB 9A 99 FF")
        assertTrue(s.absLamp); assertTrue(s.milLamp)
        assertTrue("old `== 32` rule missed this", s.diagnosticsFault)
    }

    /** Plain [13]=13 for left, [13]=35 for right. */
    @Test fun leftAndRightIndicators() {
        val left = live("5A 11 EB EB E2 EB EA F9 EB 2F CB EB EB F8 EB EB EB 9A FB FF")
        assertTrue(left.leftIndicator); assertFalse(left.rightIndicator)
        val right = live("5A 11 EB EB E2 EB EA F9 EB 2F 4B EB EB DE EB EB EB 9A 85 FF")
        assertTrue(right.rightIndicator); assertFalse(right.leftIndicator); assertTrue(right.absLamp)
    }

    /** Plain [3]=01. */
    @Test fun clutchFromLiveFrame() {
        val s = live("5A 11 EB EA E2 EB EA F9 EB 2F CB EB EB FA EB EB EB 9A FA FF")
        assertTrue(s.clutch); assertFalse(s.brake)
    }
}
