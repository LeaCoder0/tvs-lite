package io.github.leacoder0.tvslite.data

import io.github.leacoder0.tvslite.data.RefuelDetector.RideFuel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class RefuelDetectorTest {
    @Test fun jumpOfTwoIsARefuelOneIsNoise() {
        val rides = listOf(
            RideFuel(1, 0, 2, 1), RideFuel(2, 100, 1, 1), RideFuel(3, 200, 3, 3), RideFuel(4, 300, 3, 2), RideFuel(5, 400, 3, 3),
        )
        val found = RefuelDetector.detect(rides.shuffled(java.util.Random(7)), emptyList())
        assertEquals(listOf(RefuelDetector.Detected(3, 200, 1, 3)), found)
    }

    /** A refuel at 100 was already detected, one at 50 was logged by hand; 0 and 150 are outside the gap. */
    @Test fun existingRefuelsSuppressDuplicates() {
        val rides = listOf(RideFuel(1, 0, 1, 1), RideFuel(2, 100, 3, 3))
        assertEquals(emptyList<RefuelDetector.Detected>(), RefuelDetector.detect(rides, listOf(100L)))
        assertEquals(emptyList<RefuelDetector.Detected>(), RefuelDetector.detect(rides, listOf(50L)))
        assertEquals(1, RefuelDetector.detect(rides, listOf(0L, 150L)).size)
    }

    @Test fun ridesWithoutReadingsAreSkipped() {
        val rides = listOf(RideFuel(1, 0, 1, 1), RideFuel(2, 100, null, null), RideFuel(3, 200, 4, 4))
        assertEquals(listOf(RefuelDetector.Detected(3, 200, 1, 4)), RefuelDetector.detect(rides, emptyList()))
    }

    @Test fun promptIsNeverShownWhileMoving() {
        val pending = RefuelRow(id = 2, atMs = 200, rideIdAfter = 3, fuelBefore = 1, fuelAfter = 3, litres = null, fullTank = null, skipped = false)
        val older = pending.copy(id = 1, atMs = 100)
        val answered = pending.copy(id = 0, atMs = 50, litres = 2.0)
        val skipped = pending.copy(id = 4, atMs = 10, skipped = true)
        val all = listOf(pending, older, answered, skipped)
        assertNull(RefuelPrompt.current(all, speedKmh = 1))
        assertEquals(older, RefuelPrompt.current(all, speedKmh = 0))
        assertEquals(older, RefuelPrompt.current(all, speedKmh = null))
        assertNull(RefuelPrompt.current(listOf(answered, skipped), 0))
    }
}
