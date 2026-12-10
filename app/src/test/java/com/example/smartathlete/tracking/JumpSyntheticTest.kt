package com.example.smartathlete.tracking

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Self-checks with idealised, generated signals. They prove the plumbing (detector, gap
 * handling, replay harness) behaves as designed. They say NOTHING about real-world accuracy:
 * only the labelled recordings in ReplayAccuracyTest do.
 */
class JumpSyntheticTest {

    private val g = 9.80665f

    /** A generated wrist signal: (time ms, |a| m/s², wrist spin rad/s) at 100 Hz */
    private class Signal {
        val t = mutableListOf<Long>(); val a = mutableListOf<Float>(); val spin = mutableListOf<Float>()
        var now = 1_000L
        fun hold(ms: Long, mag: Float, s: Float = 0.2f): Signal {
            repeat((ms / 10).toInt()) { t += now; a += mag; spin += s; now += 10 }
            return this
        }
        fun skip(ms: Long): Signal { now += ms; return this }
    }

    /** Push ~1.5 g for 250 ms, ~0.1 g flight, ~3 g foot strike, legs absorbing, then standing. */
    private fun Signal.jump(flightMs: Long = 300, flightSpin: Float = 0.5f, pushMs: Long = 250, gapInFlight: Long = 0, landG: Float = 3f): Signal {
        hold(500, g)
        hold(pushMs, 1.5f * g)
        if (gapInFlight > 0) { hold(flightMs / 2, 0.1f * g, flightSpin); skip(gapInFlight); hold(flightMs / 2 - gapInFlight, 0.1f * g, flightSpin) }
        else hold(flightMs, 0.1f * g, flightSpin)
        hold(30, landG * g)
        hold(170, 1.3f * g)
        return hold(700, g)
    }

    private class Run(val jumps: Int, val swings: Int, val reasons: List<String>)

    /**
     * A tuck jump as the wrist feels it (recorded 2026-11-26): a long leg push, then a flight
     * broken up by the hands meeting the knees (light, a ~1.6 g jolt, light again), then a hard
     * foot strike.
     */
    private fun Signal.tuckJump(): Signal {
        hold(500, g)
        hold(450, 1.5f * g)
        hold(120, 0.5f * g, 1.5f)
        hold(80, 1.6f * g, 2.5f)
        hold(100, 0.7f * g, 1.5f)
        hold(30, 3.5f * g)
        hold(170, 1.3f * g)
        return hold(700, g)
    }

    @Test
    fun tuckJumpWithItsBrokenUpFlightCountsInTuckMode() {
        assertEquals("judged as a jump in place, the hands' jolt in the air ends the flight", 0, run(Signal().tuckJump()).jumps)
        val r = run(Signal().tuckJump(), armSwing = true, tuck = true)
        assertEquals(r.reasons.joinToString("\n"), 1, r.jumps)
    }

    @Test
    fun tuckModeStillNeedsALegPushAndAFootStrike() {
        // The same broken-up "flight" from an arm alone: a flick for a push, no foot strike
        val flick = Signal().hold(500, g).hold(80, 1.5f * g)
            .hold(120, 0.5f * g, 1.5f).hold(80, 1.6f * g, 2.5f).hold(100, 0.7f * g, 1.5f)
            .hold(30, 3.5f * g).hold(170, 1.3f * g).hold(700, g)
        assertEquals(0, run(flick, armSwing = true, tuck = true).jumps)
        val soft = Signal().hold(500, g).hold(450, 1.5f * g)
            .hold(120, 0.5f * g, 1.5f).hold(80, 1.6f * g, 2.5f).hold(100, 0.7f * g, 1.5f)
            .hold(300, 1.3f * g).hold(700, g)
        assertEquals(0, run(soft, armSwing = true, tuck = true).jumps)
    }

    /**
     * Rising onto the toes in place of a tuck jump (pilot 2026-12-01): a push, the wrist a
     * little light (~[lightG]) for [upMs] as the heels come back down, then the heels hit the
     * ground. The feet never leave it.
     */
    private fun Signal.tiptoe(lightG: Float = 0.7f, upMs: Long = 180, pushMs: Long = 250): Signal {
        hold(500, g)
        hold(pushMs, 1.5f * g)
        hold(upMs, lightG * g, 1.5f)
        hold(30, 2.2f * g)
        hold(170, 1.3f * g)
        return hold(700, g)
    }

