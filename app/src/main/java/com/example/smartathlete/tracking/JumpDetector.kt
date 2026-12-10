package com.example.smartathlete.tracking

import kotlin.math.max

/**
 * Finds real jumps in the wrist accelerometer, and ignores the watch just being swung,
 * flicked or shaken by hand — including the arm being swung up and down while the watch
 * is worn, to fake jumps for the coach.
 *
 * A real jump has three parts, and all three must be there, in this order:
 *
 *   1. Push-off   the legs push the whole body up: the watch feels well over 1 g, and keeps
 *                 feeling it for a while ([MIN_PUSH_MS]: legs extend over ~200-300 ms; an
 *                 arm flick is a short spike). The speed gained must fit the flight that
 *                 follows (a higher jump needs a bigger push).
 *   2. Flight     the whole body is falling freely: the watch feels light (under ~0.6 g;
 *                 not 0, the arms still move a little in the air) steadily for at least
 *                 [MIN_FLIGHT_MS], not just a short dip. A hand swing gets a brief, ragged dip.
 *   3. Landing    the feet hit the ground: a hard shock travels up the body (> ~1.7 g at
 *                 the wrist, [LANDING_PEAK]) and the legs then absorb it, so the watch stays
 *                 over 1 g for a moment ([MIN_ABSORB_MS]). An arm braked in mid-air slows
 *                 down smoothly, with no shock and no absorption.
 *
 * During the flight the wrist must also not rotate much: swinging the forearm up and down
 * turns the watch through a large angle while it "falls", a body in the air doesn't
 * ([MAX_FLIGHT_TURN] in total, [MAX_FLIGHT_SPIN] on average). Drills that drive the arms
 * through the flight (bounds, broad / lateral / skater jumps: [armSwing]) get wider limits.
 *
 * A movement with the jump's shape that fails one of these is reported as [swingRejected]
 * (the coach sees how many were not counted). What still gets past (e.g. a skilled arm
 * toss) is caught by the heart-rate check in [WorkoutSensorTracker]: jumps that don't raise
 * the heart rate are not counted.
 *
 * Plyometric mode ([plyometric], Plyometrics drills) is stricter still. Plyometric drills are
 * runs of quick rebounds, so on top of the checks above:
 *
 *   - Ground contact is measured: the time from a counted jump's landing impact to the next
 *     take-off ([contactMs]). The tracker only counts unbroken runs of rebounds.
 *     A "contact" shorter than [PLYO_MIN_CONTACT_MS] isn't a foot on the ground.
 *   - The landing must be a foot strike: the shock reaches [LANDING_PEAK] within
 *     [PLYO_MAX_LANDING_RISE_MS] of the end of the flight. Feet hitting the ground send a
 *     sharp shock up the body; an arm stopped by its own muscles builds up to it slowly.
 *   - The push must fit the flight more closely ([PLYO_MIN_PUSH_RATIO]..[PLYO_MAX_PUSH_RATIO]).
 *   - In a rebound the ground contact itself is the push, so it may be shorter than
 *     [MIN_PUSH_MS] (stiff pogo contacts are ~100-200 ms), but never under
 *     [PLYO_REBOUND_MIN_PUSH_MS]. The first jump of a run needs the full [MIN_PUSH_MS].
 *
 * Box and depth drills (only when the watch has a barometer, which then has to confirm them;
 * see WorkoutSensorTracker):
 *   - [allowSoftLanding]  landing on a box near the top of the jump is softer than landing on
 *                         the ground: a landing peak down to [BOX_LANDING_PEAK] is allowed, and
 *                         reported as [JumpInfo.softLanding]. The tracker counts it only if the
 *                         barometer shows the athlete ended up higher.
 *   - [allowDrops]        a depth jump starts by stepping off a box: a real flight and a hard,
 *                         sharp landing, but no push. That "drop" isn't a jump (nor a faked one);
 *                         the jump straight out of its landing is reported with
 *                         [JumpInfo.afterDrop], and the tracker counts it only if the barometer
 *                         shows the athlete came down from a box.
 */
