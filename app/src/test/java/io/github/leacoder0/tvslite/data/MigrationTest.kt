package io.github.leacoder0.tvslite.data

import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * v1 -> v2 (1.sqm): raw_frame.ride_id becomes nullable. v2 -> v3 (2.sqm): settings_history is added.
 * v3 -> v4 (3.sqm): ride.fuel_counts / fuel_km and the refuel table. v4 -> v5 (4.sqm):
 * sample.fuel_total. Existing rows survive all.
 */
class MigrationTest {
    /** The shipped v1 schema, frozen (Rides.sq before 1.sqm). */
    private val v1 = listOf(
        """CREATE TABLE ride (id INTEGER PRIMARY KEY AUTOINCREMENT, start_ms INTEGER NOT NULL, end_ms INTEGER NOT NULL,
            start_odo_km REAL, end_odo_km REAL, distance_km REAL NOT NULL, moving_s INTEGER NOT NULL,
            max_speed INTEGER NOT NULL, avg_moving_speed REAL NOT NULL, max_rpm INTEGER NOT NULL,
            fuel_start_pct INTEGER, fuel_end_pct INTEGER, max_lean_raw INTEGER, urban_s INTEGER NOT NULL,
            sport_s INTEGER NOT NULL, rain_s INTEGER NOT NULL, other_s INTEGER NOT NULL, end_reason TEXT)""",
        "CREATE INDEX ride_start ON ride(start_ms)",
        """CREATE TABLE sample (ride_id INTEGER NOT NULL, t_ms INTEGER NOT NULL, speed INTEGER, rpm INTEGER,
            gear INTEGER, throttle INTEGER, fuel_pct INTEGER, odo_km REAL, ride_mode INTEGER, lean_raw INTEGER,
            ems_volts REAL, ignition INTEGER)""",
        "CREATE INDEX sample_ride_t ON sample(ride_id, t_ms)",
        "CREATE INDEX sample_t ON sample(t_ms)",
        "CREATE TABLE raw_frame (ride_id INTEGER NOT NULL, t_ms INTEGER NOT NULL, dir TEXT NOT NULL, hex TEXT NOT NULL)",
        "CREATE INDEX raw_frame_ride_t ON raw_frame(ride_id, t_ms)",
        "CREATE INDEX raw_frame_t ON raw_frame(t_ms)",
    )

    private fun JdbcSqliteDriver.count(sql: String): Long =
        executeQuery(null, sql, { c -> c.next(); QueryResult.Value(c.getLong(0)!!) }, 0).value

    @Test fun migratesV1KeepingEveryRow() {
        val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        v1.forEach { driver.execute(null, it, 0) }
        for (id in 1..3) {
            driver.execute(
                null,
                "INSERT INTO ride VALUES ($id, ${id * 1000}, ${id * 1000 + 600}, 10041.1, 10042.5, 1.4, 300, 52, 16.8, 7400, 40, 38, 12, 300, 0, 0, 0, 'idle')",
                0,
            )
            repeat(10) { i -> driver.execute(null, "INSERT INTO sample (ride_id, t_ms, speed) VALUES ($id, ${id * 1000 + i}, 30)", 0) }
            repeat(5) { i -> driver.execute(null, "INSERT INTO raw_frame VALUES ($id, ${id * 1000 + i}, 'RX', '5A 10')", 0) }
        }

        TvsLiteDb.Schema.migrate(driver, 1, TvsLiteDb.Schema.version)

        assertEquals(5L, TvsLiteDb.Schema.version)
        assertEquals(0L, driver.count("SELECT COUNT(*) FROM settings_history"))
        assertEquals(3L, driver.count("SELECT COUNT(*) FROM ride"))
        assertEquals(30L, driver.count("SELECT COUNT(*) FROM sample"))
        assertEquals(15L, driver.count("SELECT COUNT(*) FROM raw_frame"))
        assertEquals(2L, driver.count("SELECT COUNT(*) FROM sqlite_master WHERE type = 'index' AND tbl_name = 'raw_frame'"))

        val store = RideStore(driver)
        assertEquals(listOf(3L, 2L, 1L), store.rides().map { it.id })
        assertEquals(10041.1, store.ride(1)!!.startOdoKm!!, 0.0)
        store.frame(FrameRow(null, 9_999, "RX", "00 00"))
        store.flush()
        assertEquals(1L, store.connectionFrameCount())
        store.deleteRide(1)
        assertEquals("deleting a ride keeps connection frames", 11L, store.frameCount())
        assertNull(store.ride(1))
    }

    /** The shipped v2 schema, frozen: v1 with raw_frame.ride_id nullable (Rides.sq after 1.sqm). */
    private val v2 = v1.map {
        it.replace("CREATE TABLE raw_frame (ride_id INTEGER NOT NULL,", "CREATE TABLE raw_frame (ride_id INTEGER,")
    }

