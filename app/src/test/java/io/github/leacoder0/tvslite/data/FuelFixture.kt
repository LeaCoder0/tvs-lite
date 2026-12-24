package io.github.leacoder0.tvslite.data

import io.github.leacoder0.tvslite.ble.ApacheCodec

/**
 * fuel_rides.txt: per recorded ride, the decoded 0x10 odometer readings
 * (raw tenths, > 0) and 0x18[16..17] counter values in order, plus the expected per-ride
 * output. The odometer readings are offset.
 */
object FuelFixture {
    class Ride(val id: Long, val odo: List<Long>, val counter: List<Int>)
    /** The reference's printed columns, compared as printed (1 decimal). */
    class Expect(val km: String, val fuelMl: String, val kmpl: String)

    val rides: List<Ride>
    val expected: Map<Long, Expect>

    init {
        val lines = checkNotNull(javaClass.classLoader!!.getResourceAsStream("fuel_rides.txt")).bufferedReader().readLines()
        val exp = LinkedHashMap<Long, Expect>()
        val out = ArrayList<Ride>()
        var i = 0
        while (i < lines.size) {
            val f = lines[i].split(' ')
            when (f[0]) {
                "expect" -> exp[f[1].toLong()] = Expect(f[2], f[3], f[4])
                "ride" -> {
                    val odo = lines[i + 1].split(' ').drop(1).map { it.toLong() }
                    val ctr = lines[i + 2].split(' ').drop(1).map { it.toInt() }
                    out += Ride(f[1].toLong(), odo, ctr)
                    i += 2
                }
            }
            i++
        }
        rides = out
        expected = exp
    }

    /** A plaintext 0x10 frame with [odoTenths] and fuel byte [fuel]; checksummed. */
    fun main(odoTenths: Long, fuel: Int): ByteArray = ByteArray(20).also {
        it[0] = 0x5A; it[1] = 0x10
        it[3] = (odoTenths shr 16).toByte(); it[4] = (odoTenths shr 8).toByte(); it[5] = odoTenths.toByte()
        it[6] = fuel.toByte()
    }.let(ApacheCodec::withChecksum)

    /** A plaintext 0x18 frame with counter [v] at [16..17]; checksummed. */
    fun ems(v: Int): ByteArray = ByteArray(20).also {
        it[0] = 0x5A; it[1] = 0x18; it[16] = (v shr 8).toByte(); it[17] = v.toByte()
    }.let(ApacheCodec::withChecksum)

    /**
     * Python's `f"{x:.1f}"` (correct rounding of the exact binary value), as the reference prints.
     * Java's "%.1f" rounds the decimal string half-up instead: 127.35 (binary 127.3499…) -> 127.4.
     */
    fun py1(x: Double): String = java.math.BigDecimal(x).setScale(1, java.math.RoundingMode.HALF_EVEN).toPlainString()

    fun wireHex(plain: ByteArray, mask: Int = ApacheCodec.MASK_U449): String =
        ApacheCodec.xor(plain, mask).joinToString(" ") { "%02X".format(it.toInt() and 0xFF) }
}