    @Test
    fun tiptoeingIsNotATuckJump() {
        val r = run(Signal().tiptoe(), armSwing = true, tuck = true)
        assertEquals(r.reasons.joinToString("\n"), 0, r.jumps)
    }

    @Test
    fun highTuckJumpNeverTrulyLightStillCounts() {
        // Three real tuck jumps (2026-11-26) never read under ~0.6 g but flew 340-600 ms, with a
        // long leg push (8-9.5 m/s measured): a push that can launch that flight (see
        // JumpDetector.TUCK_MIN_PUSH_RATIO; 250 ms at 1.5 g couldn't)
        val r = run(Signal().tiptoe(lightG = 0.65f, upMs = 350, pushMs = 450), armSwing = true, tuck = true)
        assertEquals(r.reasons.joinToString("\n"), 1, r.jumps)
    }

    private fun run(
        sig: Signal, armSwing: Boolean = false, tuck: Boolean = false,
        clearTakeoff: Boolean = false, sideways: Boolean = false, plyo: Boolean = false,
    ): Run {
        val d = JumpDetector().apply {
            this.armSwing = armSwing; this.tuck = tuck; plyometric = plyo
            if (clearTakeoff) { inPlace = true; needsClearTakeoff = true }
            sidewaysBound = sideways
        }
        val reasons = mutableListOf<String>()
        d.log = { reasons += it }
        var jumps = 0; var swings = 0
        for (i in sig.t.indices) {
            if (d.onSample(sig.a[i], sig.t[i], sig.spin[i])) jumps++
            else if (d.swingRejected) swings++
        }
        return Run(jumps, swings, reasons)
    }

    @Test
    fun cleanJumpIsCounted() {
        val r = run(Signal().jump())
        assertEquals(r.reasons.joinToString("\n"), 1, r.jumps)
        assertEquals(0, r.swings)
    }

    @Test
    fun softLandingAfterAClearFlightCounts() {
        // "Land softly": 1.5 g at the wrist after 300 ms truly weightless
        val r = run(Signal().jump(flightMs = 300, landG = 1.5f))
        assertEquals(r.reasons.joinToString("\n"), 1, r.jumps)
    }

    @Test
    fun landingWithNoImpactAtAllIsStillRejected() {
        // Even after a clear flight, 1.2 g isn't a landing
        assertEquals(0, run(Signal().jump(flightMs = 300, landG = 1.2f)).jumps)
    }

    @Test
    fun resetJumpsWithAWalkBackBetweenThemCount() {
        // Broad / vertical jumps with ~12 s to walk back and reset between them
        val sig = Signal()
        repeat(3) { sig.jump(); sig.hold(10_500, g) }
        val f = File.createTempFile("synthetic_reset", ".csv")
        try {
            f.bufferedWriter().use { w ->
                w.write("# profile=jump\n# drill=Vertical jumps\n# gyro=true\n# barometer=false\n# hrSensor=true\n")
                w.write("H,${sig.t.first()},135\n")
                for (i in sig.t.indices) w.write("S,${sig.t[i]},0,0,${sig.a[i]},0,0,${sig.spin[i]},1\n")
            }
            val s = ReplayHarness.replay(f).segments[0]
            assertEquals(s.notes.joinToString("\n"), 3, s.jumps)
        } finally {
            f.delete()
        }
    }

    @Test
    fun armFlickWithoutLegPushIsRejectedAsFake() {
        // Big enough to fit the flight, but over in ~0.1 s: an arm, not legs extending
        val r = run(Signal().jump(pushMs = 100))
        assertEquals(0, r.jumps)
        assertEquals(r.reasons.joinToString("\n"), 1, r.swings)
    }

    @Test
    fun wristWhippedInTheAirIsRejectedAsFake() {
        val r = run(Signal().jump(flightSpin = 7f))
        assertEquals(0, r.jumps)
        assertEquals(1, r.swings)
    }

    @Test
    fun armsDrivenThroughTheFlightCountOnlyInArmSwingDrills() {
        // ~6.5 rad/s for 350 ms = ~2.2 rad (~130°) of wrist turn: a bound / broad jump arm swing
        val sig = Signal().jump(flightMs = 350, flightSpin = 6.5f)
        assertEquals("jump in place: that much turn is an arm swing", 0, run(sig).jumps)
        val r = run(sig, armSwing = true)
        assertEquals(r.reasons.joinToString("\n"), 1, r.jumps)
    }

