package com.example.smartathlete.tracking

import org.junit.Assert.assertEquals
import org.junit.Test
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.random.Random

/**
 * Self-checks with idealised, generated signals for sit-ups (hands behind the head) and the
 * zig-zag shuffle (cones). They prove the detectors and their plumbing behave as designed;
 * they say NOTHING about real-world accuracy, which needs labelled recordings (ReplayAccuracyTest).
 */
class SitUpConeSyntheticTest {

    private val g = 9.80665f

    private class Sample(val t: Long, val a: FloatArray, val w: FloatArray)

    private fun unit(v: FloatArray): FloatArray {
        val n = sqrt(v[0] * v[0] + v[1] * v[1] + v[2] * v[2])
        return floatArrayOf(v[0] / n, v[1] / n, v[2] / n)
    }

    private fun dot(a: FloatArray, b: FloatArray) = a[0] * b[0] + a[1] * b[1] + a[2] * b[2]
    private fun cross(a: FloatArray, b: FloatArray) = floatArrayOf(
        a[1] * b[2] - a[2] * b[1], a[2] * b[0] - a[0] * b[2], a[0] * b[1] - a[1] * b[0],
    )

    /** [v] turned by [angle] radians about unit [axis] (Rodrigues) */
    private fun rotate(v: FloatArray, axis: FloatArray, angle: Float): FloatArray {
        val c = cos(angle); val s = sin(angle)
        val k = cross(axis, v)
        val d = dot(axis, v) * (1 - c)
        return floatArrayOf(
            v[0] * c + k[0] * s + axis[0] * d,
            v[1] * c + k[1] * s + axis[1] * d,
            v[2] * c + k[2] * s + axis[2] * d,
        )
    }

    /** [v] with its [n] part removed, unit length */
    private fun perpendicular(v: FloatArray, n: FloatArray): FloatArray {
        val d = dot(v, n)
        return unit(floatArrayOf(v[0] - d * n[0], v[1] - d * n[1], v[2] - d * n[2]))
    }

    private fun replay(profile: SensorProfile, drill: String, samples: List<Sample>): Pair<Int, List<String>> {
        val tracker = WorkoutSensorTracker(null)
        val notes = mutableListOf<String>()
        tracker.onNote = { kind, msg -> if (kind == "situp_judge" || kind == "cone_judge") notes += msg }
        tracker.startReplay(profile, drill, gyro = true, barometer = false, hrSensor = false)
        for (s in samples) tracker.replaySample(s.t, s.a[0], s.a[1], s.a[2], s.w[0], s.w[1], s.w[2], true)
        return tracker.confirmedRepCount to notes
    }

    // ─── Sit-ups ───────────────────────────────────────────────

    /** Left-right axis of the body as the watch sees it with the hand behind the head */
    private val bodyAxis = unit(floatArrayOf(0.85f, 0.35f, 0.4f))
    /** Gravity in the watch lying back (perpendicular to the body axis, forearm near level) */
    private val lyingDown = perpendicular(floatArrayOf(0.1f, 0.8f, -0.6f), bodyAxis)

    /**
     * Sit-ups: each one tilts the watch by [degrees] about [axisOf] (rep number → axis) and
     * back in [repMs], with [restMs] lying between. [extraSpin] adds turning that doesn't tilt
     * (a twirl), [jolt] adds wrist acceleration (an arm swung, not resting on the head).
     */
    private fun sitUps(
        reps: Int, degrees: Float, repMs: Long = 2_400, restMs: Long = 500,
        axisOf: (Int) -> FloatArray = { bodyAxis }, extraSpin: Float = 0f, jolt: Float = 0f,
    ): List<Sample> {
        val out = mutableListOf<Sample>()
        val rnd = Random(7)
        var t = 1_000L
        val max = degrees * PI.toFloat() / 180f
        fun noise() = (rnd.nextFloat() - 0.5f) * 0.3f
        fun lie(ms: Long) {
            repeat((ms / 10).toInt()) {
                out += Sample(t, floatArrayOf(lyingDown[0] * g + noise(), lyingDown[1] * g + noise(), lyingDown[2] * g + noise()), floatArrayOf(0f, 0f, 0f))
                t += 10
            }
        }
        lie(1_500)
        for (r in 0 until reps) {
            val axis = axisOf(r)
            val n = (repMs / 10).toInt()
            for (i in 0 until n) {
                val ph = 2 * PI.toFloat() * i / n
                val theta = max * (1 - cos(ph)) / 2
                val rate = max * PI.toFloat() / (repMs / 1000f) * sin(ph)
                val down = rotate(lyingDown, axis, theta)
                val shake = jolt * sin(ph * 6)
                out += Sample(
                    t,
                    floatArrayOf(down[0] * g + noise() + shake, down[1] * g + noise(), down[2] * g + noise()),
                    floatArrayOf(axis[0] * rate + extraSpin * sin(ph * 3), axis[1] * rate, axis[2] * rate + extraSpin * cos(ph * 3)),
                )
                t += 10
            }
            lie(restMs)
        }
        lie(2_000)
        return out
    }

