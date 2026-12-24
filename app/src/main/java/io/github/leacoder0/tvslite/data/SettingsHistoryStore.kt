package io.github.leacoder0.tvslite.data

import app.cash.sqldelight.db.SqlDriver
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** One `settings_history` row (SettingsHistory.sq). */
data class SettingsHistoryRow(
    val id: Long,
    val tMs: Long,
    val setting: String,
    val oldValue: String,
    val newValue: String,
    val frameHex: String,
    val wireHex: String?,
    val result: String?,
    val unknownRx: String?,
    val capturedFrames: Long?,
)

/** Settings-write evidence in the ride DB (same driver as [RideStore]). No Android imports. */
class SettingsHistoryStore(driver: SqlDriver) {
    companion object {
        const val UNKNOWN = "unknown"
    }

    private val q = TvsLiteDb(driver).settingsHistoryQueries

    private val _changes = MutableStateFlow(0L)
    val changes: StateFlow<Long> = _changes.asStateFlow()
    private fun changed() { _changes.value = _changes.value + 1 }

    fun insert(tMs: Long, setting: String, oldValue: String, newValue: String, frameHex: String, wireHex: String?): Long {
        val id = q.transactionWithResult {
            q.insertHistory(tMs, setting, oldValue, newValue, frameHex, wireHex)
            checkNotNull(q.lastHistoryId().executeAsOne().MAX)
        }
        changed()
        return id
    }

    fun setResult(id: Long, result: String) { q.setResult(result, id); changed() }
    fun setUnknownRx(id: Long, ids: String) { q.setUnknownRx(ids, id); changed() }
    fun setCapturedFrames(id: Long, count: Int) { q.setCapturedFrames(count.toLong(), id); changed() }

    fun rows(): List<SettingsHistoryRow> = q.selectHistory().executeAsList().map {
        SettingsHistoryRow(
            it.id, it.t_ms, it.setting, it.old_value, it.new_value, it.frame_hex, it.wire_hex, it.result,
            it.unknown_rx, it.captured_frames,
        )
    }
}
