package io.github.leacoder0.tvslite.data

import android.content.Context
import android.content.SharedPreferences
import app.cash.sqldelight.driver.android.AndroidSqliteDriver
import io.github.leacoder0.tvslite.ble.BikeRepository
import io.github.leacoder0.tvslite.settings.BikeSettings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.File
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/**
 * App-wide owner of the ride DB, the "Keep raw bike frames" setting and the recording loop that
 * [io.github.leacoder0.tvslite.ble.BikeService] starts and stops. All recorder and buffered DB work runs on
 * one serial background dispatcher, never on the BLE or main thread.
 */
object Rides {
    const val DB_NAME = "tvs_lite.db"
    private const val PREFS = "rides"
    private const val KEY_KEEP_RAW = "keep_raw_frames"
    private const val TICK_MS = 1_000L
    private const val SWEEP_EVERY_MS = 24L * 60 * 60 * 1000

    @OptIn(ExperimentalCoroutinesApi::class)
    private val serial = Dispatchers.IO.limitedParallelism(1)
    private val scope = CoroutineScope(SupervisorJob() + serial)

    private lateinit var prefs: SharedPreferences
    lateinit var store: RideStore
        private set
    /** Settings-write evidence (same DB). */
    lateinit var settingsHistory: SettingsHistoryStore
        private set

    private val _keepRawFrames = MutableStateFlow(true)
    val keepRawFrames: StateFlow<Boolean> = _keepRawFrames.asStateFlow()

    private val _activeRideId = MutableStateFlow<Long?>(null)
    /** Id of the ride currently being recorded, if any. */
    val activeRideId: StateFlow<Long?> = _activeRideId.asStateFlow()

    private var recording: Job? = null
    private var recorder: RideRecorder? = null

    @Synchronized
    fun init(context: Context) {
        if (::store.isInitialized) return
        val app = context.applicationContext
        prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        _keepRawFrames.value = prefs.getBoolean(KEY_KEEP_RAW, true)
        val driver = AndroidSqliteDriver(TvsLiteDb.Schema, app, DB_NAME)
        store = RideStore(driver)
        settingsHistory = SettingsHistoryStore(driver)
    }

    /**
     * Startup fuel backfill (schema v4): NULL fuel_counts recomputed from stored raw frames, then
     * refuels detected across the history; then per-sample fuel_total (schema v5). On the serial background dispatcher, ahead of the
     * recording loop; idempotent, so every start may run it.
     */
    fun backfill() {
        scope.launch {
            val mask = BikeRepository.state.value.mask
            store.backfillFuel(fallbackMask = mask)
            store.backfillSampleFuel(fallbackMask = mask)
        }
    }

    /** Refuel prompt / manual log actions from the UI, off the main thread. */
    fun answerRefuel(id: Long, litres: Double, fullTank: Boolean) {
        scope.launch { store.answerRefuel(id, litres, fullTank) }
    }

    fun skipRefuel(id: Long) {
        scope.launch { store.skipRefuel(id) }
    }

    /** A refuel since the last ride, logged by hand: before = that ride's end reading, after = the live reading. */
    fun logRefuel(litres: Double, fullTank: Boolean) {
        val liveFuel = BikeRepository.state.value.main?.fuelRaw
        scope.launch {
            val last = store.rides().firstOrNull { !it.isOpen }
            store.logRefuel(now(), litres, fullTank, last?.fuelEndPct, liveFuel)
        }
    }

    fun setKeepRawFrames(keep: Boolean) {
        prefs.edit().putBoolean(KEY_KEEP_RAW, keep).apply()
        _keepRawFrames.value = keep
    }

    private fun now() = System.currentTimeMillis()

    /**
     * Starts recording (idempotent): recovery, retention sweep, then the state/frame/tick loops.
     * The settings-write evidence window keeps every frame and flags unknown RX ids.
     */
    fun startRecording() {
        scope.launch {
            if (recording?.isActive == true) return@launch
            recording = launch {
                store.sweep(now())
                val rec = RideRecorder(store, _keepRawFrames.value)
                store.recover(now())?.let { rec.resume(it, now()) }
                recorder = rec
                _activeRideId.value = rec.activeRideId

                fun step() {
                    rec.onState(BikeRepository.state.value, now())
                    _activeRideId.value = rec.activeRideId
                }
                launch { BikeRepository.state.collect { step() } }
                launch { while (isActive) { delay(TICK_MS); step() } }
                launch {
                    BikeRepository.frames.collect {
                        val evidence = BikeSettings.observeFrame(it)
                        rec.onFrame(it.timestamp, it.direction.name, it.rawHex, it.sessionStartedAt, evidence)
                    }
                }
                launch { _keepRawFrames.collect { rec.keepRawFrames = it } }
                launch { while (isActive) { delay(SWEEP_EVERY_MS); store.sweep(now()) } }
            }
        }
    }

    /**
     * Stops recording and closes the open ride ("stopped"); called when the bike link is stopped.
     * It has no suspension point, so on the serial dispatcher it cannot interleave with the loops.
     */
    fun stopRecording() {
        scope.launch {
            recording?.cancel()
            recording = null
            recorder?.finish(RideRecorder.END_STOPPED)
            recorder = null
            _activeRideId.value = null
        }
    }

    /** Writes CSV files to cacheDir/exports (shared through the "<applicationId>.logs" FileProvider). */
    fun exportRideCsv(context: Context, rideId: Long): File =
        exportFile(context, "tvs-lite-ride-$rideId") { store.writeSamplesCsv(rideId, it) }

    fun exportAllRidesCsv(context: Context): File =
        exportFile(context, "tvs-lite-rides") { store.writeRidesCsv(it) }

    private fun exportFile(context: Context, base: String, write: (Appendable) -> Unit): File {
        val dir = File(context.cacheDir, "exports").apply { mkdirs() }
        val stamp = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss").withZone(ZoneId.systemDefault()).format(Instant.now())
        return File(dir, "$base-$stamp.csv").also { f -> f.bufferedWriter().use(write) }
    }
}