    /**
     * A faked jump squat (pilot 2026-12-01): the full movement with the feet staying on the
     * ground. Rising onto the toes and braking the arms gives two short dips (~0.4 g) with a
     * heavier moment between them, ~140 ms light in all, then the heels come down.
     */
    private fun Signal.groundedJumpSquat(): Signal {
        hold(500, g)
        hold(300, 1.5f * g)
        hold(70, 0.4f * g, 1f)
        hold(30, 0.75f * g, 1f)
        hold(70, 0.4f * g, 1f)
        hold(30, 2.5f * g)
        hold(170, 1.3f * g)
        return hold(700, g)
    }

    @Test
    fun jumpSquatWithTheFeetOnTheGroundIsNotCounted() {
        val r = run(Signal().groundedJumpSquat(), armSwing = true, clearTakeoff = true)
        assertEquals(r.reasons.joinToString("\n"), 0, r.jumps)
    }

    @Test
    fun jumpSquatNeverTrulyWeightlessIsNotCounted() {
        // One stretch long enough, but only down to ~0.5 g: the feet still carry weight
        val sig = Signal().hold(500, g).hold(300, 1.5f * g).hold(200, 0.5f * g, 1f)
            .hold(30, 2.5f * g).hold(170, 1.3f * g).hold(700, g)
        val r = run(sig, armSwing = true, clearTakeoff = true)
        assertEquals(r.reasons.joinToString("\n"), 0, r.jumps)
    }

    @Test
    fun jumpSquatRejectsRapidArmRotationEvenWithAClearFlight() {
        val swing = Signal().jump(flightMs = 200, flightSpin = 7f)
        val result = run(swing, armSwing = true, clearTakeoff = true, plyo = true)
        assertEquals(result.reasons.joinToString("\n"), 0, result.jumps)
        assertEquals(1, result.swings)
        val jump = run(Signal().jump(flightMs = 200), armSwing = true, clearTakeoff = true, plyo = true)
        assertEquals(jump.reasons.joinToString("\n"), 1, jump.jumps)
    }

    @Test
    fun realJumpSquatStillCounts() {
        // The lowest real one recorded: ~190 ms truly weightless in one stretch
        val r = run(Signal().jump(flightMs = 200, landG = 1.8f), armSwing = true, clearTakeoff = true)
        assertEquals(r.reasons.joinToString("\n"), 1, r.jumps)
    }

    /**
     * Stepping from one foot to the other in place of a skater bound (pilot 2026-12-01): the
     * arms swing across, so the wrist reads light (~0.75 g) for a while, but the body never
     * leaves the ground and the foot is put down from no height (~1.7 g).
     */
    private fun Signal.sideStep(landG: Float = 1.7f): Signal {
        hold(500, g)
        hold(250, 1.5f * g, 2f)
        hold(200, 0.75f * g, 2f)
        hold(30, landG * g)
        hold(170, 1.3f * g)
        return hold(700, g)
    }

    @Test
    fun skaterSideStepWithoutAFlightIsNotCounted() {
        val r = run(Signal().sideStep(), armSwing = true, sideways = true)
        assertEquals(r.reasons.joinToString("\n"), 0, r.jumps)
    }

    /**
     * Sliding the feet across with the arms swinging (watch recording 2026-12-01): a short
     * truly light moment ([weightlessMs] at ~0.3 g), the rest ~0.75 g, then a [landG] stop.
     */
    private fun Signal.slide(weightlessMs: Long, landG: Float): Signal {
        hold(500, g)
        hold(250, 1.5f * g, 2f)
        hold(weightlessMs, 0.3f * g, 2f)
        hold(200 - weightlessMs, 0.75f * g, 2f)
        hold(30, landG * g)
        hold(170, 1.3f * g)
        return hold(700, g)
    }

    @Test
    fun skaterSlideWithAShortLightMomentAndAMediumLandingIsNotCounted() {
        val r = run(Signal().slide(weightlessMs = 120, landG = 2.6f), armSwing = true, sideways = true)
        assertEquals(r.reasons.joinToString("\n"), 0, r.jumps)
    }

    @Test
    fun skaterBoundWithAClearFlightCountsOnAGentleLanding() {
        val r = run(Signal().slide(weightlessMs = 160, landG = 2.2f), armSwing = true, sideways = true)
        assertEquals(r.reasons.joinToString("\n"), 1, r.jumps)
    }

    @Test
    fun skaterBoundWithoutAWeightlessMomentCountsOnAHardLanding() {
        // Real bounds recorded with the arms swinging all through the flight land hard (2.5-11 g)
        val r = run(Signal().sideStep(landG = 5f), armSwing = true, sideways = true)
        assertEquals(r.reasons.joinToString("\n"), 1, r.jumps)
    }

