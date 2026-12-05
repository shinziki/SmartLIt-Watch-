package com.example.smartathlete.tracking

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Tuck jumps over-counted (tester 2026-12-03): raising only the arms counted as a jump, a jump
 * with still arms counted too, so one real tuck jump (arm drive + jump) counted twice or more;
 * 2 tuck-jump attempts were counted as 6.
 *
 * Generated wrist signals (|a| and wrist spin at 100 Hz), shaped after the 2026-12-02 16:09
 * recording of real tuck jumps, where one jump came with jump-shaped arm movements around it:
 *   armSwing    arms swung up and brought back down, feet on the ground (56.7 s): a short,
 *               weak arm drive, a long loosely light "flight", the arms braked at the bottom
 *   tuckJump    a leg push, a flight broken up by the hands meeting the knees, a foot strike
 *   standUp     the arms swung up again standing up out of the landing (59.4 s): the landing
 *               itself is its "push", then light while the arms swing, braked
 * Each passed every detector check before the fix. Like the other synthetic tests, they prove
 * the rules do what they say; only recordings show real-world accuracy.
 */
class TuckJumpCountTest {

    private val g = 9.80665f

    private class Signal {
        val t = mutableListOf<Long>(); val a = mutableListOf<Float>(); val spin = mutableListOf<Float>()
        var now = 1_000L
        fun hold(ms: Long, mag: Float, s: Float = 0.2f): Signal {
            repeat((ms / 10).toInt()) { t += now; a += mag; spin += s; now += 10 }
            return this
        }
    }

    private fun Signal.stand(ms: Long) = hold(ms, g)

    /** Arms swung up and back down, feet on the ground. */
    private fun Signal.armSwing(): Signal {
        hold(150, 1.6f * g, 3f)          // the arm's own drive: short
        hold(80, 0.8f * g, 2f)           // arms slowing at the top
        hold(60, 0.45f * g, 2f)          // ...and dropping
        hold(160, 0.8f * g, 2f)
        hold(30, 2.6f * g, 2f)           // arms braked at the bottom
        return hold(170, 1.3f * g, 1f)
    }

    /** A real tuck jump: leg push, broken-up flight, foot strike and absorption. */
    private fun Signal.tuckJump(): Signal {
        hold(450, 1.5f * g, 3f)
        hold(120, 0.3f * g, 2f)
        hold(80, 1.6f * g, 3f)           // hands meet the knees
        hold(100, 0.6f * g, 2f)
        hold(30, 3.5f * g, 1f)
        return hold(170, 1.3f * g, 1f)
    }

    /**
     * Straight after a landing: standing up (~1.2 g), arms swung up again (light, a short dip),
     * then braked. Takes off ~320 ms after the landing: past the toe-bounce limit (300 ms).
     */
    private fun Signal.standUp(): Signal {
        hold(120, 1.2f * g, 2f)
        hold(80, 0.7f * g, 4f)
        hold(50, 0.35f * g, 4f)
        hold(90, 0.7f * g, 4f)
        hold(30, 2.4f * g, 2f)
        return hold(170, 1.3f * g, 1f)
    }

    /**
     * A tuck jump straight out of the last one's landing (~350 ms of ground contact), with a
     * clear flight (150 ms weightless down to ~0.15 g) and a hard foot strike.
     */
    private fun Signal.reboundTuckJump(): Signal {
        hold(150, 2f * g, 3f)
        hold(150, 0.15f * g, 2f)
        hold(80, 1.6f * g, 3f)
        hold(100, 0.6f * g, 2f)
        hold(30, 3.5f * g, 1f)
        return hold(170, 1.3f * g, 1f)
    }

    /** A jump with the arms held still: clean push, truly weightless flight, foot strike. */
    private fun Signal.stillArmsJump(): Signal {
        hold(250, 1.5f * g)
        hold(300, 0.1f * g, 0.3f)
        hold(30, 3f * g)
        return hold(170, 1.3f * g)
    }

    /** One tuck-jump attempt as the tester did it: arm swing, the jump, standing up. */
    private fun Signal.tuckAttempt(): Signal = stand(1_500).armSwing().stand(300).tuckJump().standUp().stand(2_500)