class JumpDetector {
    companion object {
        private const val G = 9.80665f
        // Tuned for a wrist: during a real jump the arms still move, so the watch doesn't
        // feel fully weightless. Too strict = real jumps missed; too loose = swings counted.
        /** "Light" (in the air): below ~0.6 g (the arms still move, so a wrist rarely reads 0) */
        private const val FREEFALL = 5.9f
        /** A short wobble inside a flight is allowed up to this (~0.9 g) */
        private const val FREEFALL_SOFT = 8.8f
        /** ~4 cm jump: shorter "flights" are what an arm can fake; real jump drills fly 250 ms+ */
        const val MIN_FLIGHT_MS = 180L
        private const val MAX_FLIGHT_MS = 900L
        /** Share of the flight that must be light */
        private const val MIN_WEIGHTLESS_SHARE = 0.65f
        /** Landing impact starts over ~1.4 g ... */
        private const val LANDING = 13.7f
        /** ... within this long after the flight ends */
        private const val LANDING_WINDOW_MS = 250L
        /** The shock of the feet hitting the ground: peak over ~1.9 g at the wrist */
        private const val LANDING_PEAK = 18.6f
        /** After the impact the legs absorb it: over ~1.1 g for at least this long */
        private const val ABSORB = 10.8f
        private const val MIN_ABSORB_MS = 40L
        /** How long after the impact the landing is looked at before judging */
        private const val LANDING_EVAL_MS = 200L
        /** Push-off searched in this window before take-off */
        private const val PUSH_WINDOW_MS = 700L
        /** Push-off: over ~1.1 g ... */
        private const val PUSH_LEVEL = 10.8f
        /** ... for at least this long (legs extending), ending shortly before take-off */
        private const val MIN_PUSH_MS = 130L
        private const val PUSH_END_GAP_MS = 300L
        /** Push speed vs the speed the flight needs (g·t/2). Wrist arm swing adds some on top. */
        private const val MIN_PUSH_RATIO = 0.25f
        private const val MAX_PUSH_RATIO = 6.0f
        /** Mean wrist spin during flight above this (rad/s) = the arm was whipped */
        private const val MAX_FLIGHT_SPIN = 6.0f
        /** Total wrist turn during flight above this (rad, ~75°) = the forearm was swung */
        private const val MAX_FLIGHT_TURN = 1.3f
        // Arm-swing drills ([armSwing]): bounds and broad / lateral / skater jumps drive the
        // arms hard through the flight (across the body, or from behind to in front), so a
        // real one turns the wrist ~90-150°. The limits above would reject every one of them.
        // A forearm whipped faster than this still fails, and the push, flight, foot strike,
        // run and heart-rate checks all still apply.
        // A clear flight ([clearFlight]: truly weightless, < ~0.6 g, for at least MIN_FLIGHT_MS
        // in all, the evidence a jump in place must show) is real. Then softer evidence
        // elsewhere doesn't reject it: recorded real jumps (2026-11-24) with clear flights
        // landed at 1.4-1.8 g (coached "land softly"), pushed at 6-10× what the flight needs
        // (arms swung up), or flew in a window stretched by the arms
        /** Landing peak a clear flight needs (~1.4 g, = [LANDING]); others need [LANDING_PEAK] */
        private const val CLEAR_FLIGHT_LANDING_PEAK = 13.7f
        /** Push vs flight ratio a clear flight may reach (others: MAX / PLYO_MAX_PUSH_RATIO) */
        private const val CLEAR_FLIGHT_MAX_PUSH_RATIO = 12f
        private const val ARM_SWING_MAX_FLIGHT_SPIN = 9.0f
        private const val ARM_SWING_MAX_FLIGHT_TURN = 2.6f
        // Recorded skater bounds (Galaxy Watch 5, 2026-11-24) showed the arms keep moving all
        // through the flight: the wrist reads 0.6-0.9 g in the air, never the < 0.6 g of a jump
        // in place, and the landing is buried in the arm swing across the body. So in these
        // drills "in the air" is below ~0.9 g (wobbles to ~1.25 g), and the push carries the
        // sideways speed too (push vs flight ratios of 5.7-9.9 were real bounds).
        private const val ARM_SWING_LIGHT = 8.8f
        private const val ARM_SWING_LIGHT_SOFT = 12.3f
        private const val ARM_SWING_MIN_FLIGHT_MS = 100L
        private const val ARM_SWING_MAX_PUSH_RATIO = 20f
        /**
         * ...so the push must come from the legs: the wrist is carried along by the body and
         * barely rotates (real bounds: ~1-5 rad/s on average). A push made by swinging the arm
         * spins the wrist faster.
         *
         * Loosened 2026-12-01 (user: lower the plyo conditions moderately, fast athletes'
         * real reps were lost): 5 rad/s turned down real skater bounds at 5.5-7.3 rad/s, while
         * every recorded side slide pushed at 4.7 rad/s or less.
         */
        private const val ARM_SWING_MAX_PUSH_SPIN = 8.0f
        /**
         * Tuck jumps drive the hands up to the knees, so the push spins the wrist more: real
         * tuck jumps were turned down at 5.2-9.9 rad/s; every recorded toe bounce that got
         * this far pushed at 4.4 rad/s or less (2026-12-01).
         */
        private const val TUCK_MAX_PUSH_SPIN = 10.0f
        /** Tuck jumps ([tuck]): light time the broken-up flight must hold, and its least share */
        private const val TUCK_MIN_LIGHT_MS = 60L
        private const val TUCK_MIN_LIGHT_SHARE = 0.2f
        // Jumps in place ([inPlace]: squat, tuck, vertical / countermovement jumps). Pilot
        // 2026-11-26 (all-women group, shorter athletes): real squat and tuck jumps were turned
        // down. A lower jump lands softer and pushes off over a shorter leg extension, so
        // these drills accept:
        /** ...a landing from ~1.4 g (others need [LANDING_PEAK] unless the flight was clear) */
        private const val IN_PLACE_LANDING_PEAK = 13.7f
        /** ...a push-off from this long (shorter legs extend faster) */
        private const val IN_PLACE_MIN_PUSH_MS = 100L
        /**
         * ...but a jump in place must really leave the ground: the wrist truly weightless
         * (< ~0.6 g) for at least this long in all. Faking a jump squat (squat, rise onto the
         * toes, swing the arms up, no take-off) passed the loose arm-swing flight with almost
         * none of it (0-80 ms) and a soft landing (pilot 2026-11-30). Real jumps in the pilot
         * recordings show 190-350 ms (real jump squats, 2026-11-26), fakes 0-80 ms.
         * Applied with [needsClearTakeoff].
         *
         * Pilot 2026-12-01: fake jump squats (the full jump movement, feet never leaving the
         * ground) still counted: short dips at the top of the rise and the arm brake added up
         * past 120 ms. A body in the air is weightless in one stretch, so the time must now be
         * unbroken ([strictRunMs]), and it must go deep at least once
         * ([IN_PLACE_MAX_FLIGHT_MIN]): feet still on the ground carry some weight. Every real
         * jump squat / squat jump recorded (2026-11-24, 2026-11-26) held one unbroken stretch
         * of 190-350 ms reaching 0.01-0.34 g.
         *
         * Loosened 2026-12-01 to 140 ms (user: lower the conditions moderately, fast
         * athletes' real reps were lost): a 2026-12-01 set had jumps at 140 and 149 ms (one
         * reaching 0.11 g, 390 ms up). 120 ms also passed low 170-270 ms hops in the 2026-11-30
         * fake-test sessions; real jump squats never flew under 260 ms.
         */
        //
        // QA 2026-12-02 (all real jump squats): 13 real ones were weightless only 30-110 ms in
        // one go. 110 ms would count 2 more of them but also 3 more of the 12 recorded
        // feet-down fakes, so it stays at 140 ms.
        private const val IN_PLACE_MIN_WEIGHTLESS_MS = 140f
        /**
         * Defense prep 2026-12-06 (user: correct jump squats must not be turned down): real
         * jump squats that swing the arms in the air break the weightless stretch in two
         * (QA 2026-12-02 15:42, all real: 240 ms weightless in all, longest piece 110 ms, down
         * to 0.21 g). The same [IN_PLACE_MIN_WEIGHTLESS_MS] in all passes when the flight also
         * goes this deep (~0.30 g): feet still on the ground keep weight on the wrist. The
         * recorded feet-down fakes (QA 14:48, after ~27 s) were weightless 90-111 ms in all.
         * A split flight must also land with a foot strike of [SPLIT_FLIGHT_MIN_LANDING]: the
         * real ones landed 2.5-3.1 g, while the extra movements it would have passed in the
         * 2026-12-01 15:00 session (where the user reported fakes counting) stopped at 1.7-1.9 g.
         */
        private const val SPLIT_FLIGHT_MAX_MIN = 2.95f
        private const val SPLIT_FLIGHT_MIN_LANDING = 23.5f // ~2.4 g
        /**
         * Jump squats with a clear flight (this long weightless in one go) aren't held to the
         * push length: real ones out of a deep squat measured pushes of only 30-60 ms while
         * flying 180-200 ms (QA 2026-12-02). Replayed: real 7 -> 9 of 25 (QA 15:42) and 5 -> 7
         * of 13 (QA 14:48); the feet-down fakes 2 -> 3 of 12.
         */
        private const val CLEAR_TAKEOFF_EXCUSES_PUSH_MS = 150f
        /**
         * Capstone defense demo, 2026-12-07 (user: loosen jump squats a little; the pilot
         * athletes' 10 real ones were all rejected). Lighter athletes' jump squats are low and
         * the arms break the weightless time (40-140 ms in all), and their quick push read as an
         * arm flick, yet they land hard (pilot 2026-12-01 16:21: 3.8-7.9 g, down to 0.21-0.28 g).
         * A landing of [HARD_LANDING_MIN] after going under [SPLIT_FLIGHT_MAX_MIN] (~0.30 g) for
         * [HARD_LANDING_MIN_WEIGHTLESS_MS] in all passes both rules. The recorded feet-down fakes
         * landed 1.5-2.7 g; the one harder one (4.9 g) never went under 0.57 g. 3.3 g keeps out a
         * 3.2 g rep of the 2026-12-01 15:00 session where fakes were reported.
         */
        // Demo 2026-12-07, second step (user: average jump squats must count): 3.3 -> 2.8 g, the
        // flight down to ~0.45 g (arms swinging push the wrist), 60 ms weightless in all. A
        // feet-down jump squat (JumpSyntheticTest: 0.40 g, 2.5 g landing) still stays out.
        private const val HARD_LANDING_MIN = 27.5f // ~2.8 g
        private const val HARD_LANDING_MIN_WEIGHTLESS_MS = 60f
        private const val HARD_LANDING_MAX_MIN = 4.4f
        /**
         * Demo 2026-12-07, second step (user: average jump squats must count): a soft landing
         * back into the squat (as the phone's drill description asks) passes when the flight
         * went under [SOFT_LANDING_MAX_MIN] for [SOFT_LANDING_MIN_WEIGHTLESS_MS] in all.
         */
        private const val SOFT_LANDING_MIN_WEIGHTLESS_MS = 100f
        private const val SOFT_LANDING_MAX_MIN = 2.95f
        /** ...and the flight must dip below this (~0.45 g) at least once */
        private const val IN_PLACE_MAX_FLIGHT_MIN = 4.4f
        /**
         * Skater / lateral bounds ([sidewaysBound]) are never truly weightless at the wrist (the
         * arms keep swinging), so they were judged on a loose "light" flight that stepping from
         * one foot to the other also shows (pilot 2026-12-01: side-to-side steps without leaving
         * the ground counted). In 88 real bounds recorded 2026-11-24 a bound had either a truly
         * weightless moment ([SIDEWAYS_CLEAR_MS] under ~0.6 g) or a hard landing from the fall
         * (2.45-11 g; one at 2.1 g). Without the first, the foot strike must reach
         * [SIDEWAYS_STEP_LANDING]: a step lands from no height. Set under the 2.1 g real one:
         * losing a bound in a run of rebounds also loses the run's held bounds around it.
         */
        //
        // Pilot 2026-12-01 (watch recording 20261201-155510, all side slides): sliding the feet
        // with the arms swinging still went briefly weightless (up to 210 ms) and landed at
        // 2.1-4.7 g, like the gentler real bounds. The user chose the middle trade-off: one
        // unbroken weightless stretch of [SIDEWAYS_CLEAR_MS], or a landing of
        // [SIDEWAYS_STEP_LANDING]. On the recordings: 73 of 84 real bounds pass, 6 of 10 slides
        // are stopped. Stricter (4.8 g / 220 ms) stopped every slide but only 51 of 84 real.
        // Loosened 2026-12-01 to 130 ms / 2.8 g (user: lower the conditions moderately): real
        // bounds were turned down at 130-140 ms and 2.8-3.0 g; the recorded slides that were
        // stopped reached at most 120 ms and 2.7 g, so they still are.
        private const val SIDEWAYS_CLEAR_MS = 130f
        private const val SIDEWAYS_STEP_LANDING = 27.5f // ~2.8 g
        /**
         * Tuck jumps: hands meeting the knees in the air jolt the wrist to ~1.4-1.8 g. That's
         * still the flight; only a harder reading (a foot strike: 2.2-10 g recorded) lands it.
         */
        private const val TUCK_IN_AIR_MAX = 17.6f
        /**
         * Pilot 2026-12-01: rising onto the toes (feet never leaving the ground) counted as tuck
         * jumps: the loose tuck flight (light under ~0.9 g) and a heel drop onto the ground
         * pass. Feet on the ground keep the wrist from ever going truly light, so a tuck jump
         * that never reads under [TUCK_GROUNDED_MIN] (~0.55 g) must stay off the ground, take-off
         * to impact, for at least [TUCK_GROUNDED_MIN_AIR_MS]. Real tuck jumps recorded
         * 2026-11-26 dipped to 0.15-0.47 g, or (three of them) stayed at 0.61-0.77 g but flew
         * 340-600 ms.
         */
        private const val TUCK_GROUNDED_MIN = 5.4f
        private const val TUCK_GROUNDED_MIN_AIR_MS = 300L
        /**
         * Tuck jumps: the push must be able to launch the flight. Tester 2026-12-03: raising
         * the arms alone (feet down) counted as tuck jumps. The tuck flight is loose (light
         * under ~0.9 g, readings to ~1.8 g inside it, see [TUCK_IN_AIR_MAX]), so an arm swung
         * up and brought down gives push, "flight" and a braked "landing". What it can't give
         * is the push a body needs to stay up that long: the arm's own drive is short and weak
         * (the recorded arm swing before a jump, 2026-12-02 16:09 at 56.7 s: 0.9 m/s for a
         * 570 ms "flight", 0.33 of what it needs). A tuck jump's push must reach this share of
         * g·flight/2. Legs pushing the body, with the arms driving on top, give more: labelled
         * real tuck jumps 1.2-17×, except 3 below 0.8 (two only "assumed real", one with a
         * clear flight, see [TUCK_CLEAR_RUN_MS]).
         */
        private const val TUCK_MIN_PUSH_RATIO = 0.8f
        /**
         * ...unless the flight itself shows the body was in the air: weightless (< ~0.6 g)
         * this long in one go. The arms stretch the loose tuck flight window around a real
         * flight, so its push can look too small: a real slow tuck jump (2026-12-01 106.2 s)
         * pushed 0.7 of a 320 ms window but was weightless 260 ms in one go; tuck jumps of the
         * 2026-12-01 16:51 set pushed 0.3-0.8 of 660-900 ms windows with 150-180 ms weightless.
         * The recorded arm swing (2026-12-02 56.7 s) was weightless 100 ms at most.
         */
        private const val TUCK_CLEAR_RUN_MS = 150f
        /**
         * Lift-off, every plyometric jump (user 2026-12-01: "all plyo has another condition to
         * confirm the ground lift-off actually happened"). The body in the air makes the wrist
         * truly weightless: at least [PLYO_LIFTOFF_MS] in one go, dipping below
         * [PLYO_LIFTOFF_MIN] (~0.5 g). Where the arms hide that, the drill's own proof of a
         * flight stands in: tuck jumps [TUCK_GROUNDED_MIN_AIR_MS] up (hands to the knees),
         * skater / lateral bounds a landing of [SIDEWAYS_LIFTOFF_LANDING] (arms swinging
         * across). Jump squats need more ([IN_PLACE_MIN_WEIGHTLESS_MS]). Tuck jumps' weightless
         * moment is cut short by the hands meeting the knees (real ones: 0.12 g for only 60 ms),
         * so it may be as short as [TUCK_LIFTOFF_MS]; the dip below ~0.5 g is what shows it.
         * Measured on the recordings: real single-leg hops 17/17, jump squats 20/20, tuck jumps
         * (incl. the fast 2026-12-01 set) all, skater bounds 75/80 still pass; 1 of 4 slides
         * that got through before is stopped.
         */
        private const val PLYO_LIFTOFF_MS = 80f
        private const val TUCK_LIFTOFF_MS = 30f
        private const val PLYO_LIFTOFF_MIN = 4.9f // ~0.5 g
        /** Skater / lateral bound with no weightless moment: a landing from real height (~4.0 g) */
        private const val SIDEWAYS_LIFTOFF_LANDING = 39.2f
        /** ...over the last this-long of the push (the drive into take-off) */
        private const val PUSH_SPIN_WINDOW_MS = 150L
        private const val REFRACTORY_MS = 350L
        /**
         * Jump-shaped movements that take off within this of the last one's landing are one
         * movement ([JumpInfo.movementStartAt]). One tuck jump is several of them on the wrist
         * (tester 2026-12-03: 2 tuck jumps counted as 6): the arm swing before the jump, the
         * jump, and the arms swung up again while standing up out of the landing, whose "push"
         * is the landing itself. Recorded 2026-12-02 16:09: a jump at 58.6 s, then two more
         * counted at 59.4 and 60.2 s, each 330-370 ms after the landing before it.
         * A new tuck jump has to absorb the landing and push off again, which real ones
         * recorded did 380 ms+ after landing, except where the flight itself shows a jump
         * ([NEW_JUMP_RUN_MS], [NEW_JUMP_LANDING]).
         */
        const val SAME_MOVEMENT_MS = 400L
        /**
         * ...a flight that shows a jump on its own starts a movement of its own however soon it
         * follows: weightless this long in one go, reaching under [NEW_JUMP_MIN] (~0.3 g), or a
         * foot strike of [NEW_JUMP_LANDING] (~4 g). Real rebound tuck jumps 349-380 ms after a
         * landing (2026-12-01 179.6 / 180.4 s, 2026-12-02 73.0 s): 120 ms down to 0.09 g, a
         * 9.2 g strike, 160 ms down to 0.19 g. The arms swung up standing up out of a landing
         * (2026-12-02 59.4 / 60.2 s): 30-80 ms weightless, landing 2.2-3.4 g.
         */
        private const val NEW_JUMP_RUN_MS = 100f
        private const val NEW_JUMP_MIN = 2.9f
        private const val NEW_JUMP_LANDING = 39.2f

        // Plyometric mode (see the class comment)
        /** Shortest real ground contact between two rebounds */
        const val PLYO_MIN_CONTACT_MS = 60L
        /** Flight end (last light sample) to the landing shock peak: a foot strike is sharp */
        private const val PLYO_MAX_LANDING_RISE_MS = 120L
        /**
         * Arm-swing drills: the arms brake before a travelling (often single-leg) landing, so
         * the wrist stops feeling light a little before the foot strikes.
         */
        private const val ARM_SWING_MAX_LANDING_RISE_MS = 350L
        private const val PLYO_MIN_PUSH_RATIO = 0.35f
        private const val PLYO_MAX_PUSH_RATIO = 5.0f
        /** Push needed for a take-off straight out of a rebound contact */
        private const val PLYO_REBOUND_MIN_PUSH_MS = 60L
        /** Contact longer than this isn't a rebound (the push is then checked as a fresh jump) */
        const val PLYO_REBOUND_MAX_CONTACT_MS = 800L
        /** Landing on a box (near the top of the jump) peaks over ~1.5 g at the wrist */
        private const val BOX_LANDING_PEAK = 14.7f
        /**
         * Samples further apart than this (100 Hz = 10 ms; ~4 lost) mean readings went
         * missing: a flight or landing with a hole in it can't be judged, and neither can a
         * push-off measured across one. Such a candidate is dropped, not counted as a fake.
         */
        const val MAX_SAMPLE_GAP_MS = 40L
        private const val BUFFER = 128 // > PUSH_WINDOW_MS at 100 Hz
    }

