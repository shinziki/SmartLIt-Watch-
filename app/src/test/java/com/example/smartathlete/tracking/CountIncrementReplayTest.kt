package com.example.smartathlete.tracking

import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

/**
 * The live total the watch shows and sends the phone goes up one jump at a time. Confirming a
 * plyo run used to show its held jumps twice (up to 3 extra) until the next heart-rate
 * reading; in fast QA sets (2026-12-01) that ended a set with one jump more than was done.
 * Checked on every recording: one sensor reading never raises the total by more than one.
 */
class CountIncrementReplayTest {
    @Test
    fun jumpTotalNeverRisesByMoreThanOneAtATime() {
        val files = File("../diagnostics").listFiles { f -> f.name.matches(Regex("""\d{8}-\d{6}_.*\.csv""")) }
            ?.sortedBy { it.name }.orEmpty()
        assumeTrue("no recordings in Watch/diagnostics", files.isNotEmpty())
        val problems = mutableListOf<String>()
        for (f in files) {
            var last = 0
            var lastReps = 0
            ReplayHarness.replay(f) { t ->
                if (t.jumps > last + 1) problems += "${f.name}: jumps $last -> ${t.jumps}"
                if (t.reps > lastReps + 1 && problems.size < 50) problems += "${f.name}: reps $lastReps -> ${t.reps}"
                last = t.jumps
                lastReps = t.reps
            }
        }
        assertTrue(problems.take(20).joinToString("\n"), problems.isEmpty())
    }
}
