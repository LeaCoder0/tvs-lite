package io.github.leacoder0.tvslite.ble

import java.math.BigInteger
import java.time.LocalDateTime
import kotlin.math.roundToInt

/**
 * Apache-family (SmartXonnect) frame codec. Pure Kotlin; no Android imports.
 *
 * Source: static analysis of TVS Connect 8.14.2 ("report" in comments = unpublished protocol notes).
 * Labels in comments: [O] observed in decompiled code, [I] inferred, [?] unknown.
 *
 * Frames are 20 bytes: [0] start, [1] id, [2..17] payload, [18] checksum (when used), [19] 0xFF.
 * Wire transform: bytes 2..n-2 XOR mask, bytes 0-1 kept, last byte forced to 0xFF. The same
 * function encrypts and decrypts. [O]
 */
object ApacheCodec {
    const val FRAME_LEN = 20

    /** U449/U469 `5B 4A` is 18 bytes on the wire (see [buildMobileStatus]). [O] */
    const val MOBILE_STATUS_LEN = FRAME_LEN
    /** XOR mask for APACHE_U449 / U469 (RTR 160 / 180). [O] */
    const val MASK_U449 = 0xEB
    /** XOR mask for the other isApacheSeries models. [O] */
    const val MASK_APACHE = 0xEA
    val KNOWN_MASKS = listOf(MASK_U449, MASK_APACHE)

    const val START_VEHICLE = 0x5A
    const val START_MOBILE = 0x5B
    const val END_BYTE = 0xFF

    const val ID_MAIN = 0x10
    const val ID_STATUS = 0x11
    const val ID_RANGE = 0x12
    const val ID_LAP = 0x16
    const val ID_EMS = 0x18
    const val ID_TPMS = 0x5F

    const val CMD_MOBILE_STATUS = 0x4A
    const val CMD_RIDER_NAME = 0x52
    const val CMD_CALLER = 0x43
    /** `5B 73` calibration write (report settings-u449.md §3.2). [O] */
    const val CMD_CALIBRATION = 0x73
    /** Byte [2] of `5B 73`: the Kotlin default `sub = 8` of sendCalibrationUpdate (mask bit 2). [O] */
    const val CALIBRATION_SUB = 0x08
    /** ApacheMobileToCluster.sendFollowMeHeadLampTimer -> id 0x12; sendIdleStartStopTimer -> id 0x09. [O] */
    const val CAL_ID_FOLLOW_ME = 0x12
    const val CAL_ID_ISS = 0x09

    /**
     * RX frame ids this app knows: the decoded ones plus 0x19 (seen live, ignored by stock too).
     * Anything else after a settings write is flagged as evidence (settings_history.unknown_rx).
     */
    val KNOWN_RX_IDS = setOf(ID_MAIN, ID_STATUS, ID_RANGE, ID_LAP, ID_EMS, 0x19, ID_TPMS)

    /** `5B 4F` navigation instruction and `5B 4C` custom text (nav/NavFrameBuilder): may carry road names. */
    const val CMD_NAV_TEXT = 0x4F
    const val CMD_CUSTOM_TEXT = 0x4C

    /**
     * Text frames: `5B 43` caller and `5B 52` rider name carry names / numbers, `5B 4F` / `5B 4C`
     * road and place names. Never stored or shown in logs.
     */
    private val TEXT_CMDS = setOf(CMD_CALLER, CMD_RIDER_NAME, CMD_NAV_TEXT, CMD_CUSTOM_TEXT)

    /** `5B 4A` [3] when the overspeed alert is off (stock sendApacheMobileData). [O] */
    const val OVERSPEED_OFF_KMH = 120

    /** BluetoothUtil.getMissedCalls caps the count at 99 (report §10.3). [O] */
    const val MISSED_CALLS_MAX = 99

    /** Max text length for 5B 52 / 5B 43 / 5B 4C text frames: bytes 2..18. [O] */
    const val TEXT_MAX = 17