    @Test fun migratesV2ToV3KeepingEveryRowAndAddingSettingsHistory() {
        val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        v2.forEach { driver.execute(null, it, 0) }
        driver.execute(
            null,
            "INSERT INTO ride VALUES (1, 1000, 1600, 10041.1, 10042.5, 1.4, 300, 52, 16.8, 7400, 40, 38, 12, 300, 0, 0, 0, 'idle')",
            0,
        )
        repeat(4) { i -> driver.execute(null, "INSERT INTO sample (ride_id, t_ms, speed) VALUES (1, ${1000 + i}, 30)", 0) }
        driver.execute(null, "INSERT INTO raw_frame VALUES (1, 1000, 'RX', '5A 10')", 0)
        driver.execute(null, "INSERT INTO raw_frame VALUES (NULL, 900, 'TX', '5B 4A')", 0)

        TvsLiteDb.Schema.migrate(driver, 2, TvsLiteDb.Schema.version)

        assertEquals(1L, driver.count("SELECT COUNT(*) FROM ride"))
        assertEquals(4L, driver.count("SELECT COUNT(*) FROM sample"))
        assertEquals(2L, driver.count("SELECT COUNT(*) FROM raw_frame"))
        assertEquals(1L, driver.count("SELECT COUNT(*) FROM raw_frame WHERE ride_id IS NULL"))
        assertEquals(1L, driver.count("SELECT COUNT(*) FROM sqlite_master WHERE type = 'index' AND name = 'settings_history_t'"))

        val history = SettingsHistoryStore(driver)
        val id = history.insert(2_000, "follow_me", SettingsHistoryStore.UNKNOWN, "10 s", "5B 73 08 12", null)
        history.setResult(id, "sent, GATT ack")
        history.setUnknownRx(id, "0x73")
        history.setCapturedFrames(id, 12)
        val row = history.rows().single()
        assertEquals("unknown", row.oldValue)
        assertEquals("sent, GATT ack", row.result)
        assertEquals("0x73", row.unknownRx)
        assertEquals(12L, row.capturedFrames)
        assertEquals(1L, RideStore(driver).rides().single().id)
    }

    /** The shipped v3 schema, frozen: v2 plus settings_history (2.sqm). */
    private val v3 = v2 + listOf(
        """CREATE TABLE settings_history (id INTEGER PRIMARY KEY AUTOINCREMENT, t_ms INTEGER NOT NULL,
            setting TEXT NOT NULL, old_value TEXT NOT NULL, new_value TEXT NOT NULL, frame_hex TEXT NOT NULL,
            wire_hex TEXT, result TEXT, unknown_rx TEXT, captured_frames INTEGER)""",
        "CREATE INDEX settings_history_t ON settings_history(t_ms)",
    )

    /**
     * Ride 2: 0.4 km on 10,000 counts (40 km/L), fuel reading 3; ride 1 has no frames. Every pre-v4
     * field stays unchanged. Ride 1 ended at 1, ride 2 started at 3: the backfill records the refuel.
     */
    @Test fun migratesV3ToV4KeepingEveryRowAndBackfillingFuel() {
        val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        v3.forEach { driver.execute(null, it, 0) }
        for (id in 1..2) {
            driver.execute(
                null,
                "INSERT INTO ride VALUES ($id, ${id * 100_000}, ${id * 100_000 + 600}, 10041.1, 10042.5, 1.4, 300, 52, 16.8, 7400, ${id * 2 - 1}, ${id * 2 - 1}, 12, 300, 0, 0, 0, 'idle')",
                0,
            )
            repeat(3) { i -> driver.execute(null, "INSERT INTO sample (ride_id, t_ms, speed) VALUES ($id, ${id * 100_000 + i}, 30)", 0) }
        }
        listOf(FuelFixture.main(100_411, 3), FuelFixture.ems(60_464), FuelFixture.main(100_415, 3), FuelFixture.ems(4_928))
            .forEachIndexed { i, f -> driver.execute(null, "INSERT INTO raw_frame VALUES (2, ${200_000 + i * 250}, 'RX', '${FuelFixture.wireHex(f)}')", 0) }
        driver.execute(null, "INSERT INTO raw_frame VALUES (NULL, 900, 'TX', '5B 4A')", 0)
        driver.execute(null, "INSERT INTO settings_history (t_ms, setting, old_value, new_value, frame_hex) VALUES (1, 'overspeed', 'unknown', '80', '5B')", 0)

        TvsLiteDb.Schema.migrate(driver, 3, TvsLiteDb.Schema.version)

        assertEquals(2L, driver.count("SELECT COUNT(*) FROM ride"))
        assertEquals(6L, driver.count("SELECT COUNT(*) FROM sample"))
        assertEquals(5L, driver.count("SELECT COUNT(*) FROM raw_frame"))
        assertEquals(1L, driver.count("SELECT COUNT(*) FROM settings_history"))
        assertEquals(0L, driver.count("SELECT COUNT(*) FROM refuel"))
        assertEquals(2L, driver.count("SELECT COUNT(*) FROM ride WHERE fuel_counts IS NULL AND fuel_km IS NULL"))

        val store = RideStore(driver)
        val before = store.rides()
        assertEquals(10041.1, before.last().startOdoKm!!, 0.0)
        assertEquals(2, store.backfillFuel())
        val r2 = store.ride(2)!!
        assertEquals(10_000L, r2.fuelCounts)
        assertEquals(40.0, Mileage.kmpl(r2, 1.0)!!, 1e-9)
        assertEquals(0L, store.ride(1)!!.fuelCounts)
        assertEquals(before.map { it.copy(fuelCounts = null, fuelKm = null) }, store.rides().map { it.copy(fuelCounts = null, fuelKm = null) })
        assertEquals(2L, store.refuels().single().rideIdAfter)
    }