    @Test
    fun everyPlyoJumpMustShowTheFeetLeavingTheGround() {
        // Box-type plyo jump: a clear flight counts...
        val real = run(Signal().jump(flightMs = 250), plyo = true)
        assertEquals(real.reasons.joinToString("\n"), 1, real.jumps)
        // ...the same shape never truly weightless (~0.55 g "flight") is turned down
        val grounded = Signal().hold(500, g).hold(250, 1.5f * g).hold(250, 0.55f * g, 0.5f)
            .hold(30, 3f * g).hold(170, 1.3f * g).hold(700, g)
        val r = run(grounded, plyo = true)
        assertEquals(r.reasons.joinToString("\n"), 0, r.jumps)
        assertTrue(r.reasons.joinToString("\n"), r.reasons.any { "lift-off" in it || "ragged" in it })
    }

    @Test
    fun skaterBoundWithNoWeightlessMomentNeedsAHardLandingToShowLiftOff() {
        // Arms swinging hide the flight: skater bounds rely on their side-step rule alone
        // (QA 2026-12-02: the general lift-off check turned down half the real bounds).
        // A 2.5 g step across is turned down; a 3.5 g landing from a real bound counts.
        assertEquals(0, run(Signal().sideStep(landG = 2.5f), armSwing = true, sideways = true, plyo = true).jumps)
        val r = run(Signal().sideStep(landG = 3.5f), armSwing = true, sideways = true, plyo = true)
        assertEquals(r.reasons.joinToString("\n"), 1, r.jumps)
    }

    @Test
    fun armSwingDrillStillRejectsAWhippedWrist() {
        val r = run(Signal().jump(flightSpin = 12f), armSwing = true)
        assertEquals(0, r.jumps)
        assertEquals(1, r.swings)
    }

    /** Writes [sig] as a DiagnosticRecorder file for [profile] / [drill], heart rate [bpm]. */
    private fun recording(sig: Signal, profile: String, drill: String, bpm: Int): File {
        val f = File.createTempFile("synthetic_$profile", ".csv")
        f.bufferedWriter().use { w ->
            w.write("# profile=$profile\n# drill=$drill\n# gyro=true\n# barometer=false\n# hrSensor=true\n")
            w.write("H,${sig.t.first()},$bpm\n")
            for (i in sig.t.indices) w.write("S,${sig.t[i]},0,0,${sig.a[i]},0,0,${sig.spin[i]},1\n")
        }
        return f
    }

    @Test
    fun skaterBoundsWithAStickBetweenThemCount() {
        // Each bound: arms across the body in the air, then ~1.4 s on the landing leg before
        // the next one. Too long for a rebound, so before the fix the run never got going.
        val sig = Signal()
        repeat(4) { sig.jump(flightMs = 350, flightSpin = 5f) }
        val f = recording(sig, "plyo", "Skater bounds", 150)
        try {
            val s = ReplayHarness.replay(f).segments[0]
            // Counted, or waiting for the heart rate to rise with the set (it can't in 6 s here)
            assertEquals(s.notes.joinToString("\n"), 4, s.jumps + s.pendingJumps)
            assertEquals(s.notes.joinToString("\n"), 0, s.jumpsRejected)
        } finally {
            f.delete()
        }
    }

    /** 4 skater bounds through a fresh tracker with the heart rate at [bpm]. */
    private fun liveTracker(bpm: Int): Pair<WorkoutSensorTracker, Signal> {
        val t = WorkoutSensorTracker(null)
        t.startReplay(SensorProfile.PLYO, "Skater bounds", gyro = true, barometer = false, hrSensor = true)
        val sig = Signal()
        repeat(4) { sig.jump(flightMs = 350, flightSpin = 2f) }
        t.replayHeartRate(sig.t.first(), bpm)
        for (i in sig.t.indices) t.replaySample(sig.t[i], 0f, 0f, sig.a[i], 0f, 0f, sig.spin[i], true)
        return t to sig
    }

    @Test
    fun jumpsShowLiveAndStayWhenTheHeartRateBacksThem() {
        val (t, sig) = liveTracker(100)
        assertEquals("shown the moment they land, not after the heart rate rises", 4, t.jumps)
        assertEquals(0, t.confirmedJumpCount)
        t.replayHeartRate(sig.now + 5_000, 150)
        assertEquals(4, t.jumps)
        assertEquals(4, t.confirmedJumpCount)
        assertEquals(0, t.jumpsRejected)
    }