    /** XOR bytes 2..size-2 with [mask]; keep bytes 0-1; force the last byte to 0xFF. Involution. */
    fun xor(frame: ByteArray, mask: Int): ByteArray {
        if (frame.size < 3) return frame.copyOf()
        val out = frame.copyOf()
        for (i in 2 until out.size - 1) out[i] = (out[i].toInt() xor mask).toByte()
        out[out.size - 1] = END_BYTE.toByte()
        return out
    }

    private fun sum0to17(frame: ByteArray): Int {
        var s = 0
        for (i in 0 until 18) s += frame[i].toInt() and 0xFF
        return s
    }

    /** cs = 255 - (sum(b[0..17]) % 256). [O] BluetoothUtil.addChecksum */
    fun checksum(frame: ByteArray): Int {
        require(frame.size >= 18) { "frame too short: ${frame.size}" }
        return 255 - (sum0to17(frame) % 256)
    }

    /** Copy of a plaintext 20-byte frame with [18] = checksum and [19] = 0xFF. */
    fun withChecksum(frame: ByteArray): ByteArray {
        require(frame.size == FRAME_LEN) { "frame must be $FRAME_LEN bytes" }
        val out = frame.copyOf()
        out[18] = checksum(out).toByte()
        out[19] = END_BYTE.toByte()
        return out
    }

    /** valid <=> cs + sum % 256 == 255 on a plaintext (already XOR-ed back) frame. [O] isValidChecksum */
    fun isChecksumValid(frame: ByteArray): Boolean {
        if (frame.size != FRAME_LEN) return false
        return (frame[18].toInt() and 0xFF) + sum0to17(frame) % 256 == 255
    }

    /**
     * Returns the mask under which the most raw (wire) frames have valid checksums, or null if no
     * mask validates any frame, or two masks tie. The stock app never checks RX checksums
     * (report §8 Q5), so the bike may not send valid ones; callers need a fallback.
     */
    fun detectMask(rawFrames: List<ByteArray>, masks: List<Int> = KNOWN_MASKS): Int? {
        val frames = rawFrames.filter { it.size == FRAME_LEN }
        if (frames.isEmpty()) return null
        val scores = masks.associateWith { m -> frames.count { isChecksumValid(xor(it, m)) } }
        val best = scores.maxByOrNull { it.value } ?: return null
        if (best.value == 0) return null
        if (scores.count { it.value == best.value } > 1) return null
        return best.key
    }


    /**
     * Mobile status `5B 4A`, sent every 2 s, no checksum. [O] BlePacketsProvider.sendApacheMobileData
     * (U449/U469 branch, smali-verified).
     */
    data class MobileStatus(
        /** Phone signal level; written as the decimal digit before the battery digit, parsed as hex. */
        val signal: Int,
        /** Phone battery bucket 0..5, see [batteryBucket]. */
        val batteryBucket: Int,
        /** Overspeed alert limit in km/h; the app default is 120. */
        val overspeedLimitKmh: Int = 120,
        /** 12-hour clock hour, 1..12 (the app formats with "hh"). */
        val hour12: Int,
        val minute: Int,
        val second: Int,
        val pm: Boolean,
        /** New missed calls; written clamped to 0..[MISSED_CALLS_MAX] (stock cap). */
        val missedCalls: Int = 0,
        /** Raw network-type code from the app's getCurrentNetworkType(); encoding unknown [?]. */
        val networkType: Int = 0,
        val day: Int,
        /** 1-based month. */
        val month: Int,
        /** Full year or two-digit year; written as year % 100. */
        val year: Int,
        /** Voice-assist status byte as written at [16]; the app writes hex("${status}0"). */
        val voiceAssistStatus: Int = 0,
    ) {
        companion object {
            fun at(
                now: LocalDateTime,
                signal: Int,
                batteryPercent: Int,
                overspeedLimitKmh: Int = 120,
                missedCalls: Int = 0,
                networkType: Int = 0,
            ): MobileStatus {
                val h = now.hour % 12
                return MobileStatus(
                    signal = signal,
                    batteryBucket = batteryBucket(batteryPercent),
                    overspeedLimitKmh = overspeedLimitKmh,
                    hour12 = if (h == 0) 12 else h,
                    minute = now.minute,
                    second = now.second,
                    pm = now.hour >= 12,
                    missedCalls = missedCalls,
                    networkType = networkType,
                    day = now.dayOfMonth,
                    month = now.monthValue,
                    year = now.year,
                )
            }
        }
    }