    // Recent |a| (m/s²), wrist spin (rad/s) and their times (ms), for the push-off before take-off
    private val magBuf = FloatArray(BUFFER)
    private val spinBuf = FloatArray(BUFFER)
    private val timeBuf = LongArray(BUFFER)
    private var bufHead = 0
    private var bufCount = 0

    private enum class Phase { GROUND, FLIGHT, LANDING }
    private var phase = Phase.GROUND
    private var flightStart = 0L
    private var lastWeightless = 0L
    private var flightSamples = 0
    private var weightlessSamples = 0
    /** Flight samples truly light (< [FREEFALL]), whatever [light] the drill uses, and their time (ms) */
    private var strictSamples = 0
    private var strictMs = 0f
    /** Longest unbroken stretch of the flight under [FREEFALL] (ms), and the one under way */
    private var strictRunMs = 0f
    private var strictRunNow = 0f
    /** Lowest reading of the flight (m/s²) */
    private var flightMinMag = 0f
    private var spinSum = 0f
    /** Total wrist turn during the flight (rad), from gyroscope speed × time */
    private var turn = 0f
    private var lastSampleAt = 0L
    private var pushSpeed = 0f
    private var pushMs = 0L
    /** Mean wrist spin (rad/s) over the push measured in [pushMs] */
    private var pushSpin = 0f
    private var lastJumpAt = 0L
    // Landing being looked at
    private var flightMs = 0L
    private var impactAt = 0L
    private var landingPeak = 0f
    private var absorbFrom = 0L
    private var absorbMs = 0L
    /** When the flight ended (last light sample) and when the landing shock reached [LANDING_PEAK] */
    private var flightEndAt = 0L
    private var shockAt = 0L

