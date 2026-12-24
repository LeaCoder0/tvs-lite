package io.github.leacoder0.tvslite.nav

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

class CaptureCodecTest {
    private fun argb(a: Int, r: Int, g: Int, b: Int) = (a shl 24) or (r shl 16) or (g shl 8) or b
    private val white = argb(255, 255, 255, 255)
    private val black = argb(255, 0, 0, 0)

    private fun image(w: Int, h: Int, px: (Int, Int) -> Int) = IntArray(w * h) { px(it % w, it / w) }

    @Test fun `uniform image hashes to zero`() {
        assertEquals(0L, DHash.compute(image(18, 16) { _, _ -> white }, 18, 16))
    }

    @Test fun `left-to-right falling gradient sets every bit`() {
        val img = image(9, 8) { x, _ -> val v = 255 - x * 28; argb(255, v, v, v) }
        assertEquals(-1L, DHash.compute(img, 9, 8))
        assertEquals("ffffffffffffffff", DHash.hex(-1L))
    }

    @Test fun `rising gradient sets no bit`() {
        val img = image(90, 80) { x, _ -> val v = x * 255 / 89; argb(255, v, v, v) }
        assertEquals(0L, DHash.compute(img, 90, 80))
    }

    /**
     * 18 px wide -> cells of 2 px; cells 0..3 white, 4 straddles nothing (pixels 8,9 white), 5.. black.
     * Cell 4 (px 8-9) white > cell 5 (px 10-11) black: bit for col 4 of each row, MSB first.
     */
    @Test fun `bright left half sets the boundary column in every row only`() {
        val img = image(18, 8) { x, _ -> if (x < 10) white else black }
        val row = 1L shl (7 - 4)
        var expected = 0L
        repeat(8) { expected = expected shl 8 or row }
        assertEquals(expected, DHash.compute(img, 18, 8))
    }

    @Test fun `transparent pixels count as black and the hash is scale-stable`() {
        val clear = argb(0, 255, 255, 255)
        val small = image(9, 8) { x, _ -> if (x < 5) white else clear }
        val big = image(72, 64) { x, _ -> if (x < 40) white else clear }
        assertEquals(DHash.compute(small, 9, 8), DHash.compute(big, 72, 64))
        assertNotEquals(0L, DHash.compute(small, 9, 8))
    }

    @Test fun `odd sizes smaller than the grid still hash`() {
        DHash.compute(image(3, 2) { x, _ -> if (x == 0) white else black }, 3, 2)
    }

    @Test fun `nested extras are stringified recursively with sorted keys`() {
        val extras = mapOf(
            "android.title" to StringBuilder("200 m"),
            "android.progress" to 3,
            "android.showWhen" to true,
            "nested" to mapOf("z" to arrayOf<CharSequence>("a", StringBuilder("b")), "a" to intArrayOf(1, 2)),
            "list" to listOf(null, 1.5, Double.NaN),
            "obj" to object { override fun toString() = "Thing" },
            "bytes" to byteArrayOf(1, 2, 3),
        )
        val out = ExtrasJson.toJson(extras).toString()
        assertEquals(
            """{"android.progress":3,"android.showWhen":true,"android.title":"200 m","bytes":"<3 bytes>",""" +
                """"list":[null,1.5,"NaN"],"nested":{"a":[1,2],"z":["a","b"]},"obj":"Thing"}""",
            out,
        )
        Json.parseToJsonElement(out)
    }

    @Test fun `expand hook converts platform types before recursion`() {
        class FakeBundle(val m: Map<String, Any?>)
        class FakeBitmap
        val v = FakeBundle(mapOf("inner" to FakeBundle(mapOf("icon" to FakeBitmap(), "t" to "x"))))
        val out = ExtrasJson.toJson(v) {
            when (it) {
                is FakeBundle -> it.m
                is FakeBitmap -> "<bitmap 4x4>"
                else -> it
            }
        }
        assertEquals("""{"inner":{"icon":"<bitmap 4x4>","t":"x"}}""", out.toString())
        assertEquals(JsonPrimitive("s"), ExtrasJson.toJson("s"))
    }
}