    /**
     * Phone battery % -> bucket 0..5. From smali BluetoothUtil.getIceBatteryLevel (not in the report
     * tables): [0,10)->0, [10,20)->1, [20,40)->2, [40,60)->3, [60,80)->4, [80,100]->5, else 0.
     */
    fun clampMissedCalls(count: Int): Int = count.coerceIn(0, MISSED_CALLS_MAX)

    fun batteryBucket(percent: Int): Int = when (percent) {
        in 0 until 10 -> 0
        in 10 until 20 -> 1
        in 20 until 40 -> 2
        in 40 until 60 -> 3
        in 60 until 80 -> 4
        in 80..100 -> 5
        else -> 0
    }

    /**
     * Plaintext `5B 4A` frame (XOR it with [xor] before writing).
     * [2] hi nibble signal / lo nibble battery bucket; [3] overspeed; [6] hour12; [7] min; [8] sec;
     * [9] AM 0 / PM 1; [10] missed calls; [11] network type; [12] day; [13] month (1-based);
     * [14] year % 100; [16] voice-assist status; [17], [18] = 0; [19] end 0xFF. No checksum. [O]
     * 20 bytes like every frame: BlePacketsProvider.sendApacheMobileData builds an 18-byte body, then
     * at :goto_271 appends zeros to 20 - (len + 1) and the 1-byte {-1} end array (bArr11). An
     * earlier 18-byte version read only the caller and missed this tail; it likely made the
     * cluster ignore our phone status (no caller names shown).
     */
    fun buildMobileStatus(s: MobileStatus): ByteArray {
        val f = ByteArray(MOBILE_STATUS_LEN)
        f[0] = START_MOBILE.toByte()
        f[1] = CMD_MOBILE_STATUS.toByte()
        f[2] = (((s.signal and 0x0F) shl 4) or (s.batteryBucket and 0x0F)).toByte()
        f[3] = s.overspeedLimitKmh.toByte()
        f[6] = s.hour12.toByte()
        f[7] = s.minute.toByte()
        f[8] = s.second.toByte()
        f[9] = (if (s.pm) 1 else 0).toByte()
        f[10] = clampMissedCalls(s.missedCalls).toByte()
        f[11] = s.networkType.toByte()
        f[12] = s.day.toByte()
        f[13] = s.month.toByte()
        f[14] = (s.year % 100).toByte()
        f[16] = s.voiceAssistStatus.toByte()
        f[19] = END_BYTE.toByte()
        return f
    }

    /**
     * Plaintext `5B 73` calibration write, BlePacketsProvider.sendCalibrationUpdate(value, id, sub = 8)
     * byte for byte [O]:
     * [0..1] 5B 73; [2] sub 0x08; [3] id; [4] LEN = BigInteger.valueOf(v).toByteArray().size (minimal
     * two's complement); [5..8] = zeros(4 - LEN) ++ reverse(those bytes) (zero padding first, then
     * little-endian); [9] inner checksum [calibrationChecksum]; [10..18] 0; [19] FF.
     * No outer checksum: stock writes it with `addChecksum = false`. XOR it with [xor] before writing.
     * [valueMs] must be >= 0 (stock timers send seconds * 1000). An Int never needs LEN 5, the case
     * where stock throws and sends nothing.
     */
    fun buildCalibrationWrite(id: Int, valueMs: Int): ByteArray {
        require(valueMs >= 0) { "calibration value must be >= 0: $valueMs" }
        require(id in 0..0xFF) { "calibration id out of range: $id" }
        val be = BigInteger.valueOf(valueMs.toLong()).toByteArray()
        check(be.size <= 4)
        val data = ByteArray(4 - be.size) + be.reversedArray()
        val f = ByteArray(FRAME_LEN)
        f[0] = START_MOBILE.toByte()
        f[1] = CMD_CALIBRATION.toByte()
        f[2] = CALIBRATION_SUB.toByte()
        f[3] = id.toByte()
        f[4] = be.size.toByte()
        data.copyInto(f, 5)
        f[9] = calibrationChecksum(CALIBRATION_SUB, id, data).toByte()
        f[19] = END_BYTE.toByte()
        return f
    }