    /** When the landing shock reached [BOX_LANDING_PEAK] (box landings) */
    private var softShockAt = 0L
    /** The landing being judged peaked under [LANDING_PEAK] (allowed with [allowSoftLanding]) */
    private var soft = false

    // Ground contact (plyometric rebounds): the last landing, and whether it was a counted jump
    // or a depth-jump drop
    private var lastLandingAt = 0L
    private var lastLandingWasJump = false
    private var lastLandingWasDrop = false
    /** Take-off of the last drop (stepping off the box) */
    private var dropTakeoffAt = 0L
    /** Contact before the take-off of the flight being watched; -1 = not straight after a jump */
    private var flightContactMs = -1L
    /** Take-off of the flight being watched minus the last judged landing, counted or not; -1 = none */
    private var flightSinceLandingMs = -1L
    /** The flight being watched took off straight out of a drop's landing */
    private var flightAfterDrop = false
    private var flightDropTakeoffAt = 0L
    /** Last time readings went missing ([MAX_SAMPLE_GAP_MS]); 0 = none */
    private var lastGapAt = 0L
    /** The flight being watched took off with missing readings in its push-off window */
    private var flightAfterGap = false
    /** Take-off of the first jump-shaped movement in the chain the last judged landing ended ([SAME_MOVEMENT_MS]) */
    private var movementStartAt = 0L
    /** ...and of the chain the flight being watched belongs to */
    private var flightMovementStartAt = 0L