    /**
     * A plyo set of 4 skater bounds after the heart rate readings [before] (bpm, one every 3 s,
     * ending as the set starts), through a fresh tracker.
     */
    private fun plyoSetAfter(before: List<Int>): Pair<WorkoutSensorTracker, Signal> {
        val t = WorkoutSensorTracker(null)
        t.startReplay(SensorProfile.PLYO, "Skater bounds", gyro = true, barometer = false, hrSensor = true)
        val sig = Signal().skip(before.size * 3_000L)
        repeat(4) { sig.jump(flightMs = 350, flightSpin = 2f) }
        before.forEachIndexed { i, bpm -> t.replayHeartRate(1_000L + i * 3_000L, bpm) }
        for (i in sig.t.indices) t.replaySample(sig.t[i], 0f, 0f, sig.a[i], 0f, 0f, sig.spin[i], true)
        return t to sig
    }

    @Test
    fun plyoFirstInTheSessionCountsOnItsOwnRise() {
        // Cold start: resting ~82. Ten hops take it to ~92, nowhere near the 120 that other
        // jumps need, nor 18 above the drill start: the set's own rise is what counts
        val (t, sig) = plyoSetAfter(listOf(83, 82, 82, 84))
        t.replayHeartRate(sig.now + 3_000, 92)
        assertEquals(4, t.confirmedJumpCount)
        assertEquals(0, t.jumpsRejected)
    }

    @Test
    fun plyoAfterAHardDrillCountsFromTheRestingLevel() {
        // 2026-11-26: the drill started at 126 (the last drill left it high), it fell to ~88 in
        // the rest, and real single-leg hops took it to ~100 — needed 129 and none counted.
        // The set is judged against the lowest reading before it, not the drill start
        val (t, sig) = plyoSetAfter(listOf(126, 118, 104, 95, 89, 88, 90, 93))
        t.replayHeartRate(sig.now + 3_000, 98)
        assertEquals(4, t.confirmedJumpCount)
        assertEquals(0, t.jumpsRejected)
    }

    @Test
    fun plyoSetWithoutAHeartRateRiseStillDoesntCount() {
        // An arm faking jumps barely moves the heart rate: still held, then taken back out
        val (t, sig) = plyoSetAfter(listOf(82, 82, 83, 82))
        t.replayHeartRate(sig.now + 3_000, 86)
        assertEquals(0, t.confirmedJumpCount)
        t.replayHeartRate(sig.now + 95_000, 86)
        assertEquals(0, t.jumps)
        assertEquals(4, t.jumpsRejected)
    }

    @Test
    fun liveJumpsAreTakenBackIfTheHeartRateNeverRises() {
        val (t, sig) = liveTracker(100)
        assertEquals(4, t.jumps)
        t.replayHeartRate(sig.now + 95_000, 100)
        assertEquals("not backed within 90 s: taken back out", 0, t.jumps)
        assertEquals(4, t.jumpsRejected)
    }

    /**
     * Push-up-shaped wrist signal through a fresh tracker: gravity [forearmG] along the forearm
     * (watch x), the forearm tilted (y -0.3 g, z +0.4 g) between reps and upright (y, z ~0.08 g)
     * for ~0.3 s each rep, every 1.4 s. [stopAfter] reps fed (default all [reps]).
     */
    private fun pushUps(reps: Int, forearmG: Float = -0.93f, spin: Float = 0.8f, stopAfter: Int = reps): WorkoutSensorTracker {
        val t = WorkoutSensorTracker(null)
        t.startReplay(SensorProfile.REPS, "Push-ups", gyro = true, barometer = false, hrSensor = true)
        var now = 1_000L
        fun hold(ms: Long, y: Float, z: Float) = repeat((ms / 10).toInt()) {
            t.replaySample(now, forearmG * g, y * g, z * g, 0.1f, spin, 0.2f, true); now += 10
        }
        fun ramp(ms: Long, y0: Float, z0: Float, y1: Float, z1: Float) {
            val n = (ms / 10).toInt()
            for (i in 0 until n) {
                val f = i / n.toFloat()
                t.replaySample(now, forearmG * g, (y0 + f * (y1 - y0)) * g, (z0 + f * (z1 - z0)) * g, 0.1f, spin, 0.2f, true); now += 10
            }
        }
        hold(3_000, -0.3f, 0.4f)
        repeat(stopAfter) {
            ramp(150, -0.3f, 0.4f, -0.08f, 0.08f); hold(150, -0.08f, 0.08f)
            ramp(150, -0.08f, 0.08f, -0.3f, 0.4f); hold(950, -0.3f, 0.4f)
        }
        return t
    }