    /**
     * BlePacketsProvider.getChecksum(sub, id, 4, d...) [O]: (256 - (sub + id + 4 + sum(data)) % 256) and 0xFF.
     * The length term is the padded array length (always 4), NOT byte [4] (LEN); the two agree only
     * when LEN = 4.
     */
    fun calibrationChecksum(sub: Int, id: Int, data: ByteArray): Int {
        require(data.size == 4) { "calibration data is 4 bytes" }
        val sum = sub + id + data.size + data.sumOf { it.toInt() and 0xFF }
        return (256 - sum % 256) and 0xFF
    }

    /** Frame id (byte [1]); the XOR leaves bytes 0-1 alone, so wire and plaintext agree. */
    fun frameId(frame: ByteArray): Int? = frame.getOrNull(1)?.toInt()?.and(0xFF)

    /**
     * Cluster text rule [O]: at most 17 chars; emoji -> '@'; any other char outside [A-Za-z0-9 ]
     * -> 'X'. Emoji detection is approximate [I]: supplementary-plane code points and the common
     * BMP symbol/dingbat blocks. Emoji variation selectors (U+FE0F) and ZWJ (U+200D) are dropped.
     */
    fun sanitizeText(text: String): String {
        val sb = StringBuilder()
        var i = 0
        while (i < text.length && sb.length < TEXT_MAX) {
            val cp = text.codePointAt(i)
            i += Character.charCount(cp)
            if (cp == 0xFE0F || cp == 0x200D) continue
            sb.append(
                when {
                    cp in 'A'.code..'Z'.code || cp in 'a'.code..'z'.code ||
                        cp in '0'.code..'9'.code || cp == ' '.code -> cp.toChar()
                    isEmoji(cp) -> '@'
                    else -> 'X'
                },
            )
        }
        return sb.toString()
    }

    private fun isEmoji(cp: Int): Boolean =
        cp >= 0x1F000 || cp in 0x2600..0x27BF || cp in 0x2B00..0x2BFF || cp in 0x2300..0x23FF

    /** Plaintext `5B 52` rider name: [2..18] sanitized ASCII, zero-padded, no checksum. [O] */
    fun buildRiderName(name: String): ByteArray = buildText(CMD_RIDER_NAME, name)

    /**
     * Caller text, as in TelephonyUtils.writeApacheCallerInformationToCluster [O]: the contact name if
     * non-empty, else the number; every "+91" is removed from either.
     */
    fun callerText(contactName: String?, number: String): String =
        (contactName?.takeIf { it.isNotEmpty() } ?: number).replace("+91", "")

    /** Plaintext `5B 43` incoming caller: same text rules and layout as [buildRiderName]. [O] */
    fun buildCallerName(text: String): ByteArray = buildText(CMD_CALLER, text)

    /** A `5B 43` / `5B 52` / `5B 4F` / `5B 4C` text frame (bytes 0-1 are not XOR-ed, so wire and plaintext alike). */
    fun isTextFrame(frame: ByteArray): Boolean =
        frame.size >= 2 && (frame[0].toInt() and 0xFF) == START_MOBILE && (frame[1].toInt() and 0xFF) in TEXT_CMDS

    /** Hex for logs and raw capture: text frames keep only their header, "5B 43 <redacted 18 bytes>". */
    fun logHex(frame: ByteArray): String =
        if (isTextFrame(frame)) "${frame.copyOfRange(0, 2).toHex()} <redacted ${frame.size - 2} bytes>" else frame.toHex()