    /** Stricter checks for plyometric rebounds (see the class comment). */
    var plyometric = false
    /** Box drills: soft landings on a box allowed (the tracker confirms them by barometer). */
    var allowSoftLanding = false
    /** Depth drills: a drop off a box (no push) may precede a jump (confirmed by barometer). */
    var allowDrops = false
    /**
     * Arm-swing drills (bounds, broad / lateral / skater / squat jumps): the wrist may turn and spin
     * more during the flight, and the landing shock may come a little later after it.
     */
    var armSwing = false
    /**
     * Tuck jumps (with [armSwing]): the knees are pulled up and the hands brought to them in
     * the air, so the wrist is pushed around all through the flight and never reads steadily
     * light (recorded 2026-11-26: 24-63% of the flight window under ~0.9 g, < 0.6 g for 0-100 ms
     * at a time). The flight must still hold [TUCK_MIN_LIGHT_MS] of light readings, at least
     * [TUCK_MIN_LIGHT_SHARE] of it; push, foot strike, absorption, run and heart rate are
     * checked as usual. The tracker judges the jump's height on the whole take-off-to-landing
     * time ([JumpInfo.airMs]) instead of the light part.
     */
    var tuck = false
    /**
     * Jumps in place (squat, tuck, vertical / countermovement jumps): lower, softer jumps by
     * shorter or lighter athletes still count (see [IN_PLACE_LANDING_PEAK]). Not for bounds
     * and skater jumps, whose arm-swing fakes the stricter landing check catches.
     */
    var inPlace = false
    /**
     * Jump squats, vertical and countermovement jumps: the wrist must be truly weightless for
     * [IN_PLACE_MIN_WEIGHTLESS_MS], so a squat with an arm swing that never leaves the ground
     * isn't counted. Not tuck or star jumps: hands to knees / arms flung out break up the flight.
     */
    var needsClearTakeoff = false
    /**
     * Skater and lateral bounds (with [armSwing]): without a truly weightless moment the
     * landing must be a hard foot strike, see [SIDEWAYS_STEP_LANDING].
     */
    var sidewaysBound = false
    /**
     * Lateral bounds (with [armSwing]): bounded for distance and landed softly on one leg,
     * held, then reset. The wrist rarely reads weightless (arms swung wide: lowest 0.55-0.75 g)
     * and the stuck landing is soft (1.5-2.9 g), so the lift-off check would turn real ones
     * down: QA 2026-12-02, 0 of ~9 real lateral bounds counted, while the fakes stamped down
     * at 4.7-4.8 g and passed it anyway. The user chose real reps counting first: these keep
     * the base checks (leg push, foot strike, absorption, wrist spin, run, heart rate) only.
     */
    var stickLanding = false

    // "In the air" levels and shortest flight for the current drill
    private val light: Float get() = if (armSwing) ARM_SWING_LIGHT else FREEFALL
    private val lightSoft: Float get() = if (tuck) TUCK_IN_AIR_MAX else if (armSwing) ARM_SWING_LIGHT_SOFT else FREEFALL_SOFT
    /** Reading that ends the flight as a landing impact (tuck jumps: only a foot strike does) */
    private val landingStart: Float get() = if (tuck) TUCK_IN_AIR_MAX else LANDING
    private val minFlightMs: Long get() = if (armSwing) ARM_SWING_MIN_FLIGHT_MS else MIN_FLIGHT_MS

    /**
     * A counted jump. Times are the accelerometer's event times (ms).
     *   [contactMs]   ground contact before the take-off, from the previous counted jump's
     *                 (or drop's) landing; -1 when that landing wasn't one
     *   [beforeAt]    when the athlete last stood still before it: the drop's take-off for a
     *                 depth jump, otherwise this jump's take-off (for the barometer)
     */
    data class JumpInfo(
        val takeoffAt: Long,
        val impactAt: Long,
        val flightMs: Long,
        val contactMs: Long,
        val softLanding: Boolean,
        val afterDrop: Boolean,
        val beforeAt: Long,
        /**
         * Take-off minus the last landing of any jump-shaped movement, counted or turned down
         * (-1 = none yet). A bounce straight out of a turned-down one is still a bounce.
         */
        val sinceLandingMs: Long = -1L,
        /**
         * Take-off of the first jump-shaped movement (counted or turned down) of the chain this
         * one belongs to: each took off within [SAME_MOVEMENT_MS] of the landing before it, and
         * its flight didn't show a jump on its own.
         * Equal = one movement (e.g. the arm swing, the tuck jump and standing up out of it).
         */
        val movementStartAt: Long = takeoffAt,
    ) {
        /** Take-off to landing impact: the whole time in the air, light readings or not. */
        val airMs: Long get() = impactAt - takeoffAt
    }

    /** The jump just reported by [onSample] (null after a false return). */
    var lastJump: JumpInfo? = null; private set
    /** Ground contact (ms) before the jump just reported, -1 if it wasn't a rebound. */
    val contactMs: Long get() = lastJump?.contactMs ?: -1L

    /** Why the last candidate was turned down (for logs / tuning). */
    var lastRejectReason: String? = null; private set
    /**
     * The last candidate had a jump's shape (push, flight, landing) but failed a check an arm
     * swing fails: counted as "jump-like movement not counted" for the coach.
     */
    var swingRejected = false; private set
    /** Each judged candidate, for Logcat ("adb logcat -s JumpDetector") while tuning. */
    var log: ((String) -> Unit)? = null

    fun reset() {
        bufHead = 0; bufCount = 0
        phase = Phase.GROUND
        lastJumpAt = 0L
        lastSampleAt = 0L
        lastGapAt = 0L
        flightAfterGap = false
        lastLandingAt = 0L
        lastLandingWasJump = false
        lastLandingWasDrop = false
        flightContactMs = -1L
        flightAfterDrop = false
        movementStartAt = 0L
        flightMovementStartAt = 0L
        lastJump = null
    }

    /** Take-off: note the ground contact since the last counted jump's (or drop's) landing. */
    private fun takeOff(now: Long, spin: Float, magnitude: Float) {
        flightMinMag = magnitude
        val fromLanding = (lastLandingWasJump || lastLandingWasDrop) && lastLandingAt > 0L
        flightContactMs = if (fromLanding) now - lastLandingAt else -1L
        flightSinceLandingMs = if (lastLandingAt > 0L) now - lastLandingAt else -1L
        flightMovementStartAt = if (lastLandingAt > 0L && now - lastLandingAt < SAME_MOVEMENT_MS) movementStartAt else now
        flightAfterDrop = lastLandingWasDrop && flightContactMs in 0L..PLYO_REBOUND_MAX_CONTACT_MS
        flightDropTakeoffAt = if (flightAfterDrop) dropTakeoffAt else 0L
        flightAfterGap = lastGapAt > 0L && now - lastGapAt <= PUSH_WINDOW_MS
        measurePush(now)
        phase = Phase.FLIGHT
        flightStart = now
        lastWeightless = now
        flightSamples = 1
        weightlessSamples = 1
        strictSamples = 0
        strictMs = 0f
        strictRunMs = 0f
        strictRunNow = 0f
        spinSum = spin
        turn = 0f
    }

    /** A flight that wasn't a jump: a run of rebounds is broken. */
    private fun noJump() {
        lastLandingWasJump = false
        lastLandingWasDrop = false
        phase = Phase.GROUND
    }

