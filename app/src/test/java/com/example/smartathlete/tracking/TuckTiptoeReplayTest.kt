package com.example.smartathlete.tracking

import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

/**
 * Tuck jumps vs bouncing on the toes, on the pilot's own watch recordings (2026-12-01). On the
 * wrist the bounces can't be told apart from the lowest real tuck jumps, so the rule is the
 * balanced trade-off the user chose (WorkoutSensorTracker.PLYO_TUCK_MIN_AIR_MS / _RESET_MS).
 * These lock in what it does; a change to them should be a deliberate choice.
 */
class TuckTiptoeReplayTest {

    private fun tuckJumpsCounted(file: String, segment: Int): Int {
        val f = File("../diagnostics/$file")
        assumeTrue("$file not in Watch/diagnostics", f.isFile)
        val seg = ReplayHarness.replay(f).segments[segment]
        // "Jump counted" only: the segment also confirms jumps left waiting by the drill before it
        return seg.notes.count { it.first == "jump_count" && it.second.startsWith("Jump counted") }
    }

    @Test
    fun mostTiptoeBouncesAreStoppedAndTheRealTuckJumpsCount() {
        // ~13 quick bounces on the toes, then the real tuck jumps: 7 real + 3 bounces count
        // (4 bounces counted before the tuck rules; the 7th real one, pushed with a 9.9 rad/s
        // wrist spin, counts since the tuck spin limit was raised)
        assertEquals(10, tuckJumpsCounted("20261201-155510_plyo.csv", 2))
    }

    @Test
    fun lowRealTuckJumpsCount() {
        // A set of real tuck jumps done fast (some 290-349 ms after a landing): all 6 that
        // left the ground for 200 ms+ count (2 when the rules were strict)
        assertEquals(6, tuckJumpsCounted("20261201-162151_plyo.csv", 2))
    }
}