    private fun buildText(cmd: Int, text: String): ByteArray {
        val f = ByteArray(FRAME_LEN)
        f[0] = START_MOBILE.toByte()
        f[1] = cmd.toByte()
        sanitizeText(text).forEachIndexed { idx, c -> f[2 + idx] = c.code.toByte() }
        f[19] = END_BYTE.toByte()
        return f
    }


    private fun ByteArray.u8(i: Int): Int = this[i].toInt() and 0xFF
    private fun ByteArray.u16(i: Int): Int = (u8(i) shl 8) or u8(i + 1)
    private fun ByteArray.u24(i: Int): Int = (u8(i) shl 16) or (u8(i + 1) shl 8) or u8(i + 2)
    private fun Int.bit(n: Int): Boolean = (this shr n) and 1 == 1

    /**
     * A 20-byte all-zero frame (id 0x00, every byte 0). Seen live at ~4/s on sessions opened as the
     * bike powers on, until a reconnect; treated as "cluster not ready". Checked on the wire bytes
     * (the XOR leaves bytes 0-1 alone, so it is mask-independent) and on plaintext alike.
     */
    fun isNotReady(frame: ByteArray): Boolean = frame.size == FRAME_LEN && frame.all { it.toInt() == 0 }

    /** Decode a wire frame: all-zero -> [Telemetry.NotReady], else XOR with [mask] and [decode]. */
    fun decodeWire(raw: ByteArray, mask: Int): Telemetry =
        if (isNotReady(raw)) Telemetry.NotReady else decode(xor(raw, mask))

    /** Decode a plaintext (already XOR-ed back) frame, switching on byte [1]. Big-endian unsigned. */
    fun decode(frame: ByteArray): Telemetry {
        if (frame.size != FRAME_LEN) return Telemetry.Unknown(frame.getOrNull(1)?.toInt()?.and(0xFF) ?: -1, frame.toHex())
        if (isNotReady(frame)) return Telemetry.NotReady
        return when (frame.u8(1)) {
            ID_MAIN -> decodeMain(frame)
            ID_STATUS -> decodeStatus(frame)
            ID_RANGE -> decodeRange(frame)
            ID_LAP -> decodeLap(frame)
            ID_EMS -> decodeEms(frame)
            ID_TPMS -> decodeTpms(frame)
            else -> Telemetry.Unknown(frame.u8(1), frame.toHex())
        }
    }

    private fun decodeMain(f: ByteArray): Telemetry.Main {
        val sw = f.u8(11)
        val z60 = f.u8(12)
        return Telemetry.Main(
            speedKmh = f.u8(2),
            odometerKm = f.u24(3) / 10.0,
            fuelRaw = f.u8(6),
            averageSpeedKmh = f.u8(7),
            mileageKmpl = f.u8(8),
            topSpeedKmh = f.u8(9),
            throttlePct = f.u8(10),
            switchStatus = sw,
            ignitionOn = sw.bit(7),
            voiceAssistButton = sw.bit(2),
            zeroTo60s = if (z60 == 0xFF) null else z60 / 10.0,
            averageMileageKmpl = f.u8(13),
            tripFMeterRaw = f.u16(14),
            engineRpm = f.u16(16),
        )
    }

    private fun decodeStatus(f: ByteArray): Telemetry.Status {
        val b2 = f.u8(2)
        val s1 = f.u8(3)
        val gearRaw = f.u8(5)
        val diag = f.u8(10)
        val b13 = f.u8(13)
        val b14 = f.u8(14)
        val b17 = f.u8(17)
        return Telemetry.Status(
            fuelSensorRaw = b2,
            sideStandSensor = b2.bit(4),
            lowBatteryLegacy = b2.bit(6),
            vehicleState1 = s1,
            sideStand = s1.bit(6),
            clutch = s1.bit(0),
            brake = s1.bit(1),
            eStartSwitch = s1.bit(4),
            serviceReminderRaw = f.u8(4),
            gearRaw = gearRaw,
            gear = gearFromRaw(gearRaw),
            batteryVoltageRaw = f.u8(6),
            softwareVersion = f.u8(7),
            milBlinkCode = f.u8(8),
            vehicleModel = f.u8(9),
            vehicleDiagnostics = diag,
            diagnosticsFault = diag.bit(5),
            turnIndicatorRaw = f.u8(12),
            engineTempRaw = b13,
            engineTempC = maxOf(0, b13 - 25),
            leftIndicator = b13.bit(1),
            rightIndicator = b13.bit(2),
            highBeamLamp = b13.bit(3),
            absLamp = b13.bit(5),
            milLamp = diag.bit(5),
            screenMatrixRaw = b14,
            generalWarningLegacy = b14.bit(5),
            sideStandTellTaleLegacy = b14.bit(4),
            vehicleState3 = f.u8(15),
            absMilBlinkCode = f.u8(16),
            vehicleModeRaw = b17,
            backlightPct = (b17 shr 4) * 10,
            rideMode = rideModeFromNibble(b17 and 0x0F),
        )
    }