    /**
     * One accelerometer sample: [magnitude] in m/s², [now] in ms, [spin] = current wrist
     * rotation speed (rad/s, 0 when the watch has no gyroscope). True = a real jump just landed.
     * After a false return, [swingRejected] says whether a jump-shaped movement was turned down.
     */
    fun onSample(magnitude: Float, now: Long, spin: Float): Boolean {
        swingRejected = false
        lastJump = null
        var jumped = false
        // Readings went missing: a flight or landing in progress can't be judged
        val gap = if (lastSampleAt == 0L) 0L else now - lastSampleAt
        if (gap > MAX_SAMPLE_GAP_MS) {
            lastGapAt = now
            if (phase != Phase.GROUND) {
                lastRejectReason = "sensor gap ${gap}ms"
                log?.invoke("sensor gap ${gap}ms during ${phase.name.lowercase()} -> no (dropped, not a fake)")
                noJump()
            }
        }
        val dt =if (lastSampleAt == 0L) 0f else ((now - lastSampleAt).coerceIn(0L, 50L)) / 1000f
        lastSampleAt = now
        when (phase) {
            Phase.GROUND -> {
                // Plyometric rebounds leave the ground again 60-800 ms after landing, so no
                // refractory there: a take-off still needs the full push/flight/landing to count
                val refractory = if (plyometric) 0L else REFRACTORY_MS
                if (magnitude < light && now - lastJumpAt > refractory) {
                    // Take-off: how much speed did the push give, and for how long?
                    takeOff(now, spin, magnitude)
                }
            }
            Phase.FLIGHT -> {
                val flight = lastWeightless - flightStart
                when {
                    magnitude < lightSoft && now - flightStart <= MAX_FLIGHT_MS -> {
                        flightSamples++
                        if (magnitude < flightMinMag) flightMinMag = magnitude
                        spinSum += spin
                        turn += spin * dt
                        if (magnitude < FREEFALL) {
                            strictSamples++
                            strictMs += dt * 1000f
                            strictRunNow += dt * 1000f
                            if (strictRunNow > strictRunMs) strictRunMs = strictRunNow
                        } else {
                            strictRunNow = 0f
                        }
                        if (magnitude < light) {
                            weightlessSamples++
                            lastWeightless = now
                        }
                    }
                    magnitude > landingStart && now - lastWeightless <= LANDING_WINDOW_MS -> {
                        flightMs = flight
                        if (!shapeOk(checkPush = !allowDrops)) {
                            // Not jump-shaped (e.g. the dip before a jump, then the push):
                            // back to the ground at once, ready for the real take-off
                            log?.invoke("flight=${flightMs}ms -> no: $lastRejectReason")
                            noJump()
                        } else {
                            // Impact: look at the landing a little longer before judging
                            phase = Phase.LANDING
                            impactAt = now
                            landingPeak = magnitude
                            absorbFrom = now
                            absorbMs = 0L
                            flightEndAt = lastWeightless
                            shockAt = if (magnitude >= LANDING_PEAK) now else 0L
                            softShockAt = if (magnitude >= BOX_LANDING_PEAK) now else 0L
                        }
                    }
                    now - lastWeightless > LANDING_WINDOW_MS || now - flightStart > MAX_FLIGHT_MS + LANDING_WINDOW_MS -> {
                        lastRejectReason = "no landing"
                        noJump()
                    }
                    // Between ~0.5 g and 1.6 g just after the flight: wait for the impact
                }
            }
            Phase.LANDING -> {
                if (magnitude < FREEFALL) {
                    // In the air again already (a hop straight after the last one, or that
                    // "landing" was really a push): decide on what was seen, then take off
                    jumped = judge()
                    if (jumped) lastJumpAt = now
                    takeOff(now, spin, magnitude)
                    remember(magnitude, now, spin)
                    return jumped
                }
                if (magnitude > landingPeak) landingPeak = magnitude
                if (shockAt == 0L && magnitude >= LANDING_PEAK) shockAt = now
                if (softShockAt == 0L && magnitude >= BOX_LANDING_PEAK) softShockAt = now
                // Longest stretch over ~1.2 g since the impact (legs absorbing it)
                if (magnitude > ABSORB) {
                    if (absorbFrom == 0L) absorbFrom = now
                    absorbMs = max(absorbMs, now - absorbFrom)
                } else {
                    absorbFrom = 0L
                }
                if (now - impactAt >= LANDING_EVAL_MS) {
                    jumped = judge()
                    if (jumped) lastJumpAt = now
                    phase = Phase.GROUND
                }
            }
        }
        remember(magnitude, now, spin)
        return jumped
    }

    private enum class Verdict { JUMP, DROP, NO }

    private fun judge(): Boolean {
        val verdict = check()
        val ok = verdict == Verdict.JUMP
        // The run of rebounds goes on only from a counted jump's (or a drop's) landing
        lastLandingWasJump = ok
        lastLandingWasDrop = verdict == Verdict.DROP
        if (verdict == Verdict.DROP) dropTakeoffAt = flightStart
        lastLandingAt = impactAt
        // A flight that shows a jump on its own is a new movement, however soon it came
        if ((strictRunMs >= NEW_JUMP_RUN_MS && flightMinMag < NEW_JUMP_MIN) || landingPeak >= NEW_JUMP_LANDING) {
            flightMovementStartAt = flightStart
        }
        movementStartAt = flightMovementStartAt
        if (ok) {
            lastJump = JumpInfo(
                takeoffAt = flightStart,
                impactAt = impactAt,
                flightMs = flightMs,
                contactMs = flightContactMs,
                softLanding = soft,
                afterDrop = flightAfterDrop,
                beforeAt = if (flightAfterDrop) flightDropTakeoffAt else flightStart,
                sinceLandingMs = flightSinceLandingMs,
                movementStartAt = flightMovementStartAt,
            )
        }
        log?.invoke(
            (if (plyometric) "[plyo contact=${flightContactMs}ms rise=${landingRiseMs()}ms" +
                (if (soft) " soft" else "") + (if (flightAfterDrop) " after-drop" else "") + "] " else "") +
            "t0=$flightStart at=$impactAt flight=${flightMs}ms air=${impactAt - flightStart}ms light=${weightlessSamples}/${flightSamples} push=${"%.2f".format(pushSpeed)}m/s " +
                "${pushMs}ms${if (armSwing) " pushSpin=${"%.1f".format(pushSpin)} strict=$strictSamples" else ""} strictMs=${strictMs.toInt()} strictRun=${strictRunMs.toInt()} min=${"%.2f".format(flightMinMag / G)}g land=${"%.1f".format(landingPeak / G)}g absorb=${absorbMs}ms " +
                "spin=${"%.1f".format(spinSum / max(1, flightSamples))} turn=${"%.2f".format(turn)} -> " +
                when (verdict) {
                    Verdict.JUMP -> "JUMP"
                    Verdict.DROP -> "DROP (step off a box)"
                    Verdict.NO -> "no: $lastRejectReason${if (swingRejected) " (swing)" else ""}"
                }
        )
        return ok
    }