    @Test
    fun pushUpsWithTheHandPlantedCount() {
        val t = pushUps(8)
        assertEquals(8, t.confirmedRepCount)
        assertEquals(8, t.reps)
    }

    @Test
    fun firstPushUpsOfASetShowLiveBeforeTheSetIsEstablished() {
        val t = pushUps(8, stopAfter = 2)
        assertEquals("held until 3 in a row, but shown at once", 2, t.reps)
        assertEquals(0, t.confirmedRepCount)
    }

    @Test
    fun handWavedWithTheForearmLevelIsNotAPushUp() {
        // Same tilt cycles, but the forearm lies level (little gravity along it): not on the floor
        assertEquals(0, pushUps(8, forearmG = 0.1f).confirmedRepCount)
    }

    @Test
    fun forearmWhippedEachRepIsNotAPushUp() {
        assertEquals(0, pushUps(8, spin = 6f).confirmedRepCount)
    }

    @Test
    fun pogoHopsWithLongPausesStillDoNotLink() {
        // Rebound drills are unchanged: hops 1.4 s apart aren't a run of rebounds
        val sig = Signal()
        repeat(4) { sig.jump(flightMs = 350) }
        val f = recording(sig, "plyo", "Pogo hops", 150)
        try {
            val s = ReplayHarness.replay(f).segments[0]
            assertEquals(s.notes.joinToString("\n"), 0, s.jumps + s.pendingJumps)
        } finally {
            f.delete()
        }
    }

    @Test
    fun missingReadingsDuringFlightDropTheJumpWithoutCallingItFake() {
        val r = run(Signal().jump(gapInFlight = 70))
        assertEquals(0, r.jumps)
        assertEquals("a sensor gap must not count as cheating", 0, r.swings)
        assertTrue(r.reasons.joinToString("\n"), r.reasons.any { "sensor gap" in it })
    }

    @Test
    fun jumpRightAfterAGapIsNotCounted() {
        // Readings lost while standing just before the push: the push can't be measured
        val sig = Signal().hold(500, g).skip(100)
        sig.hold(250, 1.5f * g).hold(300, 0.1f * g, 0.5f).hold(30, 3f * g).hold(170, 1.3f * g).hold(700, g)
        val r = run(sig)
        assertEquals(0, r.jumps)
        assertEquals(0, r.swings)
    }

    /** Writes a DiagnosticRecorder-format file and replays it through the whole tracker. */
    @Test
    fun replayHarnessRunsTheFullTrackerRules() {
        val sig = Signal()
        repeat(4) { sig.jump() }
        val f = File.createTempFile("synthetic_jump", ".csv")
        try {
            f.bufferedWriter().use { w ->
                w.write("# profile=jump\n# drill=Tuck jumps\n# gyro=true\n# barometer=false\n# hrSensor=true\n")
                w.write("H,${sig.t.first()},135\n")
                for (i in sig.t.indices) w.write("S,${sig.t[i]},0,0,${sig.a[i]},0,0,${sig.spin[i]},1\n")
            }
            val rec = ReplayHarness.replay(f)
            assertEquals(1, rec.segments.size)
            val s = rec.segments[0]
            // First jump is held until the second follows, then all four count (heart rate 135 backs them)
            assertEquals(s.notes.joinToString("\n"), 4, s.jumps)
            assertEquals(0, s.jumpsRejected)
            assertFalse(s.notes.isEmpty())
        } finally {
            f.delete()
        }
    }

    @Test
    fun singleJumpWithoutASecondIsHeldNotCounted() {
        val sig = Signal().jump()
        val f = File.createTempFile("synthetic_single", ".csv")
        try {
            f.bufferedWriter().use { w ->
                w.write("# profile=jump\n# gyro=true\n# barometer=false\n# hrSensor=true\n")
                w.write("H,${sig.t.first()},135\n")
                for (i in sig.t.indices) w.write("S,${sig.t[i]},0,0,${sig.a[i]},0,0,${sig.spin[i]},1\n")
            }
            assertEquals(0, ReplayHarness.replay(f).segments[0].jumps)
        } finally {
            f.delete()
        }
    }
}