    /** 0 = neutral, 1..6 = gear, 8 -> 0, 7 or > 8 -> null (the app ignores those). [O] */
    fun gearFromRaw(raw: Int): Int? = when (raw) {
        in 0..6 -> raw
        8 -> 0
        else -> null
    }

    /** ApacheUtils.getApacheModesForRidingPattern: 0,1,2,3 as-is; 9..12 -> 3; else 0. [O] */
    fun rideModeFromNibble(n: Int): Int = when (n) {
        0, 1, 2, 3 -> n
        in 9..12 -> 3
        else -> 0
    }

    private fun decodeRange(f: ByteArray): Telemetry.Range {
        val dte = f.u16(3)
        return Telemetry.Range(
            leanAngleRaw = f.u8(2),
            rangeKm = if (dte == 0xFFFF) null else dte,
            wheelAngleOffset = f.u8(5),
            acceleration = f.u8(6),
            torqueRaw = f.u8(7),
            tripKm = f.u16(8) / 10.0,
            tripTimeHour = f.u8(10),
            tripTimeMin = f.u8(11),
            tripMileageKmpl = f.u8(12),
            tripFuelL = f.u16(13) / 10.0,
            overspeedThresholdKmh = f.u8(15),
            overspeedEnabled = f.u8(16).bit(0),
        )
    }

    private fun decodeLap(f: ByteArray) = Telemetry.Lap(
        lapMin = f.u8(2), lapSec = f.u8(3), lapMs = f.u8(4), lapNumber = f.u8(5),
        bestLapMin = f.u8(6), bestLapSec = f.u8(7), bestLapMs = f.u8(8), bestLapNumber = f.u8(9),
        lapTrigger = f.u8(10),
    )

    private fun decodeEms(f: ByteArray) = Telemetry.Ems(
        engineLoad = f.u8(2),
        accumulatedFuelInjectionTime = f.u16(3),
        manifoldAirPressure = f.u8(5),
        barometricPressure = f.u8(6),
        intakeAirTemperature = f.u8(7),
        engineTempRaw = f.u8(8),
        fuelInjectionTime = f.u16(9),
        batteryVolts = f.u8(11) * 0.1,
        runTimeSinceEngineStart = f.u16(12),
        distanceTraveled = f.u16(14),
        fuelInjectionVolume = f.u16(16),
    )

    /** U449 kPa -> psi factor. [O] */
    const val KPA_TO_PSI = 0.145038

    /**
     * When b12 == 0xFF the app reports position -1 and uses 0 for the pressure high bits. [O smali]
     * Tyre temperature is the signed byte [11] - 40. [O]
     */
    private fun decodeTpms(f: ByteArray): Telemetry.Tpms {
        val b12 = f.u8(12)
        val unknownPos = b12 == 0xFF
        val hi = if (unknownPos) 0 else b12 and 0x0F
        val raw = (hi shl 8) or f.u8(13)
        return Telemetry.Tpms(
            sensorMac = f.copyOfRange(4, 10).toHex(separator = ""),
            sensorBatteryV = f.u8(10) * 0.1,
            tyreTempC = f[11].toInt() - 40,
            position = if (unknownPos) null else tyrePosition(b12 shr 4),
            pressureRawKpa = raw,
            pressurePsi = (raw * KPA_TO_PSI).roundToInt(),
        )
    }

