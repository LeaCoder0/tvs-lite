package io.github.leacoder0.tvslite.nav

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.contentOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneId
import java.time.ZoneOffset

/** MapsParser against the 34 anonymised capture records plus the unseen verb table. */
class MapsParserTest {
    private val ist: ZoneId = ZoneOffset.of("+05:30")

    private fun records(): List<JsonObject> {
        val text = checkNotNull(javaClass.classLoader?.getResource("maps_fixtures.json")) { "fixture missing" }.readText()
        return Json.parseToJsonElement(text).jsonArray.map { it.jsonObject }
    }

    private fun JsonObject.str(k: String) = get(k)?.jsonPrimitive?.contentOrNull
    private fun JsonObject.int(k: String) = get(k)?.jsonPrimitive?.intOrNull

    private fun JsonObject.toNotification() = MapsNotification(
        title = str("title"), text = str("text"), subText = str("subText"),
        progress = int("progress"), progressMax = int("progressMax"),
        postTime = getValue("postTime").jsonPrimitive.content.toLong(),
        zone = ZoneOffset.of(getValue("zoneOffset").jsonPrimitive.content),
        largeIconHash = str("largeIconHash"),
    )

    @Test fun allFixtureRecordsParseToTheirExpectedValues() {
        val recs = records()
        assertEquals(34, recs.size)
        for (r in recs) {
            val e = r.getValue("expected").jsonObject
            val s = MapsParser.parse(r.toNotification())
            val at = "captureIndex ${r.getValue("captureIndex").jsonPrimitive.int}"
            assertEquals(at, e.str("state"), s.phase.name)
            assertEquals(at, e.int("distanceM"), s.distanceToManeuverM)
            assertEquals(at, e.str("maneuver"), s.maneuver.name)
            assertEquals(at, e.int("remainingM"), s.remainingM)
            assertEquals(at, e.int("remainingMin"), s.remainingMin)
        }
    }

    @Test fun textWinsOverIconAndIconIsTheFallback() {
        assertEquals(Maneuver.TURN_RIGHT, MapsParser.maneuverOf("Turn right", "0010373131110100"))
        assertEquals(Maneuver.DESTINATION, MapsParser.maneuverOf("<place>", "030d0a2d154b4c00"))
        assertEquals(Maneuver.TURN_LEFT, MapsParser.maneuverOf("Something new", "0010373131110100"))
        assertEquals(Maneuver.UNKNOWN, MapsParser.maneuverOf("Something new", null))
        assertEquals(Maneuver.UNKNOWN, MapsParser.maneuverOf("Something new", "ffffffffffffffff"))
    }

    @Test fun unseenVerbFallbacks() {
        val cases = mapOf(
            "Head northeast on <road>" to Maneuver.DEPART_NE,
            "Head south-west" to Maneuver.DEPART_SW,
            "Head west" to Maneuver.DEPART_W,
            "Head northwest" to Maneuver.DEPART_NW,
            "Head southeast" to Maneuver.DEPART_SE,
            "Head toward <place>" to Maneuver.STRAIGHT,
            "Sharp left onto <road>" to Maneuver.TURN_SHARP_LEFT,
            "Turn sharp right" to Maneuver.TURN_SHARP_RIGHT,
            "Slight left" to Maneuver.TURN_SLIGHT_LEFT,
            "Bear right onto <road>" to Maneuver.TURN_SLIGHT_RIGHT,
            "Keep left at the fork" to Maneuver.KEEP_LEFT,
            "Keep right" to Maneuver.KEEP_RIGHT,
            "Continue onto <road>" to Maneuver.STRAIGHT,
            "Go straight" to Maneuver.STRAIGHT,
            "Make a U-turn" to Maneuver.UTURN_LHT,
            "Merge" to Maneuver.MERGE_STRAIGHT,
            "Merge left onto <road>" to Maneuver.MERGE_LEFT,
            "Merge right" to Maneuver.MERGE_RIGHT,
            "Take the ramp on the left" to Maneuver.RAMP_LEFT,
            "Take exit 4 on the right" to Maneuver.RAMP_RIGHT,
            "Take the ramp" to Maneuver.RAMP_STRAIGHT,
            "Take the ferry" to Maneuver.FERRY,
            "At the roundabout, take the 1st exit" to Maneuver.ROUNDABOUT_LHT_90,
            "At the roundabout, take the 2nd exit onto <road>" to Maneuver.ROUNDABOUT_LHT_180,
            "At the roundabout, take the third exit" to Maneuver.ROUNDABOUT_LHT_270,
            "At the roundabout, take the 5th exit" to Maneuver.ROUNDABOUT_LHT_315,
            "At the roundabout, continue straight" to Maneuver.ROUNDABOUT_LHT_180,
            "Enter the roundabout" to Maneuver.ROUNDABOUT_ENTER_LHT,
            "At the end of the road, turn left" to Maneuver.TURN_LEFT,
            "At the end of the road, turn right onto <road>" to Maneuver.TURN_RIGHT,
            "Your destination is on the left" to Maneuver.DESTINATION,
            "You have arrived" to Maneuver.DESTINATION,
            "Turn right onto Left Bank Road" to Maneuver.TURN_RIGHT,
        )
        cases.forEach { (body, m) -> assertEquals(body, m, MapsParser.maneuverOf(body, null)) }
    }