    private fun check(): Verdict {
        soft = false
        if (flightAfterGap) {
            // The push-off can't be measured across missing readings: dropped, not a fake
            lastRejectReason = "sensor gap before take-off"
            return Verdict.NO
        }
        if (!shapeOk(checkPush = !allowDrops)) return Verdict.NO
        val spin = spinSum / max(1, flightSamples)

        if (allowDrops) {
            val ratio = pushSpeed / (G * (flightMs / 1000f) / 2f)
            if (ratio < MIN_PUSH_RATIO) {
                // No push: stepping off a box (depth jump), if the landing is a real one.
                // Not a jump, and not reported as a faked one either
                val why = landingProblem(spin)
                lastRejectReason = why ?: "drop"
                return if (why == null) Verdict.DROP else Verdict.NO
            }
            if (ratio > MAX_PUSH_RATIO) {
                lastRejectReason = "push ${"%.2f".format(ratio)}"
                return Verdict.NO
            }
        }

        // Jump-shaped from here on: anything failing now looks like a faked jump
        // Plyometric rebound: the ground contact before this take-off was the push
        val rebound = plyometric && flightContactMs in 0L..PLYO_REBOUND_MAX_CONTACT_MS
        val minPushMs = if (rebound) PLYO_REBOUND_MIN_PUSH_MS else if (inPlace) IN_PLACE_MIN_PUSH_MS else MIN_PUSH_MS
        soft = plyometric && allowSoftLanding && landingPeak < LANDING_PEAK && landingPeak >= BOX_LANDING_PEAK
        // Jump squats: a short flight that lands hard (see HARD_LANDING_MIN), or a light moment
        // long enough before a soft landing (see SOFT_LANDING_MIN_WEIGHTLESS_MS)
        val hardLanding = needsClearTakeoff && (
            (landingPeak >= HARD_LANDING_MIN && flightMinMag < HARD_LANDING_MAX_MIN &&
                strictMs >= HARD_LANDING_MIN_WEIGHTLESS_MS) ||
                (flightMinMag < SOFT_LANDING_MAX_MIN && strictMs >= SOFT_LANDING_MIN_WEIGHTLESS_MS))
        val why = when {
            // A fast wrist swing can produce both a light dip and a hard stop.
            needsClearTakeoff && armSwing && spin > MAX_FLIGHT_SPIN ->
                "rapid wrist rotation during jump squat"
            pushMs < minPushMs && !hardLanding &&
                !(needsClearTakeoff && strictRunMs >= CLEAR_TAKEOFF_EXCUSES_PUSH_MS) ->
                "push only ${pushMs}ms (arm flick, not legs)"
            // A jump in place must really leave the ground (tuck jumps are judged on their own rules)
            needsClearTakeoff && strictRunMs < IN_PLACE_MIN_WEIGHTLESS_MS && !hardLanding &&
                !(strictMs >= IN_PLACE_MIN_WEIGHTLESS_MS && flightMinMag < SPLIT_FLIGHT_MAX_MIN &&
                    landingPeak >= SPLIT_FLIGHT_MIN_LANDING) ->
                "weightless only ${strictRunMs.toInt()}ms in one go (didn't leave the ground)"
            needsClearTakeoff && flightMinMag > IN_PLACE_MAX_FLIGHT_MIN ->
                "never weightless, lowest ${"%.2f".format(flightMinMag / G)}g (feet still on the ground)"
            // Every plyometric jump: the feet must be seen to leave the ground
            plyometric && !hardLanding && !liftOffShown() ->
                "no lift-off seen (weightless ${strictRunMs.toInt()}ms in one go, lowest ${"%.2f".format(flightMinMag / G)}g" +
                    (if (tuck) ", ${impactAt - flightStart}ms up" else "") +
                    (if (sidewaysBound) ", ${"%.1f".format(landingPeak / G)}g landing" else "") + ")"
            // Tuck jumps: never light and barely off the ground = up on the toes
            tuck && flightMinMag > TUCK_GROUNDED_MIN && impactAt - flightStart < TUCK_GROUNDED_MIN_AIR_MS ->
                "never weightless (lowest ${"%.2f".format(flightMinMag / G)}g) and ${impactAt - flightStart}ms up (rose onto the toes)"
            // Tuck jumps: an arm swung up and down has the shape but not the push (see TUCK_MIN_PUSH_RATIO)
            tuck && strictRunMs < TUCK_CLEAR_RUN_MS && pushRatio() < TUCK_MIN_PUSH_RATIO ->
                "push ${"%.2f".format(pushSpeed)} m/s can't launch a ${flightMs}ms flight (${"%.2f".format(pushRatio())} of it: arms, not legs)"
            // Skater / lateral bounds: no weightless moment and a landing from no height = a step
            sidewaysBound && strictRunMs < SIDEWAYS_CLEAR_MS && landingPeak < SIDEWAYS_STEP_LANDING ->
                "no clear flight (${strictRunMs.toInt()}ms weightless in one go) and a ${"%.1f".format(landingPeak / G)}g landing (stepped across, didn't bound)"
            // Arm-swing drills accept a looser flight; when the flight wasn't truly weightless
            // (as a jump in place must be), the push must be the legs'. Bounds toward the
            // watch side drive that arm hard at the push but then fly cleanly.
            armSwing && !strictFlight() && pushSpin > (if (tuck) TUCK_MAX_PUSH_SPIN else ARM_SWING_MAX_PUSH_SPIN) ->
                "push spun the wrist ${"%.1f".format(pushSpin)} rad/s (arm, not legs)"
            else -> landingProblem(spin)
        }
        if (why != null) {
            lastRejectReason = why
            swingRejected = true
            return Verdict.NO
        }
        lastRejectReason = null
        return Verdict.JUMP
    }

    /**
     * The flight passes the jump-in-place standard: long enough and mostly under ~0.6 g, or
     * under ~0.6 g for at least [MIN_FLIGHT_MS] in all. (Arms swung up through a squat jump
     * stretch the loose flight window to ~400-600 ms, so a share of it undersells a real
     * 200-300 ms of true weightlessness.)
     */
    private fun strictFlight(): Boolean =
        (flightMs >= MIN_FLIGHT_MS && strictSamples.toFloat() / max(1, flightSamples) >= MIN_WEIGHTLESS_SHARE) ||
            strictMs >= MIN_FLIGHT_MS

    /** The feet left the ground (see [PLYO_LIFTOFF_MS]): a weightless stretch, or the drill's own proof. */
    private fun liftOffShown(): Boolean =
        stickLanding ||
        // Skater bounds: their own side-step rule ([SIDEWAYS_CLEAR_MS] / [SIDEWAYS_STEP_LANDING])
        // is the lift-off check. The general one turned down 12 of ~24 real bounds (QA
        // 2026-12-02, all real) and stopped only 1 recorded slide.
        sidewaysBound ||
        (strictRunMs >= (if (tuck) TUCK_LIFTOFF_MS else PLYO_LIFTOFF_MS) && flightMinMag < PLYO_LIFTOFF_MIN) ||
            (tuck && impactAt - flightStart >= TUCK_GROUNDED_MIN_AIR_MS) ||
            (sidewaysBound && landingPeak >= SIDEWAYS_LIFTOFF_LANDING)