    /**
     * extractThirdBit [O smali]: first decimal digit of the hi nibble, then (d >> 1) & 1;
     * 0 -> front, 1 -> rear (meaning [I]).
     */
    private fun tyrePosition(hiNibble: Int): TyrePosition {
        val d = hiNibble.toString().first().digitToInt()
        return if ((d shr 1) and 1 == 0) TyrePosition.FRONT else TyrePosition.REAR
    }
}

enum class TyrePosition { FRONT, REAR }

fun ByteArray.toHex(separator: String = " "): String =
    joinToString(separator) { "%02X".format(it.toInt() and 0xFF) }

/** Decoded bike -> phone telemetry. All raw fields are unsigned bytes / big-endian words. */
sealed class Telemetry {
    /** 0x10 SpeedOMeter1 (main dashboard). */
    data class Main(
        val speedKmh: Int,
        /** raw / 10, km (unit [I]). */
        val odometerKm: Double,
        /** % on the new stack, but the legacy parser uses `& 0x0F` (bars) [?]. */
        val fuelRaw: Int,
        /** Parsed but ignored by the app (it computes its own mean). */
        val averageSpeedKmh: Int,
        /** Instant mileage, used by the app when speed > 0; unit [I]. */
        val mileageKmpl: Int,
        val topSpeedKmh: Int,
        val throttlePct: Int,
        /** switchStatus / locationTag; also the call action (1 accept, 2 reject, 3 SMS, 4 voice). */
        val switchStatus: Int,
        /** bit7 of [11] (checkVehicleIGOnOFF). BleEngine reads an ignition flag from [12] instead [?]. */
        val ignitionOn: Boolean,
        val voiceAssistButton: Boolean,
        /** raw / 10 s; null when raw == 0xFF. */
        val zeroTo60s: Double?,
        /** unit [I]. */
        val averageMileageKmpl: Int,
        /** Parsed by the app with no consumer; meaning [?]. */
        val tripFMeterRaw: Int,
        val engineRpm: Int,
    ) : Telemetry()

    /** 0x11 SpeedOMeter2 (status / tell-tales). */
    data class Status(
        /** [2]: stored as the fuel-sensor-failure byte. */
        val fuelSensorRaw: Int,
        /** [2] bit4: side-stand sensor. */
        val sideStandSensor: Boolean,
        /** [2] bit6: legacy low-battery flag. */
        val lowBatteryLegacy: Boolean,
        val vehicleState1: Int,
        val sideStand: Boolean,
        val clutch: Boolean,
        val brake: Boolean,
        val eStartSwitch: Boolean,
        /** Unit unknown [?]. */
        val serviceReminderRaw: Int,
        val gearRaw: Int,
        /** 0 = neutral, 1..6; null = value the app ignores (7 or > 8). */
        val gear: Int?,
        /** Formatted %.1f by the app; likely volts x 10 [I]. */
        val batteryVoltageRaw: Int,
        val softwareVersion: Int,
        val milBlinkCode: Int,
        /** Legacy: 196 Apache, 161 Ntorq, 162 EV, 179 HEV. */
        val vehicleModel: Int,
        val vehicleDiagnostics: Int,
        /**
         * [10] bit5 (stock "legacy MIL bit5"). Formerly `== 32`, which missed it whenever bit7 (ABS)
         * was also set (0xA0 seen live). Same signal as [milLamp]; kept for the stock name.
         */
        val diagnosticsFault: Boolean,
        val turnIndicatorRaw: Int,
        /** [13] also carries legacy tell-tale bits; the overlap with temperature is suspicious [?]. */
        val engineTempRaw: Int,
        /** max(0, raw - 25) °C. */
        val engineTempC: Int,
        /**
         * [13] tell-tales, confirmed by a live key-on test: bit1 left and
         * bit2 right indicator. [13] is sent ~1 Hz, so blinks alias. bit0 = neutral (shown via gear).
         */
        val leftIndicator: Boolean,
        val rightIndicator: Boolean,
        /** [13] bit3: high-beam lamp, confirmed live (71/71 frames with the engine running). The bike only lights it with the engine running; flashes show as single frames. */
        val highBeamLamp: Boolean,
        /** [13] bit5, toggling together with [10] bit7 for a whole key-on session: likely the ABS warning lamp [I]. */
        val absLamp: Boolean,
        /**
         * [10] bit5: engine-check (MIL) lamp [I]. Set (0x20) for the whole key-on/engine-off
         * session, which is normal for a MIL before start; [10] bit7 rides along with [13] bit5 (ABS).
         */
        val milLamp: Boolean,
        val screenMatrixRaw: Int,
        val generalWarningLegacy: Boolean,
        val sideStandTellTaleLegacy: Boolean,
        val vehicleState3: Int,
        val absMilBlinkCode: Int,
        val vehicleModeRaw: Int,
        /** hi nibble x 10. */
        val backlightPct: Int,
        /** 0..3; names (Urban/Rain/Sport) not confirmed [?]. */
        val rideMode: Int,
    ) : Telemetry() {
        /** Likely raw / 10 V [I]. */
        val batteryVoltsGuess: Double get() = batteryVoltageRaw / 10.0
    }