    @Test
    fun fullSitUpsWithTheHandsBehindTheHeadCount() {
        val (count, notes) = replay(SensorProfile.REPS, "Sit-ups", sitUps(10, 80f))
        assertEquals("10 sit-ups: $notes", 10, count)
    }

    @Test
    fun slowerSmallerSitUpsOfLessTrainedAthletesStillCount() {
        val (count, notes) = replay(SensorProfile.REPS, "Sit-ups", sitUps(8, 65f, repMs = 3_500, restMs = 1_000))
        assertEquals("8 sit-ups: $notes", 8, count)
    }

    @Test
    fun briskSitUpsWithReducedWristTravelCount() {
        val (count, notes) = replay(SensorProfile.REPS, "Sit-ups", sitUps(10, 60f, repMs = 1200))
        assertEquals("10 brisk sit-ups: $notes", 10, count)
    }

    @Test
    fun shallowCyclesAreRejectedOncePerAttempt() {
        val tracker = WorkoutSensorTracker(null)
        tracker.startReplay(SensorProfile.REPS, "Sit_ups", gyro = true, barometer = false, hrSensor = false)
        for (s in sitUps(5, 40f)) {
            tracker.replaySample(s.t, s.a[0], s.a[1], s.a[2], s.w[0], s.w[1], s.w[2], true)
        }
        assertEquals(0, tracker.reps)
        assertEquals(5, tracker.repsRejected)
    }

    @Test
    fun pullingTheHeadForwardLyingDownDoesNotCount() {
        val (count, notes) = replay(SensorProfile.REPS, "Sit-ups", sitUps(10, 40f))
        assertEquals("neck pulls: $notes", 0, count)
    }

    @Test
    fun swingingTheArmInsteadOfTheTorsoDoesNotCount() {
        val (count, notes) = replay(SensorProfile.REPS, "Sit-ups", sitUps(10, 80f, jolt = 9f))
        assertEquals("arm swings: $notes", 0, count)
    }

    @Test
    fun twirlingTheWristDoesNotCount() {
        val (count, notes) = replay(SensorProfile.REPS, "Sit-ups", sitUps(10, 70f, extraSpin = 3.5f))
        assertEquals("twirls: $notes", 0, count)
    }

    @Test
    fun turningAboutADifferentAxisEveryTimeDoesNotCount() {
        val axes = listOf(bodyAxis, unit(floatArrayOf(0.1f, 0.2f, 0.97f)), unit(floatArrayOf(0.2f, 0.95f, -0.2f)))
        val (count, notes) = replay(SensorProfile.REPS, "Sit-ups", sitUps(9, 80f, axisOf = { axes[it % 3] }))
        assertEquals("random waving: $notes", 0, count)
    }

    // ─── Zig-zag shuffle ───────────────────────────────────────

    /** Up as the watch sees it (arms held in front, watch tilted a little) */
    private val upInWatch = unit(floatArrayOf(0.2f, 0.3f, 0.93f))
    /** Sideways (the shuffle direction), horizontal */
    private val sideInWatch = perpendicular(floatArrayOf(1f, 0f, 0f), upInWatch)
    /** Forward, horizontal */
    private val forwardInWatch = unit(cross(upInWatch, sideInWatch))

