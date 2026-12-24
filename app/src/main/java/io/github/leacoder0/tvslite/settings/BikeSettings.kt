package io.github.leacoder0.tvslite.settings

import android.content.Context
import android.os.SystemClock
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import io.github.leacoder0.tvslite.ble.ApacheCodec
import io.github.leacoder0.tvslite.ble.BikeRepository
import io.github.leacoder0.tvslite.ble.RawFrame
import io.github.leacoder0.tvslite.ble.WriteOutcome
import io.github.leacoder0.tvslite.ble.toHex
import io.github.leacoder0.tvslite.data.Rides
import io.github.leacoder0.tvslite.data.SettingsHistoryStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

private val Context.bikeSettingsStore: DataStore<Preferences> by preferencesDataStore("bike_settings")

data class OverspeedSetting(
    val enabled: Boolean = Overspeed.DEFAULT_ENABLED,
    val limitKmh: Int = Overspeed.DEFAULT_LIMIT,
)

/**
 * Owner of the bike settings (DataStore "bike_settings"):
 * - Overspeed: alert + limit feed `5B 4A` [3] on the next 2 s status tick. Not stored on the bike.
 * - Timers (experimental on U449): one guarded `5B 73` write per confirmed tap ([TimerApplyGate]),
 *   a settings_history row, and the 15 s evidence window ([EvidenceTracker]). Never sent
 *   automatically or on reconnect: nothing here runs except from [applyTimer].
 */
object BikeSettings {
    private object K {
        val overspeedOn = booleanPreferencesKey("overspeed_alert")
        val overspeedLimit = intPreferencesKey("overspeed_limit_kmh")
        /** Last value (whole seconds) the bike acknowledged (GATT) for a write from TVS Lite. */
        fun applied(t: BikeTimer) = intPreferencesKey("applied_${t.key}_s")
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO.limitedParallelism(1))
    private lateinit var store: DataStore<Preferences>
    private lateinit var history: SettingsHistoryStore

    private val _overspeed = MutableStateFlow(OverspeedSetting())
    val overspeed: StateFlow<OverspeedSetting> = _overspeed.asStateFlow()

    private val _applied = MutableStateFlow<Map<BikeTimer, Int>>(emptyMap())
    /** Last acknowledged value per timer; absent = unknown (the bike can't be read back). */
    val applied: StateFlow<Map<BikeTimer, Int>> = _applied.asStateFlow()

    private val gate = TimerApplyGate(now = { SystemClock.elapsedRealtime() }, send = ::send)
    private val tracker = EvidenceTracker()

    @Synchronized
    fun init(context: Context) {
        if (::store.isInitialized) return
        store = context.applicationContext.bikeSettingsStore
        history = Rides.settingsHistory
        scope.launch {
            store.data.collect { p ->
                val o = OverspeedSetting(
                    enabled = p[K.overspeedOn] ?: Overspeed.DEFAULT_ENABLED,
                    limitKmh = Overspeed.snapUi(p[K.overspeedLimit] ?: Overspeed.DEFAULT_LIMIT),
                )
                _overspeed.value = o
                _applied.value = BikeTimer.entries.mapNotNull { t -> p[K.applied(t)]?.let { t to it } }.toMap()
                BikeRepository.setOverspeedByte(Overspeed.statusByte(o.enabled, o.limitKmh))
            }
        }
    }

    fun setOverspeed(enabled: Boolean, limitKmh: Int) {
        val limit = Overspeed.snapUi(limitKmh)
        scope.launch {
            store.edit {
                it[K.overspeedOn] = enabled
                it[K.overspeedLimit] = limit
            }
        }
    }

    fun isLiveNow(): Boolean = isLive(BikeRepository.state.value, System.currentTimeMillis())
    fun cooldownRemainingMs(): Long = gate.cooldownRemainingMs()

    /** The user confirmed the dialog: at most one write (see [TimerApplyGate]). */
    fun applyTimer(timer: BikeTimer, value: Float): TimerApplyGate.Decision = gate.apply(timer, value, isLiveNow())

    private fun send(w: TimerWrite) {
        val old = _applied.value[w.timer]?.let { "$it s" } ?: SettingsHistoryStore.UNKNOWN
        val wire = BikeRepository.state.value.mask?.let { ApacheCodec.xor(w.plain, it).toHex() }
        scope.launch {
            val now = System.currentTimeMillis()
            val id = history.insert(now, w.timer.key, old, "${w.seconds} s", w.hex, wire)
            synchronized(tracker) { tracker.start(id, now) }
            BikeRepository.writeStored(w.plain) { outcome -> scope.launch { onOutcome(id, w, outcome) } }
            delay(tracker.windowMs + tracker.graceMs + 100)
            closeWindows()
        }
    }

    private suspend fun onOutcome(id: Long, w: TimerWrite, outcome: WriteOutcome) {
        history.setResult(id, outcome.describe())
        if (outcome.acknowledged) store.edit { it[K.applied(w.timer)] = w.seconds }
    }

    /**
     * Called for every frame by the raw-frame recorder (Rides). True = inside an evidence window,
     * so it must be stored. Unknown RX ids are written to the history row as soon as they appear.
     */
    fun observeFrame(f: RawFrame): Boolean {
        val obs = synchronized(tracker) {
            if (!tracker.active) return false
            tracker.onFrame(f.timestamp, f.direction, f.frameId)
        }
        if (obs.flags.isNotEmpty()) scope.launch {
            obs.flags.forEach { history.setUnknownRx(it.historyId, EvidenceTracker.formatIds(it.unknownIds)) }
        }
        return obs.capture
    }

    private fun closeWindows() {
        val closed = synchronized(tracker) { tracker.expire(System.currentTimeMillis()) }
        closed.forEach { history.setCapturedFrames(it.historyId, it.frames) }
    }

    val historyChanges: StateFlow<Long> get() = history.changes
    fun historyRows() = history.rows()
}