    private fun n(
        title: String?, progress: Int = 0, max: Int = 0, sub: String? = "Arrive 15:05", icon: String? = null,
        post: Long = 1_767_259_750_326L, removed: Boolean = false,
    ) = MapsNotification(title, null, sub, progress, max, post, ist, icon, removed)

    @Test fun distanceUnitsAndSeparators() {
        assertEquals(1500, MapsParser.parse(n("1,5 km · Turn left")).distanceToManeuverM)
        assertEquals(61, MapsParser.parse(n("200 ft · Turn left")).distanceToManeuverM)
        assertEquals(1609, MapsParser.parse(n("1 mi · Turn left")).distanceToManeuverM)
        assertEquals(0, MapsParser.parse(n("Turn left")).distanceToManeuverM)
        assertEquals("Turn left", MapsParser.parse(n("120 m · Turn left")).instructionText)
    }

    @Test fun etaWithDayWrapAndAmPm() {
        val late = java.time.ZonedDateTime.of(2026, 10, 21, 23, 58, 30, 0, ist).toInstant().toEpochMilli()
        assertEquals(7, MapsParser.remainingMinutes("Arrive 00:05", late, ist))
        assertEquals(7, MapsParser.remainingMinutes("Arrive 12:05 am", late, ist))
        assertEquals(0, MapsParser.remainingMinutes("Arrive 23:58", late, ist))
        val noon = java.time.ZonedDateTime.of(2026, 10, 21, 12, 0, 0, 0, ist).toInstant().toEpochMilli()
        assertEquals(65, MapsParser.remainingMinutes("Arrive 1:05 PM", noon, ist))
        assertNull(MapsParser.remainingMinutes("Arrive ", noon, ist))
        assertNull(MapsParser.remainingMinutes(null, noon, ist))
    }

    @Test fun navigationFilterIsPackageCategoryOngoing() {
        assertTrue(MapsParser.isNavigationNotification("com.google.android.apps.maps", "navigation", true))
        assertEquals(false, MapsParser.isNavigationNotification("com.google.android.apps.maps", "navigation", false))
        assertEquals(false, MapsParser.isNavigationNotification("com.google.android.apps.maps", "status", true))
        assertEquals(false, MapsParser.isNavigationNotification("other", "navigation", true))
    }

    private val left = "0010373131110100"
    private val right = "0006036343464000"
    private val dest = "030d0a2d154b4c00"

    /**
     * Replays capture #37 (one post flips back to the previous step: held) and #38 (back on the
     * current step: nothing changes on the wire). A flip that persists for 3 s (repeats of the
     * identical post count) is accepted.
     */
    @Test fun stepJitterFlipBackIsHeldThenConfirmedIfItPersists() {
        val t = MapsNavTracker()
        t.onNotification(n("Turn right onto <road>", 91, 1877, icon = right), 0)
        assertEquals(Maneuver.TURN_LEFT, t.onNotification(n("1.0 km · Turn left", 92, 1877, icon = left), 2_000)?.maneuver)
        assertNull(t.onNotification(n("Turn right onto <road>", 91, 1877, icon = right), 4_000))
        assertEquals(Maneuver.TURN_LEFT, t.state?.maneuver)
        assertNull(t.onNotification(n("1.0 km · Turn left", 92, 1877, icon = left), 5_000))
        assertNull(t.onNotification(n("Turn right onto <road>", 93, 1877, icon = right), 6_000))
        assertNull(t.onNotification(n("Turn right onto <road>", 93, 1877, icon = right), 8_000))
        assertEquals(Maneuver.TURN_RIGHT, t.onNotification(n("Turn right onto <road>", 93, 1877, icon = right), 9_000)?.maneuver)
    }