    /**
     * Legs of a shuffle: each pushes off sideways at [push] m/s² for [pushMs], carries on for
     * [cruiseMs], brakes for [pushMs], then the next goes the other way. [feet]: foot strikes
     * every 300 ms. [wave]: the wrist rocks ±[wave] radians about the forward axis at 1 Hz
     * (an arm waved, not carried).
     */
    private fun shuffle(
        legs: Int, push: Float = 6f, pushMs: Long = 350, cruiseMs: Long = 900,
        feet: Boolean = true, wave: Float = 0f,
    ): List<Sample> {
        val out = mutableListOf<Sample>()
        val rnd = Random(11)
        var t = 1_000L
        var sinceStep = 0L
        fun noise() = (rnd.nextFloat() - 0.5f) * 0.3f
        fun emit(side: Float, stepping: Boolean) {
            val tt = t / 1000f
            val alpha = wave * sin(2 * PI.toFloat() * tt)
            val rate = wave * 2 * PI.toFloat() * cos(2 * PI.toFloat() * tt)
            val up = rotate(upInWatch, forwardInWatch, -alpha)
            val sd = rotate(sideInWatch, forwardInWatch, -alpha)
            var vert = 0f
            if (stepping && feet) {
                if (sinceStep >= 300) sinceStep = 0
                if (sinceStep < 30) vert = 6f
                sinceStep += 10
            }
            out += Sample(
                t,
                floatArrayOf(
                    up[0] * (g + vert) + sd[0] * side + noise(),
                    up[1] * (g + vert) + sd[1] * side + noise(),
                    up[2] * (g + vert) + sd[2] * side + noise(),
                ),
                floatArrayOf(forwardInWatch[0] * rate + noise() * 0.1f, forwardInWatch[1] * rate + noise() * 0.1f, forwardInWatch[2] * rate + noise() * 0.1f),
            )
            t += 10
        }
        repeat(150) { emit(0f, false) }
        var dir = 1f
        repeat(legs) {
            repeat((pushMs / 10).toInt()) { emit(dir * push, true) }
            repeat((cruiseMs / 10).toInt()) { emit(0f, true) }
            repeat((pushMs / 10).toInt()) { emit(-dir * push, true) }
            dir = -dir
        }
        repeat(250) { emit(0f, false) }
        return out
    }

    @Test
    fun eachConeOfAZigZagShuffleCounts() {
        val (count, notes) = replay(SensorProfile.LATERAL, "Zig-zag shuffle", shuffle(8))
        assertEquals("8 cones: $notes", 8, count)
    }

    @Test
    fun aSlowerShuffleStillCounts() {
        val (count, notes) = replay(SensorProfile.LATERAL, "Zig-zag shuffle", shuffle(6, push = 3.5f, pushMs = 450, cruiseMs = 1_500))
        assertEquals("6 cones: $notes", 6, count)
    }

    @Test
    fun slidingTheArmSidewaysWithoutTheFeetDoesNotCount() {
        val (count, notes) = replay(SensorProfile.LATERAL, "Zig-zag shuffle", shuffle(8, feet = false))
        assertEquals("arm slides: $notes", 0, count)
    }

    @Test
    fun wavingTheArmWhileMarchingOnTheSpotDoesNotCount() {
        val (count, notes) = replay(SensorProfile.LATERAL, "Zig-zag shuffle", shuffle(8, push = 6f, pushMs = 250, cruiseMs = 0, wave = 0.7f))
        assertEquals("arm waves: $notes", 0, count)
    }

    @Test
    fun shufflingOnTheSpotDoesNotCount() {
        val (count, notes) = replay(SensorProfile.LATERAL, "Zig-zag shuffle", shuffle(10, push = 3f, pushMs = 150, cruiseMs = 80))
        assertEquals("on the spot: $notes", 0, count)
    }

    @Test
    fun otherAgilityDrillsAreNotCountedInCones() {
        val (count, _) = replay(SensorProfile.LATERAL, "Side shuffles", shuffle(8))
        assertEquals(0, count)
    }
}