    /** The shipped v4 schema, frozen: v3 plus 3.sqm. */
    private val v4 = v3 + listOf(
        "ALTER TABLE ride ADD COLUMN fuel_counts INTEGER",
        "ALTER TABLE ride ADD COLUMN fuel_km REAL",
        """CREATE TABLE refuel (id INTEGER PRIMARY KEY AUTOINCREMENT, detected_ms INTEGER NOT NULL, ride_id_after INTEGER,
            fuel_before INTEGER, fuel_after INTEGER, litres REAL, full_tank INTEGER, skipped INTEGER NOT NULL DEFAULT 0)""",
        "CREATE UNIQUE INDEX refuel_ride_after ON refuel(ride_id_after)",
        "CREATE INDEX refuel_t ON refuel(detected_ms)",
    )

    /** Samples at 100,000 / 100,500 / 101,000; counter frames 60,464 at 100,250 and 4,928 at 100,750. */
    @Test fun migratesV4ToV5KeepingEveryRowAndBackfillingSampleFuel() {
        val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        v4.forEach { driver.execute(null, it, 0) }
        driver.execute(
            null,
            "INSERT INTO ride VALUES (1, 100000, 101000, 10041.1, 10041.5, 0.4, 300, 52, 16.8, 7400, 3, 3, 0, 300, 0, 0, 0, 'idle', 10000, 0.4)",
            0,
        )
        repeat(3) { i -> driver.execute(null, "INSERT INTO sample (ride_id, t_ms, speed) VALUES (1, ${100_000 + i * 500}, 30)", 0) }
        listOf(FuelFixture.main(100_411, 3), FuelFixture.ems(60_464), FuelFixture.main(100_415, 3), FuelFixture.ems(4_928))
            .forEachIndexed { i, f -> driver.execute(null, "INSERT INTO raw_frame VALUES (1, ${100_000 + i * 250}, 'RX', '${FuelFixture.wireHex(f)}')", 0) }
        driver.execute(null, "INSERT INTO refuel (detected_ms, litres, full_tank) VALUES (1, 2.0, 0)", 0)

        TvsLiteDb.Schema.migrate(driver, 4, TvsLiteDb.Schema.version)

        assertEquals(1L, driver.count("SELECT COUNT(*) FROM ride"))
        assertEquals(3L, driver.count("SELECT COUNT(*) FROM sample WHERE fuel_total IS NULL"))
        assertEquals(4L, driver.count("SELECT COUNT(*) FROM raw_frame"))
        assertEquals(1L, driver.count("SELECT COUNT(*) FROM refuel"))

        val store = RideStore(driver)
        assertEquals(10_000L, store.ride(1)!!.fuelCounts)
        assertEquals(1, store.backfillSampleFuel())
        assertEquals(listOf(0L, 0L, 10_000L), store.samples(1).map { it.fuelTotal })
        assertEquals("idempotent", 0, store.backfillSampleFuel())
    }

    @Test fun freshSchemaMatchesTheMigratedOne() {
        val fresh = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        TvsLiteDb.Schema.create(fresh)
        val migrated = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        v1.forEach { migrated.execute(null, it, 0) }
        TvsLiteDb.Schema.migrate(migrated, 1, TvsLiteDb.Schema.version)
        fun cols(d: JdbcSqliteDriver, table: String = "settings_history") = d.executeQuery(
            null, "SELECT name || ' ' || type || ' ' || \"notnull\" || ' ' || coalesce(dflt_value, '') FROM pragma_table_info('$table') ORDER BY cid",
            { c -> val out = ArrayList<String>(); while (c.next().value) out += c.getString(0)!!; QueryResult.Value(out) }, 0,
        ).value
        fun indexes(d: JdbcSqliteDriver) = d.executeQuery(
            null, "SELECT name FROM sqlite_master WHERE type = 'index' AND name NOT LIKE 'sqlite_%' ORDER BY name",
            { c -> val out = ArrayList<String>(); while (c.next().value) out += c.getString(0)!!; QueryResult.Value(out) }, 0,
        ).value
        assertEquals(cols(fresh), cols(migrated))
        assertEquals(10, cols(fresh).size)
        for (table in listOf("ride", "sample", "raw_frame", "refuel")) assertEquals(table, cols(fresh, table), cols(migrated, table))
        assertEquals(20, cols(fresh, "ride").size)
        assertEquals(indexes(fresh), indexes(migrated))
    }
}
