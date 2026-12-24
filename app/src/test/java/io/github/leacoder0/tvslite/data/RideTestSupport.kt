package io.github.leacoder0.tvslite.data

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import io.github.leacoder0.tvslite.ble.BikeState
import io.github.leacoder0.tvslite.ble.ConnectionStatus
import io.github.leacoder0.tvslite.ble.Telemetry

fun memoryStore(): RideStore = RideStore.create(JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY))

fun mainFrame(speed: Int = 0, rpm: Int = 0, odo: Double = 10041.1, fuel: Int = 40, throttle: Int = 0, ignition: Boolean = false) =
    Telemetry.Main(
        speedKmh = speed, odometerKm = odo, fuelRaw = fuel, averageSpeedKmh = 0, mileageKmpl = 0,
        topSpeedKmh = 131, throttlePct = throttle, switchStatus = 0, ignitionOn = ignition,
        voiceAssistButton = false, zeroTo60s = 9.9, averageMileageKmpl = 0, tripFMeterRaw = 0, engineRpm = rpm,
    )

fun status(rideMode: Int = 1, gear: Int? = 0) = Telemetry.Status(
    fuelSensorRaw = 0, sideStandSensor = false, lowBatteryLegacy = false, vehicleState1 = 0, sideStand = false,
    clutch = false, brake = false, eStartSwitch = false, serviceReminderRaw = 0xFF, gearRaw = gear ?: 7, gear = gear,
    batteryVoltageRaw = 0, softwareVersion = 0x12, milBlinkCode = 0, vehicleModel = 0, vehicleDiagnostics = 0,
    diagnosticsFault = false, turnIndicatorRaw = 0, engineTempRaw = 0, engineTempC = 0,
    leftIndicator = false, rightIndicator = false, highBeamLamp = false, absLamp = false, milLamp = false,
    screenMatrixRaw = 0,
    generalWarningLegacy = false, sideStandTellTaleLegacy = false, vehicleState3 = 0, absMilBlinkCode = 0,
    vehicleModeRaw = 0, backlightPct = 0, rideMode = rideMode,
)

fun range(lean: Int) = Telemetry.Range(
    leanAngleRaw = lean, rangeKm = null, wheelAngleOffset = 0, acceleration = 0, torqueRaw = 0, tripKm = 0.0,
    tripTimeHour = 0, tripTimeMin = 0, tripMileageKmpl = 0, tripFuelL = 0.0, overspeedThresholdKmh = 0,
    overspeedEnabled = false,
)

fun ems(volts: Double = 12.5) = Telemetry.Ems(
    engineLoad = 0, accumulatedFuelInjectionTime = 0, manifoldAirPressure = 0, barometricPressure = 0,
    intakeAirTemperature = 0, engineTempRaw = 0, fuelInjectionTime = 0, batteryVolts = volts,
    runTimeSinceEngineStart = 0, distanceTraveled = 0, fuelInjectionVolume = 0,
)

/** A connected bike whose last frame arrived at [now]. */
fun live(now: Long, main: Telemetry.Main?, status: Telemetry.Status? = status(), lean: Int? = null) = BikeState(
    connection = ConnectionStatus.Connected, main = main, status = status, gear = status?.gear,
    range = lean?.let { range(it) }, ems = ems(), lastFrameAt = now,
)

/** Drives [rec] from [from] (inclusive) to [to] (exclusive) every [stepMs] with [state]. */
fun drive(rec: RideRecorder, from: Long, to: Long, stepMs: Long = 250, state: (Long) -> BikeState): Long {
    var t = from
    while (t < to) {
        rec.onState(state(t), t)
        t += stepMs
    }
    return t
}