    /** Push speed vs the take-off speed the flight needs (g·t/2). */
    private fun pushRatio(): Float = pushSpeed / (G * (flightMs / 1000f) / 2f)

    /** Truly weightless (< ~0.6 g) for at least [MIN_FLIGHT_MS] in all: a real flight. */
    private fun clearFlight(): Boolean = strictMs >= MIN_FLIGHT_MS

    /** Largest push vs flight ratio allowed: [normal] unless the drill or the flight says more. */
    private fun maxPushRatio(normal: Float): Float = when {
        armSwing -> ARM_SWING_MAX_PUSH_RATIO
        clearFlight() -> max(normal, CLEAR_FLIGHT_MAX_PUSH_RATIO)
        else -> normal
    }

    /** Wrist steady in the air and a real (foot) landing; null when it passes. */
    private fun landingProblem(spin: Float): String? = when {
        spin > (if (armSwing) ARM_SWING_MAX_FLIGHT_SPIN else MAX_FLIGHT_SPIN) -> "spin ${"%.1f".format(spin)}"
        turn > (if (armSwing) ARM_SWING_MAX_FLIGHT_TURN else MAX_FLIGHT_TURN) -> "wrist turned ${"%.2f".format(turn)} rad in the air (arm swung)"
        landingPeak < (if (clearFlight()) CLEAR_FLIGHT_LANDING_PEAK else if (inPlace) IN_PLACE_LANDING_PEAK else LANDING_PEAK) && !soft ->
            "soft stop ${"%.1f".format(landingPeak / G)}g (no foot impact)"
        absorbMs < MIN_ABSORB_MS -> "no landing absorption (${absorbMs}ms)"
        plyometric -> plyoProblem()
        else -> null
    }

    /** Flight end to the landing shock peak (ms); Long.MAX_VALUE if it never got there. */
    private fun landingRiseMs(): Long {
        // A soft landing after a clear flight never reaches LANDING_PEAK: its impact is the shock
        val at = if (soft) softShockAt else if (shockAt == 0L && (clearFlight() || inPlace)) impactAt else shockAt
        return if (at == 0L || flightEndAt == 0L) Long.MAX_VALUE else at - flightEndAt
    }

    /** The extra plyometric checks on a jump-shaped movement, or null when it passes. */
    private fun plyoProblem(): String? {
        val rise = landingRiseMs()
        val ratio = pushSpeed / (G * (flightMs / 1000f) / 2f)
        return when {
            flightContactMs in 0L until PLYO_MIN_CONTACT_MS ->
                "contact ${flightContactMs}ms (too short for a foot on the ground)"
            rise > (if (armSwing) ARM_SWING_MAX_LANDING_RISE_MS else PLYO_MAX_LANDING_RISE_MS) ->
                "landing shock built up over ${if (rise == Long.MAX_VALUE) "-" else rise.toString()}ms (arm braked, no foot strike)"
            // A drop has no push; its jump is judged on the landing alone
            allowDrops && ratio < MIN_PUSH_RATIO -> null
            ratio < (if (inPlace) MIN_PUSH_RATIO else PLYO_MIN_PUSH_RATIO) || ratio > maxPushRatio(PLYO_MAX_PUSH_RATIO) ->
                "push ${"%.2f".format(ratio)} doesn't fit the flight"
            else -> null
        }
    }

    /**
     * Flight long enough, steadily light, and (with [checkPush]) a push that fits it.
     * Not = ordinary movement.
     */
    private fun shapeOk(checkPush: Boolean = true): Boolean {
        if (flightMs < minFlightMs || flightMs > MAX_FLIGHT_MS) {
            lastRejectReason = "flight ${flightMs}ms"
            return false
        }
        val share = weightlessSamples.toFloat() / max(1, flightSamples)
        if (tuck) {
            // Tuck jumps: the arms break the flight up, but it still holds real light time
            val lightMs = weightlessSamples * (flightMs.toFloat() / max(1, flightSamples))
            if (lightMs < TUCK_MIN_LIGHT_MS || share < TUCK_MIN_LIGHT_SHARE) {
                lastRejectReason = "ragged flight ${"%.2f".format(share)} (tuck, ${lightMs.toInt()}ms light)"
                return false
            }
        } else if (share < MIN_WEIGHTLESS_SHARE && !clearFlight()) {
            // A window stretched by moving arms still passes on enough truly weightless time
            lastRejectReason = "ragged flight ${"%.2f".format(share)}"
            return false
        }
        if (!checkPush) return true
        // Speed needed to stay up that long: v = g·t/2
        val needed = G * (flightMs / 1000f) / 2f
        val ratio = pushSpeed / needed
        if (ratio < MIN_PUSH_RATIO || ratio > maxPushRatio(MAX_PUSH_RATIO)) {
            lastRejectReason = "push ${"%.2f".format(ratio)}"
            return false
        }
        return true
    }

    /**
     * The push before take-off:
     *   [pushSpeed] upward speed gained, the largest sum of (|a| - g)·dt over a stretch that
     *               ends at take-off, within [PUSH_WINDOW_MS] (size of the acceleration
     *               only, so it works whatever way the wrist is turned)
     *   [pushMs]    longest stretch over [PUSH_LEVEL] ending within [PUSH_END_GAP_MS] of take-off
     *   [pushSpin]  mean wrist spin over that stretch
     */
    private fun measurePush(takeoff: Long) {
        var v = 0f
        var best = 0f
        var later = takeoff
        var runEnd = 0L
        var runMs = 0L
        var runSpin = 0f
        var runSamples = 0
        var longest = 0L
        var longestSpin = 0f
        for (k in 0 until bufCount) {
            val i = (bufHead - 1 - k + BUFFER) % BUFFER
            val t = timeBuf[i]
            if (takeoff - t > PUSH_WINDOW_MS) break
            val dt = ((later - t).coerceIn(0L, 50L)) / 1000f
            v += (magBuf[i] - G) * dt
            if (v > best) best = v
            later = t
            if (magBuf[i] > PUSH_LEVEL) {
                if (runEnd == 0L) { runEnd = t; runSpin = 0f; runSamples = 0 }
                runMs = runEnd - t
                // Spin of the final drive only: out of a rebound the stretch also holds the
                // landing before it, with the arms swinging across the body
                if (runMs <= PUSH_SPIN_WINDOW_MS) {
                    runSpin += spinBuf[i]
                    runSamples++
                }
                if (takeoff - runEnd <= PUSH_END_GAP_MS && runMs >= longest) {
                    longest = runMs
                    longestSpin = runSpin / max(1, runSamples)
                }
            } else {
                runEnd = 0L
                runMs = 0L
            }
        }
        pushSpeed = best
        pushMs = longest
        pushSpin = longestSpin
    }

    private fun remember(magnitude: Float, now: Long, spin: Float) {
        magBuf[bufHead] = magnitude
        spinBuf[bufHead] = spin
        timeBuf[bufHead] = now
        bufHead = (bufHead + 1) % BUFFER
        if (bufCount < BUFFER) bufCount++
    }
}
