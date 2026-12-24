package io.github.leacoder0.tvslite.nav

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * 64-bit difference hash over ARGB pixels (Bitmap.getPixels layout). Pure, so it is JVM-testable.
 * Pixels are composited over black (alpha-weighted luminance), so white-on-transparent arrows hash
 * by their shape. The image is area-averaged to 9x8; bit (row*8 + col), MSB first, is set when a
 * cell is brighter than its right neighbour. Each cell holds its per-pixel mean (scaled by 1024), so
 * unequal cell sizes compare fairly.
 */
object DHash {
    fun compute(argb: IntArray, width: Int, height: Int): Long {
        require(width > 0 && height > 0 && argb.size >= width * height) { "bad image ${width}x$height" }
        val cells = Array(8) { LongArray(9) }
        for (cy in 0 until 8) {
            val y0 = cy * height / 8
            val y1 = maxOf(y0 + 1, (cy + 1) * height / 8)
            for (cx in 0 until 9) {
                val x0 = cx * width / 9
                val x1 = maxOf(x0 + 1, (cx + 1) * width / 9)
                var sum = 0L
                for (y in y0 until minOf(y1, height)) for (x in x0 until minOf(x1, width)) sum += gray(argb[y * width + x])
                val n = (minOf(y1, height) - y0).toLong() * (minOf(x1, width) - x0)
                cells[cy][cx] = sum * 1024 / n
            }
        }
        var hash = 0L
        for (cy in 0 until 8) for (cx in 0 until 8) {
            hash = hash shl 1
            if (cells[cy][cx] > cells[cy][cx + 1]) hash = hash or 1L
        }
        return hash
    }

    fun hex(hash: Long): String = "%016x".format(hash)

    /** Alpha-weighted luminance 0..255 (Rec. 601). */
    internal fun gray(p: Int): Int {
        val a = p ushr 24 and 0xFF
        val r = p shr 16 and 0xFF
        val g = p shr 8 and 0xFF
        val b = p and 0xFF
        return (r * 299 + g * 587 + b * 114) / 1000 * a / 255
    }
}

/**
 * Stringifies Notification.extras values into JSON. Pure: platform types (Bundle, Bitmap, Icon,
 * Parcelable) are converted by [expand] first — a Bundle to a Map, an image to a placeholder string.
 * CharSequence -> toString, numbers/booleans stay typed, maps (sorted keys) / arrays / iterables
 * recurse, anything else -> toString. Map keys are sorted so equal content gives equal lines.
 */
object ExtrasJson {
    private const val MAX_DEPTH = 12

    fun toJson(value: Any?, expand: (Any) -> Any? = { it }): JsonElement = convert(value, expand, 0)

    private fun convert(raw: Any?, expand: (Any) -> Any?, depth: Int): JsonElement {
        if (raw == null) return JsonNull
        if (depth > MAX_DEPTH) return JsonPrimitive("<depth limit>")
        val v = expand(raw) ?: return JsonNull
        fun rec(x: Any?) = convert(x, expand, depth + 1)
        return when (v) {
            is CharSequence -> JsonPrimitive(v.toString())
            is Char -> JsonPrimitive(v.toString())
            is Boolean -> JsonPrimitive(v)
            is Double -> if (v.isFinite()) JsonPrimitive(v) else JsonPrimitive(v.toString())
            is Float -> if (v.isFinite()) JsonPrimitive(v) else JsonPrimitive(v.toString())
            is Number -> JsonPrimitive(v)
            is Map<*, *> -> JsonObject(
                v.entries.map { it.key.toString() to it.value }.sortedBy { it.first }.associate { (k, x) -> k to rec(x) },
            )
            is Array<*> -> JsonArray(v.map(::rec))
            is IntArray -> JsonArray(v.map(::rec))
            is LongArray -> JsonArray(v.map(::rec))
            is ShortArray -> JsonArray(v.map(::rec))
            is FloatArray -> JsonArray(v.map(::rec))
            is DoubleArray -> JsonArray(v.map(::rec))
            is BooleanArray -> JsonArray(v.map(::rec))
            is CharArray -> JsonArray(v.map(::rec))
            is ByteArray -> JsonPrimitive("<${v.size} bytes>")
            is Iterable<*> -> JsonArray(v.map(::rec))
            else -> JsonPrimitive(v.toString())
        }
    }
}
