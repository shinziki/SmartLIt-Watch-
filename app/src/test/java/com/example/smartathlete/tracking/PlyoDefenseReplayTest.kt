package com.example.smartathlete.tracking

import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

/**
 * Defense prep 2026-12-06 (user: correct plyo reps must count, fakes must not). Locks the two
 * changes made that day against the recordings they were measured on:
 *  - jump squats whose weightless time is split by the arms (JumpDetector SPLIT_FLIGHT_*)
 *  - plyo runs backed by a heart rate already at JUMP_ACTIVE_HR (WorkoutSensorTracker.hrBacks)
 */
class PlyoDefenseReplayTest {
    private val dir = File(System.getProperty("diagnostics.dir") ?: System.getenv("DIAG_DIR") ?: "../diagnostics")

    private fun replay(name: String): ReplayHarness.Recording {
        val f = File(dir, name)
        assumeTrue("${f.path} not here", f.isFile)
        return ReplayHarness.replay(f)
    }

    private fun detectorPassed(s: ReplayHarness.Segment) = s.notes.count { it.first == "jump_judge" && it.second.endsWith("-> JUMP") }

    @Test
    fun allRealQaSessionCounts() {
        // QA 2026-12-02 15:42, every rep real (user confirmed)
        val rec = replay("20261202-154208_plyo.csv")
        assertEquals("Jump squats", rec.segments[1].drill)
        // was 9: arms split the flight of 3 real ones; 15 since the 2026-12-07 demo loosening
        assertEquals(15, rec.segments[1].counted)
        assertEquals("Lateral bounds", rec.segments[4].drill)
        assertEquals(7, rec.segments[4].counted) // was 0: heart rate 122 -> 127, never +8
        assertEquals(0, rec.segments[4].pendingJumps)
    }

    @Test
    fun reportedFakeSessionGainsNothing() {
        // 2026-12-01 ~15:00: the user reported jump-squat fakes counting. The split-flight rule
        // would have passed 5 more movements there (soft 1.7-1.9 g stops); its foot-strike
        // minimum keeps them out.
        // Demo 2026-12-07 (user: lower the barrier so average jump squats count): 11 -> 20
        val rec = replay("20261201-150004_plyo.csv")
        assertEquals(20, detectorPassed(rec.segments[1]))
    }

    @Test
    fun fakeJumpSquatsInQa1448Unchanged() {
        // QA 2026-12-02 14:48: ~10 real jump squats, then ~12 feet-down fakes from ~27 s.
        // Only one more real one (21.6 s) passes.
        // Demo 2026-12-07 (user: lower the barrier so average jump squats count): 11 -> 17,
        // some of the feet-down fakes now pass
        val rec = replay("20261202-144855_plyo.csv")
        assertEquals(17, detectorPassed(rec.segments[1]))
    }

    @Test
    fun pilotJumpSquatsCountForDemo() {
        // Capstone demo 2026-12-07 (user: loosen jump squats; then lower the barrier so average
        // jump squats count): hard (>= 2.8 g) or soft landings after a light moment pass, and
        // jump squats aren't held for the heart rate. Pilot 2026-12-01 16:21: 2 -> 7. The
        // 2026-12-01 15:00 set (heart rate fell 104 -> 84-92 bpm while jumping): 0 -> 20.
        // QA 14:48 (~10 real, then feet-down fakes): 11 -> 17. One jump read twice is ignored.
        assertEquals(7, replay("20261201-162151_plyo.csv").segments[1].counted)
        assertEquals(20, replay("20261201-150004_plyo.csv").segments[1].counted)
        assertEquals(17, replay("20261202-144855_plyo.csv").segments[1].counted)
    }
}