    /** 0x12 SpeedOMeter3 (range / trip / lean). */
    data class Range(
        /** Raw degrees; sign / offset unknown [?]. */
        val leanAngleRaw: Int,
        /** DTE km (unit [I]); null when raw == 0xFFFF (the app shows 0). */
        val rangeKm: Int?,
        val wheelAngleOffset: Int,
        /** Parsed but unused by the app. */
        val acceleration: Int,
        /** Unit [?]. */
        val torqueRaw: Int,
        /** raw / 10 km. */
        val tripKm: Double,
        /** Overwritten by the app's own timer. */
        val tripTimeHour: Int,
        val tripTimeMin: Int,
        /** unit [I]. */
        val tripMileageKmpl: Int,
        /** raw / 10 L (unit [I]). */
        val tripFuelL: Double,
        val overspeedThresholdKmh: Int,
        val overspeedEnabled: Boolean,
    ) : Telemetry()

    /** 0x16 SpeedOMeter4 (lap timer). Raw fields. */
    data class Lap(
        val lapMin: Int, val lapSec: Int, val lapMs: Int, val lapNumber: Int,
        val bestLapMin: Int, val bestLapSec: Int, val bestLapMs: Int, val bestLapNumber: Int,
        val lapTrigger: Int,
    ) : Telemetry()

    /** 0x18 SpeedOMeter5 (EMS). All raw with unknown units except battery voltage. */
    data class Ems(
        val engineLoad: Int,
        val accumulatedFuelInjectionTime: Int,
        val manifoldAirPressure: Int,
        val barometricPressure: Int,
        val intakeAirTemperature: Int,
        /** raw - 25 °C on U712/U713 only; kept raw here. */
        val engineTempRaw: Int,
        val fuelInjectionTime: Int,
        /** raw x 0.1 V. */
        val batteryVolts: Double,
        val runTimeSinceEngineStart: Int,
        val distanceTraveled: Int,
        val fuelInjectionVolume: Int,
    ) : Telemetry()

    /** 0x5F TPMS. */
    data class Tpms(
        val sensorMac: String,
        /** raw x 0.1 V. */
        val sensorBatteryV: Double,
        /** signed byte - 40 °C. */
        val tyreTempC: Int,
        /** null when byte 12 == 0xFF. */
        val position: TyrePosition?,
        /** ((b12 & 0x0F) << 8) | b13; kPa on U449. */
        val pressureRawKpa: Int,
        /** U449: round(raw x 0.145038). */
        val pressurePsi: Int,
    ) : Telemetry()

    data class Unknown(val id: Int, val hex: String) : Telemetry()

    /** All-zero frame: the cluster is up but not sending data yet ([ApacheCodec.isNotReady]). */
    data object NotReady : Telemetry()
}