    /** Jump-shaped movements the detector passes in tuck-jump mode, and the reasons logged. */
    private fun detect(sig: Signal): Pair<Int, List<String>> {
        val d = JumpDetector().apply { plyometric = true; armSwing = true; tuck = true; inPlace = true }
        val log = mutableListOf<String>()
        d.log = { log += it }
        var n = 0
        for (i in sig.t.indices) if (d.onSample(sig.a[i], sig.t[i], sig.spin[i])) n++
        return n to log
    }

    /** Jumps shown live (counted, held in a run, or waiting for the heart rate) in a Tuck jumps drill. */
    private fun live(sig: Signal): Pair<WorkoutSensorTracker, List<String>> {
        val t = WorkoutSensorTracker(null)
        val notes = mutableListOf<String>()
        t.onNote = { k, m -> notes += "[$k] $m" }
        t.startReplay(SensorProfile.PLYO, "Tuck jumps", gyro = true, barometer = false, hrSensor = true)
        t.replayHeartRate(sig.t.first(), 150)
        for (i in sig.t.indices) t.replaySample(sig.t[i], 0f, 0f, sig.a[i], 0f, 0f, sig.spin[i], true)
        return t to notes
    }

    @Test
    fun raisingOnlyTheArmsIsNotAJump() {
        val (n, log) = detect(Signal().stand(1_500).armSwing().stand(1_500))
        assertEquals(log.joinToString("\n"), 0, n)
        assertTrue(log.joinToString("\n"), log.any { "can't launch" in it })
        // Done again and again: never counted, however many in a row
        val sig = Signal()
        repeat(4) { sig.stand(1_500).armSwing() }
        val (t, notes) = live(sig.stand(1_500))
        assertEquals(notes.joinToString("\n"), 0, t.jumps)
    }

    @Test
    fun tuckJumpStillCountsInTuckMode() {
        val (n, log) = detect(Signal().stand(1_500).tuckJump().stand(1_000))
        assertEquals(log.joinToString("\n"), 1, n)
    }

    @Test
    fun oneTuckJumpWithItsArmDriveCountsOnce() {
        // The arm swing, the jump and standing up out of it: the jump and the stand-up both pass
        // the detector, but they're one movement
        val sig = Signal().tuckAttempt()
        val (n, log) = detect(sig)
        assertEquals(log.joinToString("\n"), 2, n)
        val (t, notes) = live(sig)
        assertEquals(notes.joinToString("\n"), 1, t.jumps)
    }

    @Test
    fun twoTuckJumpAttemptsCountTwiceNotSixTimes() {
        // The tester's case: 2 attempts were counted as 6 (arm swing + jump + standing up, each)
        val sig = Signal().tuckAttempt().tuckAttempt()
        val (t, notes) = live(sig)
        assertEquals(notes.joinToString("\n"), 2, t.jumps)
        assertEquals(notes.joinToString("\n"), 2, notes.count { it.startsWith("[plyo_same]") })
    }

    @Test
    fun aJumpWithStillArmsCountsAtMostOnce() {
        val one = Signal().stand(1_500).stillArmsJump().standUp().stand(2_500)
        val (n, log) = detect(one)
        assertTrue(log.joinToString("\n"), n >= 1)
        val (t, notes) = live(one)
        assertEquals(notes.joinToString("\n"), 1, t.jumps)
        // Two of them: one each
        val two = Signal()
        repeat(2) { two.stand(1_500).stillArmsJump().standUp().stand(2_500) }
        val (t2, notes2) = live(two)
        assertEquals(notes2.joinToString("\n"), 2, t2.jumps)
    }

    @Test
    fun separateTuckJumpsInQuickSuccessionStillCountEach() {
        // Landing, then a fresh push: a new movement as soon as the legs have pushed again
        // (~0.65 s after the landing here), so a quick set still counts every jump
        val sig = Signal().stand(1_500)
        repeat(3) { sig.tuckJump() }
        val (t, notes) = live(sig.stand(2_500))
        assertEquals(notes.joinToString("\n"), 3, t.jumps)
    }

    @Test
    fun reboundTuckJumpsWithClearFlightsCountEach() {
        // Recorded real ones took off 349-380 ms after a landing: soon enough to be part of the
        // last movement, but their flight shows a jump on its own
        val sig = Signal().stand(1_500).tuckJump()
        repeat(2) { sig.reboundTuckJump() }
        val (t, notes) = live(sig.stand(2_500))
        assertEquals(notes.joinToString("\n"), 3, t.jumps)
    }
}