    /**
     * Capture #226: progressMax changes with no Rerouting title, so it is a new route. #227:
     * "Turn right" was the previous step, but on the old route, so it is accepted immediately.
     */
    @Test fun silentRerouteClearsTheStepHistory() {
        val t = MapsNavTracker()
        t.onNotification(n("Turn right", 195, 257, icon = right), 0)
        assertEquals(152, t.onNotification(n("Head east", 0, 152, icon = "000c0e2a08080800"), 1_000)?.remainingM)
        val s = t.onNotification(n("Turn right", 110, 152, icon = right), 1_300)
        assertEquals(Maneuver.TURN_RIGHT, s?.maneuver)
        assertEquals(42, s?.remainingM)
    }

    @Test fun reroutingCarriesTheLastRemainingValues() {
        val t = MapsNavTracker()
        t.onNotification(n("150 m · <place>", 1728, 1877, icon = "030d0a2d154b4c00"), 0)
        val r = t.onNotification(n("Rerouting...", 0, 1877, sub = "Arrive "), 1_000)
        assertEquals(NavPhase.REROUTING, r?.phase)
        assertEquals(149, r?.remainingM)
        assertEquals(t.state?.remainingMin, r?.remainingMin)
    }

    /** Regression: a 60 s parked gap raised a false no-data frame. */
    @Test fun duplicatesAreIgnoredAndSilenceIsNeverStale() {
        val t = MapsNavTracker()
        val p = n("500 m · Turn left", 600, 1877, icon = left)
        t.onNotification(p, 0)
        assertNull(t.onNotification(p, 10_000))
        assertNull(t.tick(600_000))
        assertEquals(false, t.state?.stale)
    }

    /**
     * Regression: Maps kept "Arriving" posted, so the cluster never cleared. After the
     * end, re-posts are ignored, the eventual removal doesn't end anything twice, and a new
     * navigation starts normally.
     */
    @Test fun arrivalEndsAfterHoldEvenIfMapsKeepsPosting() {
        val t = MapsNavTracker()
        t.onNotification(n("50 m · <place>", 1830, 1881, icon = dest), 0)
        assertEquals(NavPhase.ARRIVING, t.onNotification(n("Arriving", sub = null), 1_000)?.phase)
        assertNull(t.tick(10_999))
        val end = t.tick(11_000)
        assertEquals(NavPhase.ENDED, end?.phase)
        assertEquals(true, end?.arrived)
        assertNull(t.onNotification(n("Arriving", sub = "x"), 15_000))
        assertNull(t.tick(40_000))
        assertNull(t.onNotification(n("Arriving", sub = null, removed = true), 45_000))
        assertNull(t.tick(60_000))
        assertEquals(NavPhase.STARTING, t.onNotification(n("Starting navigation…", sub = null), 70_000)?.phase)
    }

    /** Maps re-posts at start-up, which cancels a pending removal. */
    @Test fun removalIsDebouncedBy2sAndReportsArrival() {
        val t = MapsNavTracker()
        t.onNotification(n("Head north on <road>", 4, 1881), 0)
        assertNull(t.onNotification(n("Head north on <road>", 4, 1881, removed = true), 2_800))
        assertNull(t.tick(4_000))
        assertEquals(NavPhase.STARTING, t.onNotification(n("Starting navigation…", sub = null), 4_300)?.phase)
        assertNull(t.tick(10_000))

        t.onNotification(n("Arriving", sub = null), 20_000)
        assertNull(t.onNotification(n("Arriving", sub = null, removed = true), 24_000))
        assertNull(t.tick(25_999))
        val end = t.tick(26_000)
        assertEquals(NavPhase.ENDED, end?.phase)
        assertEquals(true, end?.arrived)
        assertNull(t.tick(30_000))
    }

    @Test fun removalWhileNavigatingEndsWithoutArrival() {
        val t = MapsNavTracker()
        t.onNotification(n("500 m · Turn left", 600, 1877, icon = left), 0)
        t.onNotification(n("500 m · Turn left", 600, 1877, icon = left, removed = true), 1_000)
        val end = t.tick(3_000)
        assertEquals(NavPhase.ENDED, end?.phase)
        assertEquals(false, end?.arrived)
    }
}
